package monitoring

import cats.effect.IO
import org.http4s.circe._
import org.http4s.dsl.io._
import org.http4s.headers.`Content-Type`
import cats.syntax.all._
import org.http4s.{HttpRoutes, MediaType}

import scala.concurrent.duration.FiniteDuration

/** Unauthenticated `/metrics` (Prometheus) and `/healthz` (Docker HEALTHCHECK) routes. */
object MetricsServer {

  def routes(
      metrics: Metrics,
      version: String,
      sonarrEnabled: => Boolean,
      radarrEnabled: => Boolean
  ): HttpRoutes[IO] = dynamicRoutes(metrics, version, IO((sonarrEnabled, radarrEnabled)))

  /** @param enabled
    *   whether Sonarr and Radarr are configured, read per request so hot-reloaded configuration is reflected
    */
  /** @param metricsEnabled
    *   `metrics.enabled`; `/metrics` answers 404 when false
    * @param staleAfter
    *   when sync cycles are expected, how old the last one may get before `/healthz` reports 503
    */
  def dynamicRoutes(
      metrics: Metrics,
      version: String,
      enabled: IO[(Boolean, Boolean)],
      metricsEnabled: IO[Boolean] = IO.pure(true),
      staleAfter: IO[Option[FiniteDuration]] = IO.pure(None)
  ): HttpRoutes[IO] =
    HttpRoutes.of[IO] {
      case GET -> Root / "metrics" =>
        metricsEnabled.ifM(
          metrics.renderPrometheus.flatMap(body => Ok(body, `Content-Type`(MediaType.text.plain))),
          NotFound()
        )
      case GET -> Root / "healthz" =>
        (enabled, staleAfter).flatMapN { case ((sonarr, radarr), stale) =>
          metrics.healthJson(version, sonarr, radarr, stale).flatMap { case (healthy, json) =>
            if (healthy) Ok(json) else ServiceUnavailable(json)
          }
        }
    }
}
