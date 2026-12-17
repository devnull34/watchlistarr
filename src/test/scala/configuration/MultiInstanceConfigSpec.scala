package configuration

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import http.HttpClient
import io.circe.Json
import io.circe.parser.parse
import model.Item
import org.http4s.{Method, Uri}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import scala.io.Source

class MultiInstanceConfigSpec extends AnyFlatSpec with Matchers {

  private val yaml =
    """sonarr:
      |  baseUrl: "sonarr:8989"
      |  apikey: "legacy-sonarr"
      |radarrInstances:
      |  - name: main
      |    baseUrl: "http://radarr:7878"
      |    apikey: "radarr-main"
      |  - name: kids
      |    baseUrl: "http://radarr-kids:7878"
      |    apikey: "kids-secret-key"
      |    tags: [kids]
      |    routing:
      |      genres: [Kids, Family]
      |      users: [Alice]
      |      default: false
      |  - baseUrl: "http://radarr-4k:7878"
      |    apikey: "radarr-4k"
      |    routing:
      |      sources: [jellyfin]
      |jellyfin:
      |  baseUrl: "jellyfin.local:8096"
      |  apikey: "jf-key"
      |  users: [alice, bob]
      |embyInstances:
      |  - name: emby-home
      |    baseUrl: "https://emby.example.com/emby"
      |    apikey: "emby-key"
      |    enabled: false
      |notifications:
      |  enabled: true
      |  discordWebhookUrl: "https://discord.com/api/webhooks/1/secret"
      |  ntfyUrl: "https://ntfy.sh"
      |  ntfyTopic: "watchlist"
      |  onError: false
      |""".stripMargin

  private def reader(flat: Map[String, String]): ConfigurationReader = new ConfigurationReader {
    def getConfigOption(key: String): Option[String] = flat.get(key)
  }

  private lazy val flat = FileAndSystemPropertyReader.validateYaml(yaml).fold(fail(_), identity)

  "FileAndSystemPropertyReader.validateYaml" should "flatten instance lists into indexed keys" in {
    flat("radarrInstances.0.name") shouldBe "main"
    flat("radarrInstances.1.routing.genres") shouldBe "Kids,Family"
    flat("radarrInstances.1.routing.default") shouldBe "false"
    flat("sonarr.apikey") shouldBe "legacy-sonarr"
    flat("jellyfin.users") shouldBe "alice,bob"
  }

  "ConfigurationUtils.instanceTargets" should "combine the legacy block with list entries" in {
    val opt = (k: String) => flat.get(k)
    ConfigurationUtils.instanceTargets(opt)("sonarr", "sonarrInstances").map(_.name) shouldBe List("default")
    ConfigurationUtils.instanceTargets(opt)("radarr", "radarrInstances").map(t => t.prefix -> t.name) shouldBe List(
      "radarrInstances.0" -> "main",
      "radarrInstances.1" -> "kids",
      "radarrInstances.2" -> "radarr-3"
    )
  }

  it should "rename duplicate instance names" in {
    val opt = Map("radarr.apikey" -> "a", "radarrInstances.0.apikey" -> "b", "radarrInstances.0.name" -> "default").get _
    ConfigurationUtils.instanceTargets(opt)("radarr", "radarrInstances").map(_.name) shouldBe List("default", "default-2")
  }

  "ConfigurationUtils.parseMediaServers" should "read Jellyfin and Emby servers" in {
    ConfigurationUtils.parseMediaServers(reader(flat)) shouldBe List(
      MediaServerConfig("jellyfin", "jellyfin", Uri.unsafeFromString("http://jellyfin.local:8096"), "jf-key", List("alice", "bob")),
      MediaServerConfig("emby-home", "emby", Uri.unsafeFromString("https://emby.example.com/emby"), "emby-key", Nil, enabled = false)
    )
  }

  "ConfigurationUtils.parseNotifications" should "read channels and event flags" in {
    val n = ConfigurationUtils.parseNotifications(reader(flat))
    n.enabled shouldBe true
    n.discordWebhookUrl shouldBe Some("https://discord.com/api/webhooks/1/secret")
    n.ntfyTopic shouldBe Some("watchlist")
    n.slackWebhookUrl shouldBe None
    n.onError shouldBe false
    n.onMovieAdded shouldBe true
  }

  "ConfigurationUtils.create" should "probe every Sonarr/Radarr instance and keep names and routing" in {
    val config = ConfigurationUtils.create(reader(flat), stubArrClient, startupRetryDelays = Nil).unsafeRunSync()

    config.sonarrInstances.map(s => s.name -> s.sonarrBaseUrl.toString) shouldBe List("default" -> "http://sonarr:8989")
    config.radarrInstances.map(r => r.name -> r.radarrBaseUrl.toString) shouldBe List(
      "main"     -> "http://radarr:7878",
      "kids"     -> "http://radarr-kids:7878",
      "radarr-3" -> "http://radarr-4k:7878"
    )
    config.radarrInstances.map(_.radarrApiKey) shouldBe List("radarr-main", "kids-secret-key", "radarr-4k")
    config.radarrInstances(1).routing shouldBe InstanceRouting(List("Family", "Kids"), Nil, List("Alice"), isDefault = false)
    config.radarrInstances(1).radarrTagIds shouldBe Set(3)
    config.radarrInstances(2).routing.sources shouldBe List("jellyfin")
    config.radarrConfiguration shouldBe config.radarrInstances.headOption
    config.mediaServers.map(_.name) shouldBe List("jellyfin", "emby-home")
    config.notifications.enabled shouldBe true

    val logged = ConfigurationRedactor.redactToString(config)
    List("legacy-sonarr", "radarr-main", "kids-secret-key", "jf-key", "emby-key", "secret").foreach { s =>
      logged should not include s
    }
    logged should include("RadarrConfiguration (kids)")
  }

  /** Answers every Sonarr/Radarr endpoint used during configuration with fixture data. */
  private val stubArrClient: HttpClient = new HttpClient {
    private def resource(name: String) = parse(Source.fromResource(name).getLines().mkString("\n"))

    def httpRequest(method: Method, url: Uri, apiKey: Option[String], payload: Option[Json]): IO[Either[Throwable, Json]] =
      IO.pure(url.path.segments.lastOption.map(_.toString) match {
        case _ if url.host.exists(_.value.contains("plex")) => Left(new RuntimeException("no plex"))
        case Some("health")          => Right(Json.Null)
        case Some("rootFolder")      => resource("rootFolder.json")
        case Some("qualityprofile")  => resource("quality-profile.json")
        case Some("languageprofile") => resource("sonarr-language-profile.json")
        case Some("tag")             => resource("tag-response.json")
        case other                   => Left(new RuntimeException(s"unexpected $other"))
      })
  }

  "InstanceRouting.select" should "route matching items to filtered instances" in {
    val main = "main" -> InstanceRouting()
    val kids = "kids" -> InstanceRouting(genres = List("kids"), isDefault = false)
    val jf   = "jf"   -> InstanceRouting(sources = List("jellyfin"), users = List("bob"), isDefault = false)
    val all  = List(main, kids, jf)

    def route(item: Item) = InstanceRouting.select(all, item)(_._2).map(_._1)

    route(Item("A", Nil, "movie", genres = List("Kids"))) shouldBe List("kids")
    route(Item("B", Nil, "movie", genres = List("Drama"))) shouldBe List("main")
    route(Item("C", Nil, "movie", users = Set("Bob"), source = "jellyfin")) shouldBe List("jf")
    route(Item("D", Nil, "movie", users = Set("alice"), source = "jellyfin")) shouldBe List("main")
    route(Item("E", Nil, "movie", genres = List("kids"), users = Set("bob"), source = "jellyfin")) shouldBe List("kids", "jf")
  }

  it should "fall back to default instances and to every instance when nobody uses filters" in {
    val item = Item("A", Nil, "movie")
    InstanceRouting.select(List(1 -> InstanceRouting(), 2 -> InstanceRouting()), item)(_._2).map(_._1) shouldBe List(1, 2)
    InstanceRouting.select(List(1 -> InstanceRouting(isDefault = false), 2 -> InstanceRouting(isDefault = false)), item)(_._2)
      .map(_._1) shouldBe List(1, 2)
    InstanceRouting.select(List(1 -> InstanceRouting(genres = List("x"))), item)(_._2).map(_._1) shouldBe List(1)
    InstanceRouting.select(List(1 -> InstanceRouting(genres = List("x"), isDefault = false)), item)(_._2) shouldBe Nil
  }
}
