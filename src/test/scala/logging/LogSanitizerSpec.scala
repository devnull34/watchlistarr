package logging

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class LogSanitizerSpec extends AnyFlatSpec with Matchers {

  "LogSanitizer" should "mask secret query parameters" in {
    LogSanitizer("GET https://plex.tv/api/v2/user?X-Plex-Token=abc123&X-Plex-Client-Identifier=w failed") shouldBe
      "GET https://plex.tv/api/v2/user?X-Plex-Token=REDACTED&X-Plex-Client-Identifier=w failed"
    LogSanitizer("http://sonarr/api?apikey=k1&x=1 and http://h/?token=t2") shouldBe
      "http://sonarr/api?apikey=REDACTED&x=1 and http://h/?token=REDACTED"
  }

  it should "mask user info, Plex RSS feed ids and Telegram bot tokens" in {
    LogSanitizer("connecting to https://admin:hunter2@radarr.local:7878/api") shouldBe
      "connecting to https://REDACTED@radarr.local:7878/api"
    LogSanitizer("feed https://rss.plex.tv/0123-abcd-secret?format=json") shouldBe "feed https://rss.plex.tv/REDACTED?format=json"
    LogSanitizer("POST https://api.telegram.org/bot123456:ABC-def_789/sendMessage") shouldBe
      "POST https://api.telegram.org/botREDACTED/sendMessage"
  }

  it should "leave ordinary messages and email addresses alone" in {
    val msg = "Sent Movie \"Dune\" to Radarr (main); notify you@example.com at http://radarr:7878/api/v3/movie"
    LogSanitizer(msg) shouldBe msg
    LogSanitizer("") shouldBe ""
  }

  "InMemoryLogAppender" should "store sanitized messages" in {
    val event = new ch.qos.logback.classic.spi.LoggingEvent()
    event.setLevel(ch.qos.logback.classic.Level.WARN)
    event.setLoggerName("logging.LogSanitizerSpec.probe")
    event.setMessage("failed: https://plex.tv/x?X-Plex-Token=leaky")
    event.setTimeStamp(System.currentTimeMillis())
    val stored = InMemoryLogAppender.render(event)
    stored should not include "leaky"
    stored should include("X-Plex-Token=REDACTED")
  }
}
