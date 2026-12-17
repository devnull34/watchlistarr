package configuration

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class NotificationConfigSpec extends AnyFlatSpec with Matchers {

  private def reader(values: Map[String, String]): ConfigurationReader = new ConfigurationReader {
    def getConfigOption(key: String): Option[String] = values.get(key)
  }

  private val yaml =
    """notifications:
      |  enabled: true
      |  ntfyUrl: "https://ntfy.example"
      |  ntfyTopic: "wl"
      |  ntfyToken: "tk_1"
      |  telegram:
      |    botToken: "123:abc"
      |    chatId: "42"
      |    disableNotification: true
      |  pushover:
      |    appToken: "app"
      |    userKey: "user"
      |    priority: 5
      |    sound: "pushover"
      |  pushbullet:
      |    accessToken: "o.tok"
      |    deviceIden: "dev1"
      |  email:
      |    host: "smtp.example.com"
      |    tls: true
      |    username: "u"
      |    password: "p"
      |    from: "wl@example.com"
      |    to:
      |      - "a@example.com"
      |      - "b@example.com"
      |webui:
      |  tlsHostnames:
      |    - "watchlistarr.home.arpa"
      |    - "192.168.1.10"
      |""".stripMargin

  private def flat: Map[String, String] = FileAndSystemPropertyReader.validateYaml(yaml).fold(e => fail(e), identity)

  "ConfigurationUtils.parseNotifications" should "parse ntfy auth, Telegram, Pushover, Pushbullet and email" in {
    val n = ConfigurationUtils.parseNotifications(reader(flat))
    n.ntfyToken shouldBe Some("tk_1")
    n.telegram shouldBe Some(TelegramConfiguration("123:abc", "42", disableNotification = true))
    n.pushover shouldBe Some(PushoverConfiguration("app", "user", priority = Some(2), sound = Some("pushover"), device = None))
    n.pushbullet shouldBe Some(PushbulletConfiguration("o.tok", None, Some("dev1")))
    n.email shouldBe Some(
      EmailConfiguration(
        host = "smtp.example.com",
        port = 465,
        tls = true,
        starttls = false,
        username = Some("u"),
        password = Some("p"),
        from = "wl@example.com",
        to = List("a@example.com", "b@example.com")
      )
    )
    n.secrets should contain allOf ("tk_1", "123:abc", "o.tok")
  }

  it should "leave providers unset when a required field is missing" in {
    val n = ConfigurationUtils.parseNotifications(
      reader(
        Map(
          Keys.telegramBotToken      -> "123:abc",
          Keys.pushoverUserKey       -> "user",
          Keys.emailHost             -> "smtp.example.com",
          Keys.emailFrom             -> "wl@example.com",
          Keys.pushbulletChannelTag  -> "chan"
        )
      )
    )
    n.telegram shouldBe None
    n.pushover shouldBe None
    n.pushbullet shouldBe None
    n.email shouldBe None
  }

  it should "default email to STARTTLS on port 587" in {
    val n = ConfigurationUtils.parseNotifications(
      reader(Map(Keys.emailHost -> "smtp", Keys.emailFrom -> "a@b.c", Keys.emailTo -> "x@y.z, w@y.z"))
    )
    n.email.map(e => (e.port, e.tls, e.starttls, e.to)) shouldBe Some((587, false, true, List("x@y.z", "w@y.z")))
  }

  "ConfigurationUtils.parseWebUi" should "read the extra TLS host names" in {
    ConfigurationUtils.parseWebUi(reader(flat)).tlsHostnames shouldBe List("watchlistarr.home.arpa", "192.168.1.10")
  }

  "ConfigDocument" should "round-trip the new notification providers and TLS host names through YAML" in {
    val doc = ConfigDocument.fromFlat(flat)
    doc.notifications.telegram shouldBe TelegramDoc("123:abc", "42", disableNotification = true)
    doc.notifications.pushover.priority shouldBe "5"
    doc.notifications.email.tls shouldBe true
    doc.notifications.email.starttls shouldBe false
    doc.webui.tlsHostnames shouldBe List("watchlistarr.home.arpa", "192.168.1.10")

    val fixed   = doc.copy(notifications = doc.notifications.copy(pushover = doc.notifications.pushover.copy(priority = "-1")))
    val written = ConfigDocument.toYaml(fixed).fold(e => fail(e), identity)
    written should include("telegram:")
    written should include("pushbullet:")
    ConfigDocument.fromYaml(written).fold(e => fail(e), identity) shouldBe fixed
  }

  it should "reject an out-of-range Pushover priority and conflicting SMTP security" in {
    val base = ConfigDocument()
    ConfigDocument.validate(base.copy(notifications = NotificationsDoc(pushover = PushoverDoc(priority = "5")))) shouldBe a[Left[_, _]]
    ConfigDocument.validate(base.copy(notifications = NotificationsDoc(email = EmailDoc(tls = true, starttls = true)))) shouldBe
      a[Left[_, _]]
    ConfigDocument.validate(base) shouldBe Right(())
  }

  it should "not write empty provider sections" in {
    val written = ConfigDocument.toYaml(ConfigDocument()).fold(e => fail(e), identity)
    written should not include "telegram"
    written should not include "pushover"
    written should not include "pushbullet"
    written should not include "email"
  }
}
