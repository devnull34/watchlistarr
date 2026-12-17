package http

import cats.effect.{IO, Resource}
import com.github.blemale.scaffeine.{Cache, Scaffeine}
import io.circe.Json
import org.http4s.circe._
import org.http4s.client.Client
import org.http4s.client.middleware.FollowRedirect
import org.http4s.ember.client.EmberClientBuilder
import org.http4s.{Header, Headers, Method, Request, Status, Uri}
import org.slf4j.LoggerFactory
import org.typelevel.ci.CIString

import scala.concurrent.duration._

trait HttpClient {

  /** `apiKey` is sent as `X-Plex-Token` to Plex hosts (`*.plex.tv`) and as `X-Api-Key` to every other (Sonarr/Radarr)
    * host, never both.
    */
  def httpRequest(
      method: Method,
      url: Uri,
      apiKey: Option[String] = None,
      payload: Option[Json] = None
  ): IO[Either[Throwable, Json]]
}

/** Non-2xx response. `uri` is already redacted; `body` is truncated and kept so callers can inspect *arr validation
  * errors (e.g. "This movie has already been added").
  */
final case class HttpError(status: Status, method: Method, uri: Uri, body: String)
    extends RuntimeException(s"$method $uri returned $status${if (body.isEmpty) "" else s": $body"}")

object HttpClient {

  private val ApiKeyHeader   = CIString("X-Api-Key")
  private val PlexTokenHeader = CIString("X-Plex-Token")

  /** One long-lived client (connection pool, SSLContext, selector) for the whole application lifetime. */
  def resource: Resource[IO, HttpClient] = rawResource.map(fromClient)

  /** The underlying http4s client, for callers that need raw responses (notifications, Jellyfin/Emby). */
  def rawResource: Resource[IO, Client[IO]] = EmberClientBuilder.default[IO].build

  /** Wraps an existing http4s client, e.g. `Client.fromHttpApp(...)` in tests. Redirects are followed, but the API key
    * and Plex token headers are dropped when a redirect leaves the original host.
    */
  def fromClient(client: Client[IO]): HttpClient =
    new Http4sHttpClient(
      FollowRedirect(
        5,
        h => Headers.SensitiveHeaders.contains(h) || h == ApiKeyHeader || h == PlexTokenHeader
      )(client)
    )

  def isPlexHost(uri: Uri): Boolean =
    uri.host.map(_.value.toLowerCase).exists(h => h == "plex.tv" || h.endsWith(".plex.tv"))

  /** Strips secrets from URIs so they can be logged/reported safely: the `X-Plex-Token` query parameter and the
    * private feed id of Plex RSS URLs (`https://rss.plex.tv/<secret>`).
    */
  def redact(uri: Uri): Uri = {
    val noToken = uri.removeQueryParam("X-Plex-Token")
    if (noToken.host.exists(_.value.equalsIgnoreCase("rss.plex.tv")) && noToken.path.nonEmpty)
      noToken.withPath(Uri.Path.unsafeFromString("/REDACTED"))
    else noToken
  }

  private[http] def authHeader(url: Uri, key: String): Header.Raw =
    Header.Raw(if (isPlexHost(url)) PlexTokenHeader else ApiKeyHeader, key)
}

private final class Http4sHttpClient(client: Client[IO]) extends HttpClient {

  private val logger = LoggerFactory.getLogger(getClass)

  private val MaxErrorBody = 2000

  // Short-lived, small cache that de-duplicates identical GETs issued by concurrent syncs. Only successful GETs are
  // cached, bounded by size and TTL.
  private val getCache: Cache[(Uri, Option[String]), Json] =
    Scaffeine().expireAfterWrite(5.seconds).maximumSize(32).build[(Uri, Option[String]), Json]()

  override def httpRequest(
      method: Method,
      url: Uri,
      apiKey: Option[String],
      payload: Option[Json]
  ): IO[Either[Throwable, Json]] =
    if (method == Method.GET && payload.isEmpty) {
      val key = (url, apiKey)
      IO(getCache.getIfPresent(key)).flatMap {
        case Some(json) => IO.pure(Right(json))
        case None =>
          send(method, url, apiKey, payload).flatTap {
            case Right(json) => IO(getCache.put(key, json))
            case Left(_)     => IO.unit
          }
      }
    } else send(method, url, apiKey, payload)

  private def send(
      method: Method,
      url: Uri,
      apiKey: Option[String],
      payload: Option[Json]
  ): IO[Either[Throwable, Json]] = {
    val headers = List(
      Header.Raw(CIString("Accept"), "application/json"),
      Header.Raw(CIString("Content-Type"), "application/json"),
      Header.Raw(CIString("User-Agent"), "watchlistarr/1.0")
    ) ++ apiKey.map(HttpClient.authHeader(url, _))

    val base    = Request[IO](method = method, uri = url).putHeaders(headers)
    val request = payload.fold(base)(base.withEntity(_))
    val safeUri = HttpClient.redact(url)

    IO(logger.debug(s"HTTP $method $safeUri")) >>
      client
        .run(request)
        .use { response =>
          if (response.status.isSuccess) response.as[Json]
          else
            response.bodyText.compile.string
              .handleError(_ => "")
              .flatMap(body => IO.raiseError(HttpError(response.status, method, safeUri, body.take(MaxErrorBody))))
        }
        .attempt
        .flatTap {
          case Left(err) => IO(logger.debug(s"HTTP $method $safeUri failed: $err"))
          case Right(_)  => IO(logger.debug(s"HTTP $method $safeUri succeeded"))
        }
  }
}
