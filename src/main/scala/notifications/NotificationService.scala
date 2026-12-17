package notifications

import cats.effect.IO
import cats.syntax.all._
import configuration.NotificationConfiguration
import io.circe.Json
import model.Item
import org.http4s.circe._
import org.http4s.client.Client
import org.http4s.{Header, Method, Request, Uri}
import org.slf4j.LoggerFactory
import org.typelevel.ci.CIString

import java.time.Instant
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

/** Delivers notifications to Discord, Slack, a generic JSON webhook, ntfy and Gotify.
  *
  * Every configured channel receives every enabled event. Delivery failures are logged as warnings and never propagate,
  * so notifications can't break a sync.
  */
final class NotificationService(config: NotificationConfiguration, client: Client[IO]) extends Notifier {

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
      Gotify  -> (config.gotifyUrl.isDefined && config.gotifyToken.isDefined)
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
    IO.defer(buildRequest(channel, notification) match {
      case Left(err)      => IO.pure(Left(err))
      case Right(request) => execute(request)
    }).handleError(err => Left(err.toString))

  private def buildRequest(channel: String, n: Notification): Either[String, Request[IO]] = channel match {
    case Discord => url(config.discordWebhookUrl, Discord).map(post(_).withEntity(discordPayload(n)))
    case Slack   => url(config.slackWebhookUrl, Slack).map(post(_).withEntity(slackPayload(n)))
    case Webhook => url(config.webhookUrl, Webhook).map(post(_).withEntity(webhookPayload(n)))
    case Ntfy    => ntfyUri.map(post(_).withEntity(n.message).putHeaders(Header.Raw(CIString("Title"), n.title)))
    case Gotify  => gotifyUri.map(post(_).withEntity(gotifyPayload(n)))
    case other   => Left(s"Unknown channel '$other'")
  }

  /** `ntfyUrl` is the server (`https://ntfy.sh`) with `ntfyTopic`, or a full topic URL when no topic is given. */
  private def ntfyUri: Either[String, Uri] =
    url(config.ntfyUrl, Ntfy).map(base => config.ntfyTopic.fold(base)(topic => base / topic))

  private def gotifyUri: Either[String, Uri] =
    for {
      base  <- url(config.gotifyUrl, Gotify)
      token <- config.gotifyToken.toRight("gotifyToken is not set")
    } yield (base / "message").withQueryParam("token", token)

  private def execute(request: Request[IO]): IO[Either[String, Unit]] =
    client
      .run(request)
      .use { response =>
        if (response.status.isSuccess) IO.pure(Right(()))
        else response.bodyText.compile.string.handleError(_ => "").map(b => Left(s"HTTP ${response.status.code} ${b.take(200)}"))
      }
      .timeout(RequestTimeout)
}

object NotificationService {

  val Discord = "discord"
  val Slack   = "slack"
  val Webhook = "webhook"
  val Ntfy    = "ntfy"
  val Gotify  = "gotify"

  private val RequestTimeout = 15.seconds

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

  private def colorFor(event: String): Int = event match {
    case "error" | "token_expired" => 0xe74c3c
    case "test"                    => 0x3498db
    case _                         => 0x2ecc71
  }
}
