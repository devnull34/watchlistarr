package notifications

import cats.effect.{IO, Ref}
import cats.effect.unsafe.implicits.global
import configuration.NotificationConfiguration
import io.circe.Json
import io.circe.parser.parse
import model.Item
import org.http4s.client.Client
import org.http4s.{HttpApp, Response, Status}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/** A captured request: host, path, query string, headers (lower-case names) and body. */
private final case class Captured(host: String, path: String, query: String, headers: Map[String, String], body: String) {
  def json: Json                    = parse(body).fold(e => throw e, identity)
  def title: Option[String]         = header("Title")
  def header(name: String): Option[String] = headers.get(name.toLowerCase)
}

class NotificationServiceSpec extends AnyFlatSpec with Matchers {

  private def recordingClient(status: Status = Status.Ok): (Client[IO], Ref[IO, List[Captured]]) = {
    val ref = Ref.unsafe[IO, List[Captured]](Nil)
    val app = HttpApp[IO] { req =>
      req.bodyText.compile.string.flatMap { body =>
        val c = Captured(
          req.uri.host.map(_.value).getOrElse(""),
          req.uri.path.renderString,
          req.uri.query.renderString,
          req.headers.headers.map(h => h.name.toString.toLowerCase -> h.value).toMap,
          body
        )
        ref.update(_ :+ c).as(Response[IO](status))
      }
    }
    (Client.fromHttpApp(app), ref)
  }

  private val allChannels = NotificationConfiguration(
    enabled = true,
    discordWebhookUrl = Some("https://discord.test/api/webhooks/1/abc"),
    slackWebhookUrl = Some("https://slack.test/services/T/B/x"),
    webhookUrl = Some("https://hooks.test/watchlistarr"),
    ntfyUrl = Some("https://ntfy.test"),
    ntfyTopic = Some("movies"),
    gotifyUrl = Some("https://gotify.test/"),
    gotifyToken = Some("tok123")
  )

  private val movie = Item("Dune", List("tmdb://438631"), "movie", users = Set("alice"), year = Some(2021), source = "jellyfin")

  "NotificationService.notifyItemAdded" should "send channel-specific payloads to every configured channel" in {
    val (client, ref) = recordingClient()
    new NotificationService(allChannels, client).notifyItemAdded(movie, "main").unsafeRunSync()
    val byHost = ref.get.unsafeRunSync().map(c => c.host -> c).toMap

    byHost.keySet shouldBe Set("discord.test", "slack.test", "hooks.test", "ntfy.test", "gotify.test")

    val embed = byHost("discord.test").json.hcursor.downField("embeds").downArray
    embed.get[String]("title") shouldBe Right("Movie added: Dune (2021)")
    embed.get[String]("description").toOption.get should include("Radarr (main)")

    byHost("slack.test").json.hcursor.get[String]("text").toOption.get should startWith("*Movie added: Dune (2021)*")

    val hook = byHost("hooks.test").json.hcursor
    hook.get[String]("event") shouldBe Right("movie_added")
    hook.downField("data").get[String]("instance") shouldBe Right("main")
    hook.downField("data").get[String]("source") shouldBe Right("jellyfin")
    hook.downField("data").get[List[String]]("users") shouldBe Right(List("alice"))

    val ntfy = byHost("ntfy.test")
    ntfy.path shouldBe ""
    ntfy.title shouldBe None
    ntfy.json.hcursor.get[String]("topic") shouldBe Right("movies")
    ntfy.json.hcursor.get[String]("title") shouldBe Right("Movie added: Dune (2021)")
    ntfy.json.hcursor.get[String]("message").toOption.get should include("requested by alice")

    val gotify = byHost("gotify.test")
    gotify.path shouldBe "/message"
    gotify.query shouldBe ""
    gotify.header("X-Gotify-Key") shouldBe Some("tok123")
    gotify.json.hcursor.get[String]("title") shouldBe Right("Movie added: Dune (2021)")
    gotify.json.hcursor.get[Int]("priority") shouldBe Right(5)
  }

  it should "respect the enabled and per-event flags" in {
    val (client, ref) = recordingClient()
    new NotificationService(allChannels.copy(enabled = false), client).notifyItemAdded(movie, "main").unsafeRunSync()
    new NotificationService(allChannels.copy(onMovieAdded = false), client).notifyItemAdded(movie, "main").unsafeRunSync()
    new NotificationService(allChannels.copy(onError = false), client).notifyError("sync", "boom").unsafeRunSync()
    ref.get.unsafeRunSync() shouldBe empty

    new NotificationService(allChannels.copy(onMovieAdded = false), client)
      .notifyItemAdded(movie.copy(category = "show"), "tv")
      .unsafeRunSync()
    ref.get.unsafeRunSync().size shouldBe 5
  }

  it should "never fail when a channel returns an error or the connection fails" in {
    val (client, _) = recordingClient(Status.InternalServerError)
    noException should be thrownBy new NotificationService(allChannels, client).notifyError("sync", "boom").unsafeRunSync()

    val broken = Client[IO](_ => cats.effect.Resource.eval(IO.raiseError(new java.net.ConnectException("refused"))))
    noException should be thrownBy new NotificationService(allChannels, broken)
      .notifyTokenExpired("plex", "expired")
      .unsafeRunSync()
  }

  "NotificationService.sendTest" should "report per-channel results" in {
    val (ok, _) = recordingClient()
    val results = new NotificationService(allChannels.copy(enabled = false), ok).sendTest().unsafeRunSync()
    results.map(_._1) shouldBe List("discord", "slack", "webhook", "ntfy", "gotify")
    results.foreach(_._2 shouldBe Right(()))

    val (failing, _) = recordingClient(Status.Unauthorized)
    new NotificationService(allChannels, failing).sendTest(Some("Discord")).unsafeRunSync() match {
      case List(("discord", Left(err))) => err should include("401")
      case other                        => fail(s"unexpected $other")
    }

    val onlyDiscord = NotificationConfiguration(enabled = true, discordWebhookUrl = Some("https://discord.test/x"))
    new NotificationService(onlyDiscord, ok).sendTest(Some("gotify")).unsafeRunSync().head._2.isLeft shouldBe true
  }

  it should "post the full topic URL to ntfy when no topic is configured" in {
    val (client, ref) = recordingClient()
    val cfg           = NotificationConfiguration(enabled = true, ntfyUrl = Some("https://ntfy.test/alerts"))
    new NotificationService(cfg, client).sendTest(Some("ntfy")).unsafeRunSync()
    val sent = ref.get.unsafeRunSync()
    sent.map(_.path) shouldBe List("/")
    sent.head.json.hcursor.get[String]("topic") shouldBe Right("alerts")
  }
}
