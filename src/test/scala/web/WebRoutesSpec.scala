package web

import cats.effect.unsafe.implicits.global
import cats.effect.{IO, Ref}
import configuration._
import http.HttpClient
import io.circe.Json
import io.circe.syntax._
import monitoring.{Metrics, MetricsServer}
import notifications.NotificationService
import org.http4s._
import org.http4s.circe._
import org.http4s.client.Client
import org.http4s.dsl.io._
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.slf4j.LoggerFactory
import org.typelevel.ci.CIString

import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import scala.concurrent.duration._

class WebRoutesSpec extends AnyFlatSpec with Matchers {

  private val initialYaml =
    """webui:
      |  enabled: true
      |interval:
      |  seconds: 120
      |plex:
      |  watchlist1: "https://rss.plex.tv/keep-me"
      |metrics:
      |  port: 9999
      |""".stripMargin

  /** Every outbound call (Sonarr/Radarr/Plex/webhooks) hits this app: webhooks succeed, everything else is a 404. */
  private final class Fixture(yaml: Option[String] = Some(initialYaml)) {
    val dir: File        = Files.createTempDirectory("watchlistarr-web").toFile
    val configFile: File = new File(dir, "config.yaml")
    yaml.foreach(y => Files.write(configFile.toPath, y.getBytes(StandardCharsets.UTF_8)))

    val webhookCalls: Ref[IO, List[Uri]] = Ref.unsafe(Nil)
    val triggers: Ref[IO, Int]           = Ref.unsafe(0)

    private val outbound: Client[IO] = Client.fromHttpApp(HttpRoutes.of[IO] {
      case req @ POST -> Root / "hook" => webhookCalls.update(_ :+ req.uri) >> Ok()
      case _                           => NotFound()
    }.orNotFound)

    private val httpClient = HttpClient.fromClient(outbound)

    val bootConfig: Configuration = ConfigurationUtils.bootstrap(
      FileAndSystemPropertyReader.readFresh(configFile).fold(throw _, identity)
    )
    val configRef: Ref[IO, Configuration] = Ref.unsafe(bootConfig)
    val syncStatus: Ref[IO, SyncStatus]   = Ref.unsafe(SyncStatus())
    val metrics: Metrics                  = Metrics.create.unsafeRunSync()
    val reloader: ConfigReloader          = ConfigReloader.create(configFile, configRef, httpClient).unsafeRunSync()
    val auth: AuthService                 = AuthService.create(new File(dir, "auth.json").toPath).unsafeRunSync()

    val routes = new WebRoutes(
      auth,
      reloader,
      triggers.update(_ + 1),
      syncStatus,
      metrics,
      n => new NotificationService(n, outbound),
      "1.2.3",
      bootConfig.webui,
      fallback = _ => None
    )

    val app: HttpApp[IO] = WebServer.app(
      MetricsServer.dynamicRoutes(metrics, "1.2.3", configRef.get.map(c => (c.sonarrInstances.nonEmpty, c.radarrInstances.nonEmpty))),
      Some(routes.routes)
    )

    def run(req: Request[IO]): Response[IO] = app.run(req).unsafeRunSync()

    def json(resp: Response[IO]): Json = resp.as[Json].unsafeRunSync()

    def call(method: Method, path: String, body: Option[Json] = None, session: Option[String] = None): Response[IO] = {
      val base    = Request[IO](method, Uri.unsafeFromString(path))
      val withBod = body.fold(base)(base.withEntity(_))
      run(session.fold(withBod)(s => withBod.addCookie(WebRoutes.CookieName, s)))
    }

    /** Creates the account and returns the session cookie value. */
    def login(): String = {
      val resp = call(POST, "/api/auth/setup", Some(Json.obj("username" -> "admin".asJson, "password" -> "password1".asJson)))
      resp.status shouldBe Status.Ok
      resp.cookies.find(_.name == WebRoutes.CookieName).map(_.content).getOrElse(fail("no session cookie"))
    }

    def fileContent: String = new String(Files.readAllBytes(configFile.toPath), StandardCharsets.UTF_8)
  }

  "WebRoutes" should "keep /healthz and /metrics unauthenticated" in {
    val f = new Fixture()
    f.call(GET, "/healthz").status shouldBe Status.Ok
    val metrics = f.call(GET, "/metrics")
    metrics.status shouldBe Status.Ok
    metrics.as[String].unsafeRunSync() should include("watchlistarr_plex_token_valid")
  }

  it should "answer 401 on every protected /api route without a valid session" in {
    val f = new Fixture()
    val protectedCalls = List(
      GET  -> "/api/status",
      POST -> "/api/sync/trigger",
      GET  -> "/api/logs",
      GET  -> "/api/config/raw",
      PUT  -> "/api/config/raw",
      GET  -> "/api/config/structured",
      PUT  -> "/api/config/structured",
      POST -> "/api/notifications/test",
      POST -> "/api/auth/change-password",
      GET  -> "/api/does-not-exist"
    )
    protectedCalls.foreach { case (m, p) =>
      withClue(s"$m $p") {
        f.call(m, p).status shouldBe Status.Unauthorized
        f.call(m, p, session = Some("forged.token")).status shouldBe Status.Unauthorized
      }
    }
    f.triggers.get.unsafeRunSync() shouldBe 0
  }

  it should "serve the Web UI with security headers" in {
    val f    = new Fixture()
    val resp = f.call(GET, "/")
    resp.status shouldBe Status.Ok
    resp.as[String].unsafeRunSync() should include("<title>watchlistarr</title>")
    resp.headers.get(CIString("Content-Security-Policy")).map(_.head.value).getOrElse("") should include("default-src 'self'")
    f.call(GET, "/app.js").status shouldBe Status.Ok
    f.call(GET, "/style.css").status shouldBe Status.Ok
    f.call(GET, "/logo.png").status shouldBe Status.Ok
    f.call(GET, "/icon.png").status shouldBe Status.Ok
  }

  "/api/auth" should "run first-time setup once, then login and logout" in {
    val f = new Fixture()
    f.json(f.call(GET, "/api/auth/status")) shouldBe Json.obj(
      "initialized"   -> false.asJson,
      "authenticated" -> false.asJson,
      "username"      -> Json.Null
    )

    f.call(POST, "/api/auth/setup", Some(Json.obj("username" -> "admin".asJson, "password" -> "123".asJson))).status shouldBe
      Status.BadRequest
    f.call(POST, "/api/auth/setup", Some(Json.obj("username" -> "".asJson, "password" -> "password1".asJson))).status shouldBe
      Status.BadRequest

    val setup = f.call(POST, "/api/auth/setup", Some(Json.obj("username" -> "admin".asJson, "password" -> "password1".asJson)))
    setup.status shouldBe Status.Ok
    val cookie = setup.cookies.find(_.name == WebRoutes.CookieName).getOrElse(fail("no cookie"))
    cookie.httpOnly shouldBe true
    cookie.sameSite shouldBe Some(SameSite.Lax)
    cookie.path shouldBe Some("/")

    f.call(POST, "/api/auth/setup", Some(Json.obj("username" -> "x".asJson, "password" -> "password2".asJson))).status shouldBe
      Status.Conflict

    val status = f.json(f.call(GET, "/api/auth/status", session = Some(cookie.content)))
    status.hcursor.get[Boolean]("initialized") shouldBe Right(true)
    status.hcursor.get[Boolean]("authenticated") shouldBe Right(true)
    status.hcursor.get[String]("username") shouldBe Right("admin")

    f.call(POST, "/api/auth/login", Some(Json.obj("username" -> "admin".asJson, "password" -> "nope".asJson))).status shouldBe
      Status.Unauthorized
    val login = f.call(POST, "/api/auth/login", Some(Json.obj("username" -> "admin".asJson, "password" -> "password1".asJson)))
    login.status shouldBe Status.Ok
    login.cookies.exists(_.name == WebRoutes.CookieName) shouldBe true

    val logout = f.call(POST, "/api/auth/logout", session = Some(cookie.content))
    logout.status shouldBe Status.Ok
    logout.cookies.find(_.name == WebRoutes.CookieName).map(_.content) shouldBe Some("")
  }

  it should "change the password and reject the old session" in {
    val f       = new Fixture()
    val session = f.login()
    f.call(POST, "/api/auth/change-password", Some(Json.obj("currentPassword" -> "bad".asJson, "newPassword" -> "password2".asJson)), Some(session))
      .status shouldBe Status.BadRequest
    val changed = f.call(
      POST,
      "/api/auth/change-password",
      Some(Json.obj("currentPassword" -> "password1".asJson, "newPassword" -> "password2".asJson)),
      Some(session)
    )
    changed.status shouldBe Status.Ok
    val fresh = changed.cookies.find(_.name == WebRoutes.CookieName).map(_.content).getOrElse(fail("no cookie"))
    f.call(GET, "/api/status", session = Some(session)).status shouldBe Status.Unauthorized
    f.call(GET, "/api/status", session = Some(fresh)).status shouldBe Status.Ok
  }

  "/api/status and /api/sync/trigger" should "report a paused sync on a fresh install and accept a trigger" in {
    val f      = new Fixture()
    val s      = f.login()
    val status = f.json(f.call(GET, "/api/status", session = Some(s)))
    status.hcursor.get[String]("version") shouldBe Right("1.2.3")
    status.hcursor.get[Boolean]("syncReady") shouldBe Right(false)
    status.hcursor.get[Boolean]("plexTokenValid") shouldBe Right(true)
    status.hcursor.downField("counts").get[Int]("radarrCount") shouldBe Right(0)
    status.hcursor.downField("counts").get[Int]("sonarrCount") shouldBe Right(0)
    status.hcursor.downField("counts").get[Boolean]("notificationsEnabled") shouldBe Right(false)

    f.call(POST, "/api/sync/trigger", session = Some(s)).status shouldBe Status.Accepted
    f.triggers.get.unsafeRunSync() shouldBe 1
  }

  "/api/logs" should "return captured log entries, filtered by level and sinceId" in {
    val f      = new Fixture()
    val s      = f.login()
    val logger = LoggerFactory.getLogger("web.WebRoutesSpec")
    val marker = s"marker-${System.nanoTime()}"
    logger.info(s"$marker info")
    logger.error(s"$marker error")

    def messages(query: String): List[String] = {
      val body = f.json(f.call(GET, s"/api/logs$query", session = Some(s)))
      body.hcursor.downField("entries").as[List[Json]].toOption.get.flatMap(_.hcursor.get[String]("message").toOption)
    }

    messages("").filter(_.startsWith(marker)) shouldBe List(s"$marker info", s"$marker error")
    messages("?level=ALL").filter(_.startsWith(marker)) shouldBe List(s"$marker info", s"$marker error")
    messages("?level=ERROR").filter(_.startsWith(marker)) shouldBe List(s"$marker error")

    val lastId = f.json(f.call(GET, "/api/logs", session = Some(s))).hcursor.get[Long]("lastId").toOption.get
    messages(s"?sinceId=$lastId").filter(_.startsWith(marker)) shouldBe Nil

    f.call(GET, "/api/logs?level=LOUD", session = Some(s)).status shouldBe Status.BadRequest
    f.call(GET, "/api/logs?sinceId=abc", session = Some(s)).status shouldBe Status.BadRequest
  }

  "/api/config/raw" should "return the file, reject invalid YAML untouched and hot-reload valid YAML" in {
    val f = new Fixture()
    val s = f.login()

    f.json(f.call(GET, "/api/config/raw", session = Some(s))).hcursor.get[String]("yaml") shouldBe Right(initialYaml)

    val invalid = f.call(PUT, "/api/config/raw", Some(Json.obj("yaml" -> "interval: [oops".asJson)), Some(s))
    invalid.status shouldBe Status.BadRequest
    f.json(invalid).hcursor.get[Boolean]("saved") shouldBe Right(false)
    f.fileContent shouldBe initialYaml

    f.call(PUT, "/api/config/raw", Some(Json.obj("nope" -> 1.asJson)), Some(s)).status shouldBe Status.BadRequest

    val updated =
      """webui:
        |  enabled: true
        |interval:
        |  seconds: 300
        |notifications:
        |  enabled: true
        |  webhookUrl: "http://hooks.local/hook"
        |""".stripMargin
    val ok = f.call(PUT, "/api/config/raw", Some(Json.obj("yaml" -> updated.asJson)), Some(s))
    ok.status shouldBe Status.Ok
    f.json(ok).hcursor.get[Boolean]("applied") shouldBe Right(true)
    f.fileContent shouldBe updated

    val config = f.configRef.get.unsafeRunSync()
    config.refreshInterval shouldBe 300.seconds
    config.notifications.enabled shouldBe true
    config.notifications.webhookUrl shouldBe Some("http://hooks.local/hook")
    config.syncReady shouldBe false
  }

  it should "save but not apply a configuration whose Sonarr instance can't be resolved" in {
    val f      = new Fixture()
    val s      = f.login()
    val before = f.configRef.get.unsafeRunSync()
    val yaml =
      """webui:
        |  enabled: true
        |sonarrInstances:
        |  - name: main
        |    baseUrl: "http://sonarr.invalid:8989"
        |    apikey: "abc"
        |""".stripMargin
    val resp = f.call(PUT, "/api/config/raw", Some(Json.obj("yaml" -> yaml.asJson)), Some(s))
    resp.status shouldBe Status.BadRequest
    val body = f.json(resp)
    body.hcursor.get[Boolean]("saved") shouldBe Right(true)
    body.hcursor.get[String]("error").toOption.get should include("Sonarr")
    f.fileContent shouldBe yaml
    f.configRef.get.unsafeRunSync() shouldBe before
  }

  it should "generate YAML when config.yaml does not exist yet" in {
    val f    = new Fixture(yaml = None)
    val s    = f.login()
    val body = f.json(f.call(GET, "/api/config/raw", session = Some(s)))
    body.hcursor.get[Boolean]("exists") shouldBe Right(false)
    val yaml = body.hcursor.get[String]("yaml").toOption.get
    yaml should include("webui:")
    FileAndSystemPropertyReader.validateYaml(yaml).isRight shouldBe true
  }

  "/api/config/structured" should "round-trip the settings, keep unmanaged keys and hot-reload" in {
    val f   = new Fixture()
    val s   = f.login()
    val get = f.call(GET, "/api/config/structured", session = Some(s))
    get.status shouldBe Status.Ok
    val doc = f.json(get).as[ConfigDocument].fold(e => fail(e.toString), identity)
    doc.webui.enabled shouldBe true
    doc.webui.httpPort shouldBe 9999
    doc.intervalSeconds shouldBe 120

    val edited = doc.copy(
      intervalSeconds = 60,
      plex = doc.plex.copy(tokens = List("tok-1", "tok-2"), friendsExclude = List("bob")),
      jellyfinInstances = List(MediaServerDoc("home", "http://jf:8096", "jf-key", List("alice"))),
      notifications = doc.notifications.copy(enabled = true, ntfyUrl = "https://ntfy.sh", ntfyTopic = "wl", onError = false),
      log = LogDoc(level = "INFO")
    )
    val put = f.call(PUT, "/api/config/structured", Some(edited.asJson), Some(s))
    put.status shouldBe Status.Ok
    f.json(put).hcursor.get[Boolean]("restartRequired") shouldBe Right(false)

    val content = f.fileContent
    content should include("watchlist1: https://rss.plex.tv/keep-me")
    content should include("jellyfinInstances:")

    val config = f.configRef.get.unsafeRunSync()
    config.refreshInterval shouldBe 60.seconds
    config.notifications.ntfyTopic shouldBe Some("wl")
    config.notifications.onError shouldBe false
    config.mediaServers.map(m => (m.name, m.serverType, m.users)) shouldBe List(("home", "jellyfin", List("alice")))
    config.plexConfiguration.friendsExclude shouldBe Set("bob")

    val reread = f.json(f.call(GET, "/api/config/structured", session = Some(s))).as[ConfigDocument].toOption.get
    reread shouldBe edited
  }

  it should "reject invalid settings without touching the file" in {
    val f   = new Fixture()
    val s   = f.login()
    val doc = ConfigDocument(webui = WebUiDoc(enabled = true, httpPort = 70000))
    f.call(PUT, "/api/config/structured", Some(doc.asJson), Some(s)).status shouldBe Status.BadRequest
    val missingKey = ConfigDocument(webui = WebUiDoc(enabled = true), radarrInstances = List(ArrInstanceDoc(name = "r")))
    f.call(PUT, "/api/config/structured", Some(missingKey.asJson), Some(s)).status shouldBe Status.BadRequest
    f.fileContent shouldBe initialYaml
  }

  it should "flag listener changes that need a restart" in {
    val f   = new Fixture()
    val s   = f.login()
    val doc = f.json(f.call(GET, "/api/config/structured", session = Some(s))).as[ConfigDocument].toOption.get
    val put = f.call(PUT, "/api/config/structured", Some(doc.copy(webui = doc.webui.copy(httpsEnabled = true)).asJson), Some(s))
    put.status shouldBe Status.Ok
    f.json(put).hcursor.get[Boolean]("restartRequired") shouldBe Right(true)
  }

  "/api/notifications/test" should "send a test to the configured channels and report per-channel results" in {
    val f = new Fixture(Some(initialYaml + "notifications:\n  enabled: false\n  webhookUrl: \"http://hooks.local/hook\"\n"))
    val s = f.login()

    val all = f.json(f.call(POST, "/api/notifications/test", Some(Json.obj()), Some(s)))
    all.hcursor.get[List[String]]("configured") shouldBe Right(List("webhook"))
    val results = all.hcursor.downField("results").as[List[Json]].toOption.get
    results.map(r => (r.hcursor.get[String]("channel").toOption.get, r.hcursor.get[Boolean]("ok").toOption.get)) shouldBe
      List("webhook" -> true)
    f.webhookCalls.get.unsafeRunSync().map(_.path.renderString) shouldBe List("/hook")

    val discord = f.json(f.call(POST, "/api/notifications/test", Some(Json.obj("channel" -> "discord".asJson)), Some(s)))
    val failed  = discord.hcursor.downField("results").as[List[Json]].toOption.get
    failed.flatMap(_.hcursor.get[Boolean]("ok").toOption) shouldBe List(false)
    failed.flatMap(_.hcursor.get[String]("error").toOption).head should include("not configured")
  }
}
