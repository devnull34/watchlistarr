package notifications

import cats.effect.unsafe.implicits.global
import cats.effect.{IO, Ref}
import configuration._
import io.circe.Json
import io.circe.parser.parse
import jakarta.mail.Message
import jakarta.mail.internet.{InternetAddress, MimeMessage}
import model.Item
import org.http4s.client.Client
import org.http4s.{HttpApp, Response, Status}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.util.Base64

/** A request captured by [[NotificationProvidersSpec]]. */
private final case class Sent(host: String, path: String, query: String, headers: Map[String, String], body: String) {
  def json: Json                           = parse(body).fold(e => throw e, identity)
  def header(name: String): Option[String] = headers.get(name.toLowerCase)
}

class NotificationProvidersSpec extends AnyFlatSpec with Matchers {

  private def recordingClient(status: Status = Status.Ok, responseBody: String = ""): (Client[IO], Ref[IO, List[Sent]]) = {
    val ref = Ref.unsafe[IO, List[Sent]](Nil)
    val app = HttpApp[IO] { req =>
      req.bodyText.compile.string.flatMap { body =>
        val sent = Sent(
          req.uri.host.map(_.value).getOrElse(""),
          req.uri.path.renderString,
          req.uri.query.renderString,
          req.headers.headers.map(h => h.name.toString.toLowerCase -> h.value).toMap,
          body
        )
        ref.update(_ :+ sent).as(Response[IO](status).withEntity(responseBody))
      }
    }
    (Client.fromHttpApp(app), ref)
  }

  private val movie = Item("Amélie", List("tmdb://194"), "movie", users = Set("alice"), year = Some(2001), source = "plex")

  private val telegram   = TelegramConfiguration("123456:SECRET-BOT-TOKEN", "-100987", disableNotification = true)
  private val pushover   = PushoverConfiguration("app-token-123", "user-key-456", priority = Some(1), sound = Some("magic"), device = None)
  private val pushbullet = PushbulletConfiguration("o.pushbullet-token", channelTag = Some("my-channel"))
  private val email = EmailConfiguration(
    host = "smtp.example.com",
    port = 587,
    starttls = true,
    username = Some("mailer"),
    password = Some("smtp-secret"),
    from = "watchlistarr@example.com",
    to = List("me@example.com", "you@example.com")
  )

  "NotificationService" should "send a Telegram sendMessage request with the bot token in the path" in {
    val (client, ref) = recordingClient()
    val cfg           = NotificationConfiguration(enabled = true, telegram = Some(telegram))
    new NotificationService(cfg, client).notifyItemAdded(movie, "main").unsafeRunSync()

    val List(sent) = ref.get.unsafeRunSync()
    sent.host shouldBe "api.telegram.org"
    sent.path shouldBe "/bot123456:SECRET-BOT-TOKEN/sendMessage"
    sent.json.hcursor.get[String]("chat_id") shouldBe Right("-100987")
    sent.json.hcursor.get[Boolean]("disable_notification") shouldBe Right(true)
    sent.json.hcursor.get[String]("text").toOption.get should startWith("Movie added: Amélie (2001)\nSent to Radarr (main)")
  }

  it should "send Pushover messages with token, user key and optional fields" in {
    val (client, ref) = recordingClient()
    val cfg           = NotificationConfiguration(enabled = true, pushover = Some(pushover))
    new NotificationService(cfg, client).notifyError("sync", "boom").unsafeRunSync()

    val List(sent) = ref.get.unsafeRunSync()
    sent.host shouldBe "api.pushover.net"
    sent.path shouldBe "/1/messages.json"
    val c = sent.json.hcursor
    c.get[String]("token") shouldBe Right("app-token-123")
    c.get[String]("user") shouldBe Right("user-key-456")
    c.get[String]("title") shouldBe Right("watchlistarr error: sync")
    c.get[String]("message") shouldBe Right("boom")
    c.get[Int]("priority") shouldBe Right(1)
    c.get[String]("sound") shouldBe Right("magic")
    sent.json.asObject.get.contains("device") shouldBe false
  }

  it should "send Pushbullet note pushes with the Access-Token header" in {
    val (client, ref) = recordingClient()
    val cfg           = NotificationConfiguration(enabled = true, pushbullet = Some(pushbullet))
    new NotificationService(cfg, client).notifyItemAdded(movie.copy(category = "show"), "anime").unsafeRunSync()

    val List(sent) = ref.get.unsafeRunSync()
    sent.host shouldBe "api.pushbullet.com"
    sent.path shouldBe "/v2/pushes"
    sent.header("Access-Token") shouldBe Some("o.pushbullet-token")
    val c = sent.json.hcursor
    c.get[String]("type") shouldBe Right("note")
    c.get[String]("title") shouldBe Right("Series added: Amélie (2001)")
    c.get[String]("body").toOption.get should include("Sonarr (anime)")
    c.get[String]("channel_tag") shouldBe Right("my-channel")
    sent.json.asObject.get.contains("device_iden") shouldBe false
  }

  it should "publish to ntfy as JSON to the server root, with a Bearer token" in {
    val (client, ref) = recordingClient()
    val cfg = NotificationConfiguration(
      enabled = true,
      ntfyUrl = Some("https://ntfy.test"),
      ntfyTopic = Some("movies"),
      ntfyToken = Some("tk_abc"),
      ntfyUsername = Some("ignored"),
      ntfyPassword = Some("ignored")
    )
    new NotificationService(cfg, client).notifyItemAdded(movie, "main").unsafeRunSync()

    val List(sent) = ref.get.unsafeRunSync()
    sent.host shouldBe "ntfy.test"
    sent.path should (equal("") or equal("/"))
    sent.header("Title") shouldBe None
    sent.header("Authorization") shouldBe Some("Bearer tk_abc")
    sent.header("Content-Type").get should include("application/json")
    val c = sent.json.hcursor
    c.get[String]("topic") shouldBe Right("movies")
    c.get[String]("title") shouldBe Right("Movie added: Amélie (2001)")
    c.get[String]("message").toOption.get should include("Radarr (main)")
  }

  it should "use Basic auth for ntfy with a username and password and split a full topic URL" in {
    val (client, ref) = recordingClient()
    val cfg = NotificationConfiguration(
      enabled = true,
      ntfyUrl = Some("https://ntfy.test/sub/alerts/"),
      ntfyUsername = Some("phil"),
      ntfyPassword = Some("pa:ss")
    )
    new NotificationService(cfg, client).sendTest(Some("ntfy")).unsafeRunSync() shouldBe List("ntfy" -> Right(()))

    val List(sent) = ref.get.unsafeRunSync()
    sent.path shouldBe "/sub"
    sent.json.hcursor.get[String]("topic") shouldBe Right("alerts")
    sent.header("Authorization") shouldBe Some("Basic " + Base64.getEncoder.encodeToString("phil:pa:ss".getBytes("UTF-8")))
  }

  it should "send the Gotify token as X-Gotify-Key, never in the query string" in {
    val (client, ref) = recordingClient()
    val cfg           = NotificationConfiguration(enabled = true, gotifyUrl = Some("https://gotify.test/"), gotifyToken = Some("Agotify123"))
    new NotificationService(cfg, client).sendTest(Some("gotify")).unsafeRunSync()

    val List(sent) = ref.get.unsafeRunSync()
    sent.path shouldBe "/message"
    sent.query shouldBe ""
    sent.header("X-Gotify-Key") shouldBe Some("Agotify123")
  }

  it should "list the new channels and include them in test notifications" in {
    val (client, _) = recordingClient()
    val sentMail    = Ref.unsafe[IO, List[MimeMessage]](Nil)
    val cfg = NotificationConfiguration(
      telegram = Some(telegram),
      pushover = Some(pushover),
      pushbullet = Some(pushbullet),
      email = Some(email)
    )
    val service = new NotificationService(cfg, client, m => sentMail.update(_ :+ m))
    service.channels shouldBe List("telegram", "pushover", "pushbullet", "email")
    service.enabled shouldBe false // notifications.enabled is off, tests still go out

    val results = service.sendTest().unsafeRunSync()
    results.map(_._1) shouldBe List("telegram", "pushover", "pushbullet", "email")
    results.foreach(_._2 shouldBe Right(()))
    sentMail.get.unsafeRunSync().map(_.getSubject) shouldBe List("watchlistarr test notification")
  }

  it should "mask tokens and URLs in delivery errors" in {
    val (client, _) = recordingClient(Status.Unauthorized, "bad token 123456:SECRET-BOT-TOKEN for https://api.telegram.org/bot123456:SECRET-BOT-TOKEN/x")
    val cfg         = NotificationConfiguration(enabled = true, telegram = Some(telegram))
    val List(("telegram", Left(err))) = new NotificationService(cfg, client).sendTest(Some("telegram")).unsafeRunSync()
    err should include("401")
    err should not include "SECRET-BOT-TOKEN"

    val failing = Client[IO](_ =>
      cats.effect.Resource.eval(IO.raiseError(new java.net.ConnectException("refused: https://gotify.test/message?token=Agotify123")))
    )
    val gotify = NotificationConfiguration(gotifyUrl = Some("https://gotify.test"), gotifyToken = Some("Agotify123"))
    val List(("gotify", Left(connErr))) = new NotificationService(gotify, failing).sendTest(Some("gotify")).unsafeRunSync()
    connErr should include("ConnectException")
    connErr should not include "token="
    connErr should not include "Agotify123"
  }

  "NotificationService.sanitize" should "strip URL paths, queries, user info and configured secrets" in {
    NotificationService.sanitize("failed https://user:pw@hooks.test/path/abc?key=1 now", Nil) shouldBe "failed https://hooks.test/*** now"
    NotificationService.sanitize("token mysecret leaked", List("mysecret")) shouldBe "token *** leaked"
  }

  "NotificationService email" should "collapse CR/LF in the subject so titles can't inject mail headers" in {
    val n   = Notification("movie_added", "Movie added: Evil\r\nBcc: victim@example.com", "body")
    val msg = NotificationService.buildEmail(email, n)
    msg.getSubject should not include "\n"
    msg.getSubject should not include "\r"
    msg.getHeader("Bcc") shouldBe null
    NotificationService.singleLine(" a\r\nb\tc ") shouldBe "a  b c"
  }

  it should "build a UTF-8 message with STARTTLS session settings" in {
    val n   = Notification("movie_added", "Movie added: Amélie (2001)", "Sent to Radarr (main)")
    val msg = NotificationService.buildEmail(email, n)
    msg.getFrom.toList shouldBe List(new InternetAddress("watchlistarr@example.com"))
    msg.getRecipients(Message.RecipientType.TO).map(_.toString).toList shouldBe List("me@example.com", "you@example.com")
    msg.getSubject shouldBe "Movie added: Amélie (2001)"
    msg.getContent.toString should startWith("Sent to Radarr (main)")

    val props = msg.getSession.getProperties
    props.getProperty("mail.transport.protocol") shouldBe "smtp"
    props.getProperty("mail.smtp.host") shouldBe "smtp.example.com"
    props.getProperty("mail.smtp.port") shouldBe "587"
    props.getProperty("mail.smtp.starttls.enable") shouldBe "true"
    props.getProperty("mail.smtp.starttls.required") shouldBe "true"
    props.getProperty("mail.smtp.auth") shouldBe "true"
  }

  it should "use SMTPS for implicit TLS" in {
    val props = NotificationService.mailSession(email.copy(port = 465, tls = true, starttls = false, username = None)).getProperties
    props.getProperty("mail.transport.protocol") shouldBe "smtps"
    props.getProperty("mail.smtps.ssl.enable") shouldBe "true"
    props.getProperty("mail.smtps.port") shouldBe "465"
    props.getProperty("mail.smtps.auth") shouldBe "false"
    props.getProperty("mail.smtp.starttls.enable") shouldBe null
  }

  it should "report SMTP failures without the password" in {
    val (client, _) = recordingClient()
    val cfg         = NotificationConfiguration(email = Some(email))
    val failing     = new NotificationService(cfg, client, _ => IO.raiseError(new RuntimeException("auth failed for smtp-secret")))
    val List(("email", Left(err))) = failing.sendTest(Some("email")).unsafeRunSync()
    err should include("auth failed")
    err should not include "smtp-secret"
  }

  "NotificationService.itemAdded" should "name the instance the item was sent to" in {
    val n = NotificationService.itemAdded(movie, "radarr-4k")
    n.message should include("Radarr (radarr-4k)")
    n.message should not include "default"
    n.data.hcursor.get[String]("instance") shouldBe Right("radarr-4k")
  }
}
