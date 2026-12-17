package configuration

import cats.effect.unsafe.implicits.global
import cats.effect.{IO, Ref}
import http.HttpClient
import io.circe.Json
import io.circe.parser.parse
import org.http4s.{Method, Uri}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.duration._

class ConfigFixesSpec extends AnyFlatSpec with Matchers {

  "ConfigurationUtils.instanceTargets" should "ignore legacy env-var instances once config.yaml defines the instance list" in {
    val values = Map("sonarr.apikey" -> "env-key", "sonarrInstances.0.apikey" -> "file-key")
    val opt = values.get _

    ConfigurationUtils.instanceTargets(opt, Some(Set("sonarrInstances.0.apikey")))("sonarr", "sonarrInstances")
      .map(_.name) shouldBe List("sonarr-1")
    // The legacy block is kept when it is in the file itself, or when the file has no instance list
    ConfigurationUtils.instanceTargets(opt, Some(values.keySet))("sonarr", "sonarrInstances")
      .map(_.name) shouldBe List("default", "sonarr-1")
    ConfigurationUtils.instanceTargets(Map("sonarr.apikey" -> "env-key").get _, Some(Set.empty))("sonarr", "sonarrInstances")
      .map(_.name) shouldBe List("default")
    ConfigurationUtils.instanceTargets(opt)("sonarr", "sonarrInstances").map(_.name) shouldBe List("default", "sonarr-1")
  }

  it should "see which keys come from the file through FileAndSystemPropertyReader.readFresh" in {
    val file = File.createTempFile("watchlistarr-h2", ".yaml")
    file.deleteOnExit()
    Files.write(file.toPath, "radarrInstances:\n - apikey: file-key\n".getBytes(StandardCharsets.UTF_8))
    System.setProperty("radarr.apikey", "env-key")
    try {
      val reader = FileAndSystemPropertyReader.readFresh(file).fold(throw _, identity)
      val keys = reader match { case f: FileBackedReader => Some(f.fileKeys); case _ => None }
      keys shouldBe Some(Set("radarrInstances.0.apikey"))
      val opt = (k: String) => reader.getConfigOption(k)
      ConfigurationUtils.instanceTargets(opt, keys)("radarr", "radarrInstances").map(_.name) shouldBe List("radarr-1")
    } finally {
      System.clearProperty("radarr.apikey")
      ()
    }
  }

  "ConfigurationUtils.parseRefreshInterval" should "clamp interval.seconds to at least 10 seconds" in {
    ConfigurationUtils.parseRefreshInterval(None) shouldBe 120.seconds
    ConfigurationUtils.parseRefreshInterval(Some("45")) shouldBe 45.seconds
    ConfigurationUtils.parseRefreshInterval(Some("10")) shouldBe 10.seconds
    ConfigurationUtils.parseRefreshInterval(Some("0")) shouldBe 10.seconds
    ConfigurationUtils.parseRefreshInterval(Some("-5")) shouldBe 10.seconds
    ConfigurationUtils.parseRefreshInterval(Some("soon")) shouldBe 120.seconds
  }

  "ConfigurationUtils.candidateUrls" should "never fall back to local hosts when a base URL is configured" in {
    ConfigurationUtils.candidateUrls(Some("http://sonarr-4k:8989"), 8989) shouldBe List(Uri.unsafeFromString("http://sonarr-4k:8989"))
  }

  /** A Sonarr at http://sonarr:8989 that can be switched off; counts every request it receives. */
  private final class FlakySonarr extends HttpClient {
    @volatile var up: Boolean = true
    val calls = new AtomicInteger(0)
    def httpRequest(method: Method, url: Uri, apiKey: Option[String], payload: Option[Json]): IO[Either[Throwable, Json]] =
      IO {
        calls.incrementAndGet()
        val last = url.path.segments.lastOption.map(_.decoded()).getOrElse("")
        if (!up) Left(new java.net.ConnectException("connection refused"))
        else
          last match {
            case "health" => parse("[]")
            case "rootFolder" => parse("""[{"path": "/tv", "accessible": true}]""")
            case "qualityprofile" => parse("""[{"name": "Any", "id": 1}]""")
            case "languageprofile" => parse("[]")
            case _ => Left(new RuntimeException(s"unexpected $method $url"))
          }
      }
  }

  private def write(file: File, yaml: String, modified: Long): Unit = {
    Files.write(file.toPath, yaml.getBytes(StandardCharsets.UTF_8))
    file.setLastModified(modified)
    ()
  }

  private val sonarrYaml = "sonarr:\n baseUrl: http://sonarr:8989\n apikey: k\n"

  "ConfigReloader" should "retry a failed reload until it succeeds, and only record the file version on success" in {
    val dir = Files.createTempDirectory("watchlistarr-retry").toFile
    val file = new File(dir, "config.yaml")
    write(file, "webui:\n enabled: true\n", 1000000000000L)

    val client = new FlakySonarr
    val initial = ConfigurationUtils.bootstrap(FileAndSystemPropertyReader.readFresh(file).toOption.get)
    val ref = Ref.unsafe[IO, Configuration](initial)
    val applied = Ref.unsafe[IO, Int](0)
    val failed = Ref.unsafe[IO, Int](0)
    val reloader = ConfigReloader
      .create(file, ref, client, _ => applied.update(_ + 1), _ => failed.update(_ + 1), backoff = _ => Duration.Zero)
      .unsafeRunSync()

    write(file, sonarrYaml + "interval:\n seconds: 60\n", 1000000005000L)
    client.up = false
    reloader.reloadIfChanged.unsafeRunSync()
    failed.get.unsafeRunSync() shouldBe 1
    ref.get.unsafeRunSync().sonarrInstances shouldBe Nil

    // Same file, Sonarr back: the watcher retries instead of waiting for another edit
    client.up = true
    reloader.reloadIfChanged.unsafeRunSync()
    applied.get.unsafeRunSync() shouldBe 1
    ref.get.unsafeRunSync().sonarrInstances.map(_.sonarrRootFolder) shouldBe List("/tv")

    reloader.reloadIfChanged.unsafeRunSync()
    applied.get.unsafeRunSync() shouldBe 1

    // An unrelated edit is applied without probing the unchanged Sonarr instance again
    val probes = client.calls.get
    write(file, sonarrYaml + "interval:\n seconds: 90\n", 1000000010000L)
    reloader.reloadIfChanged.unsafeRunSync()
    applied.get.unsafeRunSync() shouldBe 2
    ref.get.unsafeRunSync().refreshInterval shouldBe 90.seconds
    client.calls.get shouldBe probes
  }

  it should "back off before retrying a failed reload of the same file" in {
    val dir = Files.createTempDirectory("watchlistarr-backoff").toFile
    val file = new File(dir, "config.yaml")
    write(file, "webui:\n enabled: true\n", 1000000000000L)

    val client = new FlakySonarr
    client.up = false
    val ref = Ref.unsafe[IO, Configuration](ConfigurationUtils.bootstrap(FileAndSystemPropertyReader.readFresh(file).toOption.get))
    val failed = Ref.unsafe[IO, Int](0)
    val reloader =
      ConfigReloader.create(file, ref, client, onFailed = _ => failed.update(_ + 1)).unsafeRunSync()

    write(file, sonarrYaml, 1000000005000L)
    reloader.reloadIfChanged.unsafeRunSync()
    reloader.reloadIfChanged.unsafeRunSync()
    failed.get.unsafeRunSync() shouldBe 1

    // A new edit is tried right away
    write(file, sonarrYaml + "interval:\n seconds: 30\n", 1000000010000L)
    reloader.reloadIfChanged.unsafeRunSync()
    failed.get.unsafeRunSync() shouldBe 2
  }
}