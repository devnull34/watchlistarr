package http

import cats.effect.{IO, Resource}
import com.github.blemale.scaffeine.{Cache, Scaffeine}
import io.circe.Json
import org.http4s.circe._
import org.http4s.client.middleware.FollowRedirect
import org.http4s.client.{Client, UnexpectedStatus}
import org.http4s.ember.client.EmberClientBuilder
import org.http4s.{Header, Method, Request, Uri}
import org.slf4j.LoggerFactory
import org.typelevel.ci.CIString

import scala.concurrent.duration._

trait HttpClient {
  def httpRequest(
      method: Method,
      url: Uri,
      apiKey: Option[String] = None,
      payload: Option[Json] = None
  ): IO[Either[Throwable, Json]]
}

object HttpClient {

  /** One long-lived client (connection pool, SSLContext, selector) for the whole application lifetime.
    *
    * Memory-leak fix: previously every request ran `EmberClientBuilder...build.use(...)`, allocating and tearing down a
    * full Ember client per call, which caused heavy allocation churn and steady heap growth.
    */
  def resource: Resource[IO, HttpClient] =
    EmberClientBuilder.default[IO].build.map(c => fromClient(FollowRedirect(5)(c)))

  /** Wraps an existing http4s client, e.g. `Client.fromHttpApp(...)` in tests. */
  def fromClient(client: Client[IO]): HttpClient = new Http4sHttpClient(client)

  /** Strips the Plex token from URIs so they can be logged/reported safely. */
  def redact(uri: Uri): Uri = uri.removeQueryParam("X-Plex-Token")
}

private final class Http4sHttpClient(client: Client[IO]) extends HttpClient {

  private val logger = LoggerFactory.getLogger(getClass)

  // Short-lived, small cache that de-duplicates identical GETs issued by concurrent syncs.
  // Memory-leak fix: the old cache also stored POST/DELETE payloads + responses (up to 1000 entries) and drove IO via
  // the global runtime + unsafeToFuture. Only successful GET responses are cached now, bounded by size and TTL.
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
    ) ++ apiKey.toList.flatMap(key => List(Header.Raw(CIString("X-Api-Key"), key), Header.Raw(CIString("X-Plex-Token"), key)))

    val base    = Request[IO](method = method, uri = url).putHeaders(headers)
    val request = payload.fold(base)(base.withEntity(_))
    val safeUri = HttpClient.redact(url)

    IO(logger.debug(s"HTTP $method $safeUri")) >>
      client
        .expect[Json](request)
        .attempt
        .map(_.left.map {
          // Never surface tokens in error messages that end up in logs
          case UnexpectedStatus(status, m, _) => UnexpectedStatus(status, m, safeUri)
          case other                          => other
        })
        .flatTap {
          case Left(err) => IO(logger.debug(s"HTTP $method $safeUri failed: $err"))
          case Right(_)  => IO(logger.debug(s"HTTP $method $safeUri succeeded"))
        }
  }
}
