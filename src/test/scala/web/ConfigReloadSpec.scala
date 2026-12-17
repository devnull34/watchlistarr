package web

import cats.effect.unsafe.implicits.global
import cats.effect.{IO, Ref}
import configuration._
import http.HttpClient
import org.http4s.HttpApp
import org.http4s.client.Client
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import scala.concurrent.duration._

class ConfigReloadSpec extends AnyFlatSpec with Matchers {

  private val offline = HttpClient.fromClient(Client.fromHttpApp(HttpApp.notFound[IO]))

  private def reader(yaml: String): ConfigurationReader =
    new ConfigurationReader {
      private val flat                            = FileAndSystemPropertyReader.validateYaml(yaml).fold(e => throw new Exception(e), identity)
      def getConfigOption(key: String): Option[String] = flat.get(key)
    }

  "ConfigurationUtils.create" should "start with an empty configuration when the Web UI is enabled (fresh container)" in {
    val config = ConfigurationUtils.create(reader("webui:\n  enabled: true\n"), offline, Nil).unsafeRunSync()
    config.syncReady shouldBe false
    config.webui.enabled shouldBe true
    config.sonarrInstances shouldBe Nil
    config.radarrInstances shouldBe Nil
  }

  it should "still require Sonarr or Radarr when the Web UI is disabled" in {
    an[IllegalArgumentException] should be thrownBy ConfigurationUtils.create(reader(""), offline, Nil).unsafeRunSync()
  }

  "ConfigurationUtils.parseWebUi" should "read webui settings with METRICS_PORT as HTTP port fallback" in {
    ConfigurationUtils.parseWebUi(reader("")) shouldBe WebUiConfiguration()
    ConfigurationUtils.parseWebUi(reader("metrics:\n  port: 9191\n")).httpPort shouldBe 9191
    val w = ConfigurationUtils.parseWebUi(
      reader(
        """webui:
          |  enabled: true
          |  httpEnabled: false
          |  httpPort: 8080
          |  httpsEnabled: true
          |  httpsPort: 8443
          |  tlsKeystorePath: /config/my.p12
          |  tlsKeystorePassword: secret
          |metrics:
          |  port: 9191
          |""".stripMargin
      )
    )
    w shouldBe WebUiConfiguration(
      enabled = true,
      httpEnabled = false,
      httpPort = 8080,
      httpsEnabled = true,
      httpsPort = 8443,
      tlsKeystorePath = Some("/config/my.p12"),
      tlsKeystorePassword = Some("secret")
    )
  }

  "ConfigurationUtils.bootstrap" should "build a paused configuration without network calls" in {
    val c = ConfigurationUtils.bootstrap(reader("webui:\n  enabled: true\nplex:\n  token: abc\nsonarr:\n  apikey: x\n"))
    c.syncReady shouldBe false
    c.plexConfiguration.plexTokens shouldBe Set("abc")
    c.webui.enabled shouldBe true
  }

  "ConfigReloader" should "apply external edits of config.yaml without a restart and keep the old config on errors" in {
    val dir  = Files.createTempDirectory("watchlistarr-reload").toFile
    val file = new File(dir, "config.yaml")
    def write(yaml: String, modified: Long): Unit = {
      Files.write(file.toPath, yaml.getBytes(StandardCharsets.UTF_8))
      file.setLastModified(modified)
      ()
    }
    write("webui:\n  enabled: true\ninterval:\n  seconds: 120\n", 1000000000000L)

    val initial = ConfigurationUtils.bootstrap(FileAndSystemPropertyReader.readFresh(file).toOption.get)
    val ref     = Ref.unsafe[IO, Configuration](initial)
    val applied = Ref.unsafe[IO, Int](0)
    val failed  = Ref.unsafe[IO, List[String]](Nil)
    val reloader = ConfigReloader
      .create(file, ref, offline, _ => applied.update(_ + 1), e => failed.update(_ :+ e.message))
      .unsafeRunSync()

    reloader.reloadIfChanged.unsafeRunSync()
    applied.get.unsafeRunSync() shouldBe 0

    write("webui:\n  enabled: true\ninterval:\n  seconds: 45\n", 1000000005000L)
    reloader.reloadIfChanged.unsafeRunSync()
    ref.get.unsafeRunSync().refreshInterval shouldBe 45.seconds
    applied.get.unsafeRunSync() shouldBe 1

    write("interval: [broken", 1000000010000L)
    reloader.reloadIfChanged.unsafeRunSync()
    ref.get.unsafeRunSync().refreshInterval shouldBe 45.seconds
    failed.get.unsafeRunSync() should have size 1
  }

  "ConfigDocument" should "convert legacy single-instance blocks to instance lists and round-trip through YAML" in {
    val yaml =
      """sonarr:
        |  baseUrl: "sonarr:8989"
        |  apikey: "s-key"
        |  tags: [tv]
        |radarrInstances:
        |  - name: kids
        |    apikey: "r-key"
        |    routing:
        |      genres: [Kids]
        |      default: false
        |  - apikey: "r2"
        |emby:
        |  baseUrl: "http://emby:8096"
        |  apikey: "e-key"
        |custom:
        |  keep: yes
        |""".stripMargin
    val doc = ConfigDocument.fromYaml(yaml).fold(fail(_), identity)
    doc.sonarrInstances.map(i => (i.name, i.baseUrl, i.apikey, i.tags)) shouldBe List(("default", "sonarr:8989", "s-key", List("tv")))
    doc.radarrInstances.map(_.name) shouldBe List("kids", "radarr-2")
    doc.radarrInstances.head.routing shouldBe RoutingDoc(genres = List("Kids"), default = false)
    doc.embyInstances.map(_.name) shouldBe List("emby")

    val out = ConfigDocument.toYaml(doc, yaml).fold(fail(_), identity)
    out should not include "\nsonarr:"
    out should include("sonarrInstances:")
    out should include("custom:")
    ConfigDocument.fromYaml(out).fold(fail(_), identity) shouldBe doc

    val flat = FileAndSystemPropertyReader.validateYaml(out).fold(fail(_), identity)
    flat.get("sonarrInstances.0.apikey") shouldBe Some("s-key")
    flat.get("radarrInstances.0.routing.default") shouldBe Some("false")
    flat.get("custom.keep") shouldBe Some("true")
  }
}
