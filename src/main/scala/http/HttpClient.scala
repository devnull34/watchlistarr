package http

import cats.effect.{IO, Resource}
import org.http4s.circe._
import com.github.blemale.scaffeine.{Cache, Scaffeine}
import io.circe.Json
import org.http4s.client.Client
import org.http4s.client.middleware.FollowRedirect
import org.http4s.ember.client.EmberClientBuilder
import org.http4s.{Header, Headers, Method, Request, Response, Status, Uri}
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

  private val ApiKeyHeader    = CIString("X-Api-Key")
  private val PlexTokenHeader = CIString("X-Plex-Token")

  /** Dropped when a redirect leaves the original origin, in addition to `Authorization` / `Cookie` (which also carries
    * the Jellyfin/Emby `MediaBrowser Token`).
    */
  private[http] val RedirectSensitiveHeaders: Set[CIString] =
    Set(ApiKeyHeader, PlexTokenHeader, CIString("X-Emby-Token"), CIString("X-Gotify-Key"), CIString("Access-Token"))

  /** One long-lived client (connection pool, SSLContext, selector) for the whole application lifetime. */
  def resource: Resource[IO, HttpClient] = rawResource.map(fromClient)

  /** Whole-request timeout (connect + headers + body) and idle connection timeout of the shared Ember client. */
  val RequestTimeout: FiniteDuration = 60.seconds
  val IdleTimeout: FiniteDuration    = 30.seconds

  /** Largest JSON response read into memory (large Sonarr/Radarr libraries stay far below this). */
  val MaxResponseBytes: Int = 64 * 1024 * 1024

  /** The underlying http4s client, for callers that need raw responses (notifications, Jellyfin/Emby). A small pool:
    * every caller is sequential or bounded.
    */
  def rawResource: Resource[IO, Client[IO]] =
    EmberClientBuilder
      .default[IO]
      .withTimeout(RequestTimeout)
      .withIdleConnectionTime(IdleTimeout)
      .withMaxTotal(32)
      .withMaxPerKey(_ => 8)
      .withMaxResponseHeaderSize(64 * 1024)
      .build

  /** Sonarr/Radarr list endpoints whose (large) responses are parsed with [[ProjectingJsonParser]], keeping only the
    * fields used for matching, and never cached.
    */
  private[http] val LibraryProjections: Map[String, Set[String]] = {
    val fields = Set("title", "movieTitle", "imdbId", "tmdbId", "tvdbId", "year", "status")
    List("series", "movie", "importlistexclusion", "exclusions").map(_ -> fields).toMap
  }

  /** The projection for a Sonarr/Radarr library URL (`.../api/v3/<endpoint>` without a query), if any. */
  private[http] def libraryProjection(method: Method, uri: Uri): Option[Set[String]] =
    if (method != Method.GET || uri.query.nonEmpty) None
    else {
      val segments = uri.path.segments.map(_.decoded())
      segments.lastOption.flatMap(LibraryProjections.get).filter { _ =>
        segments.length >= 3 && segments(segments.length - 3) == "api" && segments(segments.length - 2) == "v3"
      }
    }

  /** Sonarr/Radarr API responses are never cached: they are either large (libraries) or must be fresh (probes). */
  private[http] def isCacheable(uri: Uri): Boolean = {
    val segments = uri.path.segments.map(_.decoded())
    !segments.containsSlice(List("api", "v3"))
  }

  /** Wraps an existing http4s client, e.g. `Client.fromHttpApp(...)` in tests. Redirects are followed, but credential
    * headers ([[RedirectSensitiveHeaders]]) are dropped when a redirect leaves the original origin.
    */
  def fromClient(client: Client[IO]): HttpClient =
    new Http4sHttpClient(
      FollowRedirect(5, h => Headers.SensitiveHeaders.contains(h) || RedirectSensitiveHeaders.contains(h))(client)
    )

  def isPlexHost(uri: Uri): Boolean =
    uri.host.map(_.value.toLowerCase).exists(h => h == "plex.tv" || h.endsWith(".plex.tv"))

  /** Strips secrets from URIs so they can be logged/reported safely: user info (`http://user:password@host`), the
    * `X-Plex-Token` query parameter and the private feed id of Plex RSS URLs (`https://rss.plex.tv/<secret>`).
    */
  def redact(uri: Uri): Uri = {
    val noToken = uri.removeQueryParam("X-Plex-Token").copy(authority = uri.authority.map(_.copy(userInfo = None)))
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

  // Short-lived, small cache that de-duplicates identical GETs (e.g. the same Plex RSS feed or metadata within one cycle).
  // Only successful, small GETs are cached, bounded by size and TTL; Sonarr/Radarr responses are excluded.
  private val getCache: Cache[(Uri, Option[String]), Json] =
    Scaffeine().expireAfterWrite(5.seconds).maximumSize(16).build[(Uri, Option[String]), Json]()

  override def httpRequest(
      method: Method,
      url: Uri,
      apiKey: Option[String],
      payload: Option[Json]
  ): IO[Either[Throwable, Json]] =
    if (method == Method.GET && payload.isEmpty && HttpClient.isCacheable(url)) {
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
          if (response.status.isSuccess) readJson(response, HttpClient.libraryProjection(method, url))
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

  /** Reads at most [[HttpClient.MaxResponseBytes]] and parses them, projected for library endpoints. An empty body is
    * an empty JSON object.
    */
  private def readJson(response: Response[IO], projection: Option[Set[String]]): IO[Json] =
    response.body.take(HttpClient.MaxResponseBytes.toLong + 1).compile.to(Array).flatMap { bytes =>
      if (bytes.length > HttpClient.MaxResponseBytes)
        IO.raiseError(new IllegalStateException(s"Response larger than ${HttpClient.MaxResponseBytes / (1024 * 1024)} MB"))
      else if (bytes.forall(b => Character.isWhitespace(b.toInt))) IO.pure(Json.obj())
      else
        IO.fromTry(projection.fold(ProjectingJsonParser.parseAll(bytes))(ProjectingJsonParser.parse(bytes, _)))
          .adaptError { case e => new IllegalStateException(s"Invalid JSON response: ${e.getMessage}", e) }
    }
}
