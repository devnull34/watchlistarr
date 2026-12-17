package notifications

import cats.effect.IO
import cats.syntax.all._
import configuration.{EmailConfiguration, NotificationConfiguration}
import io.circe.Json
import jakarta.mail.internet.{InternetAddress, MimeMessage}
import jakarta.mail.{Authenticator, Message, PasswordAuthentication, Session, Transport}
import model.Item
import org.http4s.circe._
import org.http4s.client.Client
import org.http4s.headers.Authorization
import org.http4s.{BasicCredentials, Credentials, AuthScheme, Header, Method, Request, Uri}
import org.slf4j.LoggerFactory
import org.typelevel.ci.CIString

import java.nio.charset.StandardCharsets
import java.time.Instant
import java.util.{Date, Properties}
import scala.concurrent.duration._

/** Sync events that can be pushed to the user. Implementations must never fail: errors are logged and swallowed. */
trait Notifier {

  /** Whether any event may be delivered at all. */
  def enabled: Boolean

  def notifyItemAdded(item: Item, instanceName: String): IO[Unit]

  def notifyError(context: String, detail: String): IO[Unit]

  def notifyTokenExpired(serverType: String, detail: String): IO[Unit]
}

object Notifier {

  /** Notifier that drops every event, used when notifications are not wired (e.g. tests, one-off tools). */
  val noop: Notifier = new Notifier {
    val enabled: Boolean                                            = false
    def notifyItemAdded(item: Item, instanceName: String): IO[Unit] = IO.unit
    def notifyError(context: String, detail: String): IO[Unit]      = IO.unit
    def notifyTokenExpired(serverType: String, detail: String): IO[Unit] = IO.unit
  }
}

/** A rendered notification, independent of the channel it is delivered to.
  *
  * @param event
  *   machine-readable event name (`movie_added`, `series_added`, `error`, `token_expired`, `test`)
  * @param data
  *   extra structured fields, only sent to the generic JSON webhook
  */
final case class Notification(event: String, title: String, message: String, data: Json = Json.obj())

/** Delivers notifications to Discord, Slack, a generic JSON webhook, ntfy, Gotify, Telegram, Pushover, Pushbullet and
  * email (SMTP).
  *
  * Every configured channel receives every enabled event. Delivery failures are logged as warnings (with URLs and
  * secrets masked) and never propagate, so notifications can't break a sync.
  *
  * @param mailer
  *   sends a built email, `Transport.send` by default (replaced in tests)
  */
final class NotificationService(
    config: NotificationConfiguration,
    client: Client[IO],
    mailer: MimeMessage => IO[Unit] = NotificationService.smtpSend
) extends Notifier {

  import NotificationService._

  private val logger = LoggerFactory.getLogger(getClass)

  def enabled: Boolean = config.enabled && channels.nonEmpty

  /** Names of the channels that have enough settings to be used. */
  def channels: List[String] =
    List(
      Discord -> config.discordWebhookUrl.isDefined,
      Slack   -> config.slackWebhookUrl.isDefined,
      Webhook -> config.webhookUrl.isDefined,
      Ntfy    -> config.ntfyUrl.isDefined,
      Gotify     -> (config.gotifyUrl.isDefined && config.gotifyToken.isDefined),
      Telegram   -> config.telegram.isDefined,
      Pushover   -> config.pushover.isDefined,
      Pushbullet -> config.pushbullet.isDefined,
      Email      -> config.email.isDefined
    ).collect { case (name, true) => name }

  def notifyItemAdded(item: Item, instanceName: String): IO[Unit] = {
    val isShow = item.category == "show"
    val wanted = if (isShow) config.onSeriesAdded else config.onMovieAdded
    publishIf(wanted)(itemAdded(item, instanceName))
  }

  def notifyError(context: String, detail: String): IO[Unit] =
    publishIf(config.onError)(Notification("error", s"watchlistarr error: $context", detail))

  def notifyTokenExpired(serverType: String, detail: String): IO[Unit] =
    publishIf(config.onTokenExpired)(
      Notification("token_expired", s"watchlistarr: $serverType token expired", detail, Json.obj("server" -> Json.fromString(serverType)))
    )

  /** Sends a test message to one channel (by name) or to all configured channels, regardless of the `enabled` and
    * per-event flags. Returns the result per channel; an unknown or unconfigured channel yields a `Left`.
    */
  def sendTest(channel: Option[String] = None): IO[List[(String, Either[String, Unit])]] = {
    val test    = Notification("test", "watchlistarr test notification", "If you can read this, notifications work.")
    val targets = channel.fold(channels)(c => List(c.toLowerCase))
    targets.traverse { name =>
      if (channels.contains(name)) deliver(name, test).map(name -> _)
      else IO.pure(name -> Left(s"Channel '$name' is not configured"))
    }
  }

  private def publishIf(wanted: Boolean)(notification: => Notification): IO[Unit] =
    publish(notification).whenA(config.enabled && wanted)

  /** Delivers to every configured channel, logging failures. Never fails. */
  private def publish(notification: Notification): IO[Unit] =
    channels.traverse_ { name =>
      deliver(name, notification).flatMap {
        case Right(_)  => IO(logger.debug(s"Sent ${notification.event} notification via $name"))
        case Left(err) => IO(logger.warn(s"Unable to send ${notification.event} notification via $name: $err"))
      }
    }

  private def deliver(channel: String, notification: Notification): IO[Either[String, Unit]] =
    IO.defer {
      if (channel == Email) sendEmail(notification)
      else
        buildRequest(channel, notification) match {
          case Left(err)      => IO.pure(Left(err))
          case Right(request) => execute(request)
        }
    }.handleError(err => Left(sanitize(describe(err), config.secrets)))

  private[notifications] def buildRequest(channel: String, n: Notification): Either[String, Request[IO]] = channel match {
    case Discord => url(config.discordWebhookUrl, Discord).map(post(_).withEntity(discordPayload(n)))
    case Slack   => url(config.slackWebhookUrl, Slack).map(post(_).withEntity(slackPayload(n)))
    case Webhook => url(config.webhookUrl, Webhook).map(post(_).withEntity(webhookPayload(n)))
    case Ntfy    => ntfyTarget.map { case (base, topic) => withNtfyAuth(post(base).withEntity(ntfyPayload(topic, n))) }
    case Gotify =>
      for {
        base  <- url(config.gotifyUrl, Gotify)
        token <- config.gotifyToken.toRight("gotifyToken is not set")
      } yield post(base / "message").withEntity(gotifyPayload(n)).putHeaders(Header.Raw(CIString("X-Gotify-Key"), token))
    case Telegram =>
      config.telegram.toRight("Telegram is not configured").map { t =>
        post(TelegramApi / s"bot${t.botToken}" / "sendMessage").withEntity(telegramPayload(t, n))
      }
    case Pushover => config.pushover.toRight("Pushover is not configured").map(p => post(PushoverApi).withEntity(pushoverPayload(p, n)))
    case Pushbullet =>
      config.pushbullet.toRight("Pushbullet is not configured").map { p =>
        post(PushbulletApi).withEntity(pushbulletPayload(p, n)).putHeaders(Header.Raw(CIString("Access-Token"), p.accessToken))
      }
    case other => Left(s"Unknown channel '$other'")
  }

  /** ntfy JSON publishing: the server root and the topic. `ntfyUrl` is the server (`https://ntfy.sh`) with `ntfyTopic`,
    * or a full topic URL (`https://ntfy.sh/movies`) when no topic is given.
    */
  private[notifications] def ntfyTarget: Either[String, (Uri, String)] =
    url(config.ntfyUrl, Ntfy).flatMap { base =>
      config.ntfyTopic match {
        case Some(topic) => Right(base -> topic)
        case None =>
          val segments = base.path.segments
          segments.lastOption.map(_.decoded()).filter(_.nonEmpty) match {
            case Some(topic) => Right(base.withPath(Uri.Path(segments.dropRight(1), absolute = true)) -> topic)
            case None        => Left("ntfyTopic is not set and ntfyUrl has no topic")
          }
      }
    }

  /** Access token (`Bearer`) wins over username/password (`Basic`). */
  private def withNtfyAuth(request: Request[IO]): Request[IO] =
    (config.ntfyToken, config.ntfyUsername, config.ntfyPassword) match {
      case (Some(token), _, _)       => request.putHeaders(Authorization(Credentials.Token(AuthScheme.Bearer, token)))
      case (None, Some(u), Some(pw)) => request.putHeaders(Authorization(BasicCredentials(u, pw)))
      case _                         => request
    }

  private def sendEmail(n: Notification): IO[Either[String, Unit]] =
    config.email match {
      case None    => IO.pure(Left("Email is not configured"))
      case Some(e) => IO.blocking(buildEmail(e, n)).flatMap(mailer).timeout(RequestTimeout * 2).as(Right(()))
    }

  private def execute(request: Request[IO]): IO[Either[String, Unit]] =
    client
      .run(request)
      .use { response =>
        if (response.status.isSuccess) IO.pure(Right(()))
        else
          response.bodyText.compile.string
            .handleError(_ => "")
            .map(b => Left(sanitize(s"HTTP ${response.status.code} ${b.take(200)}", config.secrets)))
      }
      .timeout(RequestTimeout)
}

object NotificationService {

  val Discord = "discord"
  val Slack   = "slack"
  val Webhook = "webhook"
  val Ntfy    = "ntfy"
  val Gotify     = "gotify"
  val Telegram   = "telegram"
  val Pushover   = "pushover"
  val Pushbullet = "pushbullet"
  val Email      = "email"

  private val RequestTimeout = 15.seconds

  private val TelegramApi   = Uri.unsafeFromString("https://api.telegram.org")
  private val PushoverApi   = Uri.unsafeFromString("https://api.pushover.net/1/messages.json")
  private val PushbulletApi = Uri.unsafeFromString("https://api.pushbullet.com/v2/pushes")

  private val UrlPattern = """(?i)\b([a-z][a-z0-9+.-]*://)([^/\s?#@]*@)?([^/\s?#]+)[^\s"'<>]*""".r

  /** Error text that is safe to log: URLs keep only scheme and host (paths and queries often embed tokens, e.g.
    * Telegram's `/bot<token>/`), user info is dropped, and every configured secret is masked.
    */
  private[notifications] def sanitize(message: String, secrets: List[String]): String = {
    val noUrls = UrlPattern.replaceAllIn(message, m => scala.util.matching.Regex.quoteReplacement(s"${m.group(1)}${m.group(3)}/***"))
    secrets.distinct.sortBy(-_.length).foldLeft(noUrls)((acc, secret) => acc.replace(secret, "***"))
  }

  private def describe(err: Throwable): String =
    Option(err.getMessage).filter(_.nonEmpty).fold(err.getClass.getSimpleName)(m => s"${err.getClass.getSimpleName}: $m")

  /** `Transport.send` on the blocking pool. */
  val smtpSend: MimeMessage => IO[Unit] = message => IO.blocking(Transport.send(message))

  /** SMTP session for `e`. Timeouts keep a dead server from hanging the sync. */
  private[notifications] def mailSession(e: EmailConfiguration): Session = {
    val props = new Properties()
    val proto = if (e.tls) "smtps" else "smtp"
    props.put("mail.transport.protocol", proto)
    props.put(s"mail.$proto.host", e.host)
    props.put(s"mail.$proto.port", e.port.toString)
    props.put(s"mail.$proto.connectiontimeout", "10000")
    props.put(s"mail.$proto.timeout", "15000")
    props.put(s"mail.$proto.writetimeout", "15000")
    props.put(s"mail.$proto.auth", e.username.isDefined.toString)
    if (e.tls) {
      props.put("mail.smtps.ssl.enable", "true")
      props.put("mail.smtps.ssl.checkserveridentity", "true")
    }
    if (e.starttls) {
      props.put("mail.smtp.starttls.enable", "true")
      props.put("mail.smtp.starttls.required", "true")
      props.put("mail.smtp.ssl.checkserveridentity", "true")
    }
    val auth = e.username.map { user =>
      new Authenticator {
        override def getPasswordAuthentication: PasswordAuthentication = new PasswordAuthentication(user, e.password.getOrElse(""))
      }
    }
    Session.getInstance(props, auth.orNull)
  }

  /** A plain-text UTF-8 email for `n`. The subject is collapsed to one line: titles contain Plex/Jellyfin item names,
    * and a CR/LF there must never start a new mail header.
    */
  private[notifications] def buildEmail(e: EmailConfiguration, n: Notification): MimeMessage = {
    val message = new MimeMessage(mailSession(e))
    message.setFrom(new InternetAddress(e.from, true))
    message.setRecipients(Message.RecipientType.TO, e.to.map(a => new InternetAddress(a, true): jakarta.mail.Address).toArray)
    message.setSubject(singleLine(n.title), StandardCharsets.UTF_8.name())
    message.setText(s"${n.message}\n\n-- \nwatchlistarr (${n.event})", StandardCharsets.UTF_8.name())
    message.setSentDate(new Date())
    message.setHeader("X-Mailer", "watchlistarr")
    message
  }

  /** Replaces line breaks and other control characters with spaces. */
  private[notifications] def singleLine(s: String): String = s.map(c => if (c.isControl) ' ' else c).trim

  private def post(uri: Uri): Request[IO] = Request[IO](Method.POST, uri)

  /** Parses a configured URL without ever echoing it, since webhook URLs embed secrets. */
  private def url(raw: Option[String], channel: String): Either[String, Uri] =
    raw.toRight(s"$channel URL is not set").flatMap(u => Uri.fromString(u.stripSuffix("/")).left.map(_ => s"$channel URL is invalid"))

  private[notifications] def itemAdded(item: Item, instanceName: String): Notification = {
    val (kind, app, event) = if (item.category == "show") ("Series", "Sonarr", "series_added") else ("Movie", "Radarr", "movie_added")
    val year               = item.year.fold("")(y => s" ($y)")
    val requestedBy        = if (item.users.isEmpty) "" else s", requested by ${item.users.toList.sorted.mkString(", ")}"
    Notification(
      event,
      s"$kind added: ${item.title}$year",
      s"Sent to $app ($instanceName) from ${item.source}$requestedBy",
      Json.obj(
        "title"    -> Json.fromString(item.title),
        "year"     -> item.year.fold(Json.Null)(Json.fromInt),
        "category" -> Json.fromString(item.category),
        "source"   -> Json.fromString(item.source),
        "users"    -> Json.fromValues(item.users.toList.sorted.map(Json.fromString)),
        "guids"    -> Json.fromValues(item.guids.map(Json.fromString)),
        "instance" -> Json.fromString(instanceName)
      )
    )
  }

  private[notifications] def discordPayload(n: Notification): Json =
    Json.obj(
      "username" -> Json.fromString("watchlistarr"),
      "embeds" -> Json.arr(
        Json.obj(
          "title"       -> Json.fromString(n.title),
          "description" -> Json.fromString(n.message),
          "color"       -> Json.fromInt(colorFor(n.event))
        )
      )
    )

  private[notifications] def slackPayload(n: Notification): Json =
    Json.obj("text" -> Json.fromString(s"*${n.title}*\n${n.message}"))

  private[notifications] def webhookPayload(n: Notification): Json =
    Json.obj(
      "event"     -> Json.fromString(n.event),
      "title"     -> Json.fromString(n.title),
      "message"   -> Json.fromString(n.message),
      "timestamp" -> Json.fromString(Instant.now().toString),
      "data"      -> n.data
    )

  private[notifications] def gotifyPayload(n: Notification): Json =
    Json.obj(
      "title"    -> Json.fromString(n.title),
      "message"  -> Json.fromString(n.message),
      "priority" -> Json.fromInt(if (n.event == "error" || n.event == "token_expired") 8 else 5)
    )

  /** ntfy JSON publish body (`POST /`): non-ASCII titles are safe in JSON, unlike in a `Title` header. */
  private[notifications] def ntfyPayload(topic: String, n: Notification): Json =
    Json.obj(
      "topic"    -> Json.fromString(topic),
      "title"    -> Json.fromString(n.title),
      "message"  -> Json.fromString(n.message),
      "priority" -> Json.fromInt(if (n.event == "error" || n.event == "token_expired") 4 else 3),
      "tags"     -> Json.arr(Json.fromString(tagFor(n.event)))
    )

  private[notifications] def telegramPayload(t: configuration.TelegramConfiguration, n: Notification): Json =
    Json.obj(
      "chat_id"              -> Json.fromString(t.chatId),
      "text"                 -> Json.fromString(s"${n.title}\n${n.message}"),
      "disable_notification" -> Json.fromBoolean(t.disableNotification)
    )

  private[notifications] def pushoverPayload(p: configuration.PushoverConfiguration, n: Notification): Json =
    Json
      .obj(
        "token"    -> Json.fromString(p.appToken),
        "user"     -> Json.fromString(p.userKey),
        "title"    -> Json.fromString(n.title),
        "message"  -> Json.fromString(n.message),
        "priority" -> p.priority.fold(Json.Null)(Json.fromInt),
        "sound"    -> p.sound.fold(Json.Null)(Json.fromString),
        "device"   -> p.device.fold(Json.Null)(Json.fromString)
      )
      .dropNullValues

  private[notifications] def pushbulletPayload(p: configuration.PushbulletConfiguration, n: Notification): Json =
    Json
      .obj(
        "type"        -> Json.fromString("note"),
        "title"       -> Json.fromString(n.title),
        "body"        -> Json.fromString(n.message),
        "channel_tag" -> p.channelTag.fold(Json.Null)(Json.fromString),
        "device_iden" -> p.deviceIden.fold(Json.Null)(Json.fromString)
      )
      .dropNullValues

  private def tagFor(event: String): String = event match {
    case "error" | "token_expired" => "warning"
    case "test"                    => "bell"
    case "series_added"            => "tv"
    case _                         => "movie_camera"
  }

  private def colorFor(event: String): Int = event match {
    case "error" | "token_expired" => 0xe74c3c
    case "test"                    => 0x3498db
    case _                         => 0x2ecc71
  }
}
