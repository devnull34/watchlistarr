package configuration

import org.http4s.Uri
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import scala.concurrent.duration._

class SecretRedactionSpec extends AnyFlatSpec with Matchers {

  private val brokenYaml =
    """sonarr:
      |  apikey: "super-secret-sonarr-key
      |radarr: [unclosed
      |""".stripMargin

  "FileAndSystemPropertyReader.validateYaml" should "report YAML errors without quoting the offending lines" in {
    val err = FileAndSystemPropertyReader.validateYaml(brokenYaml).left.getOrElse(fail("expected an error"))
    err should startWith("Invalid YAML:")
    err should include("line")
    err should not include "super-secret-sonarr-key"
  }

  "FileAndSystemPropertyReader.readFresh" should "fail without quoting the file's content" in {
    val file = Files.createTempFile("watchlistarr", ".yaml")
    Files.write(file, brokenYaml.getBytes(StandardCharsets.UTF_8))
    val err = FileAndSystemPropertyReader.readFresh(file.toFile).left.getOrElse(fail("expected an error"))
    err.getMessage should not include "super-secret-sonarr-key"
  }

  "ConfigDocument.toYaml" should "not quote broken existing YAML either" in {
    val err = ConfigDocument.toYaml(ConfigDocument(), brokenYaml).left.getOrElse(fail("expected an error"))
    err should not include "super-secret-sonarr-key"
  }

  "EnvironmentVariables.lookup" should "map environment variables to configuration keys, ignoring empty values" in {
    val env = Map("SONARR_API_KEY" -> "env-key", "PLEX_TOKEN" -> "", "SMTP_PASSWORD" -> "pw")
    EnvironmentVariables.lookup("sonarr.apikey", env.get) shouldBe Some("env-key")
    EnvironmentVariables.lookup("plex.token", env.get) shouldBe None
    EnvironmentVariables.lookup("notifications.email.password", env.get) shouldBe Some("pw")
    EnvironmentVariables.lookup("unknown.key", env.get) shouldBe None
  }

  it should "map every variable to a distinct key" in {
    val keys = EnvironmentVariables.Mappings.map(_._2)
    keys.distinct.size shouldBe keys.size
    EnvironmentVariables.Mappings.map(_._1).distinct.size shouldBe keys.size
  }

  "ConfigurationRedactor" should "redact user info in base URLs and every secret" in {
    val url = Uri.unsafeFromString("http://admin:hunter2@sonarr:8989")
    val config = Configuration(
      120.seconds,
      19.minutes,
      List(SonarrConfiguration(url, "sonarr-key", 1, "/tv", sonarrBypassIgnored = false, "all", None, Set.empty)),
      List(RadarrConfiguration(url, "radarr-key", 1, None, "/movies", radarrBypassIgnored = false, Set.empty)),
      PlexConfiguration(Set(Uri.unsafeFromString("https://rss.plex.tv/feed-secret")), Set("plex-token"), skipFriendSync = false),
      notifications = NotificationConfiguration(
        enabled = true,
        gotifyToken = Some("gotify-token"),
        ntfyPassword = Some("ntfy-pass"),
        telegram = Some(TelegramConfiguration("1:bot-token", "chat")),
        email = Some(EmailConfiguration("smtp", password = Some("smtp-pass"), from = "a@b.c", to = List("d@e.f")))
      ),
      mediaServers = List(MediaServerConfig("jf", "jellyfin", url, "jf-key")),
      webui = WebUiConfiguration(tlsKeystorePassword = Some("ks-pass"))
    )
    val out = ConfigurationRedactor.redactToString(config)
    List("hunter2", "sonarr-key", "radarr-key", "feed-secret", "plex-token", "gotify-token", "ntfy-pass", "bot-token",
      "smtp-pass", "jf-key", "ks-pass").foreach(secret => out should not include secret)
    out should include("http://sonarr:8989")
  }
}
