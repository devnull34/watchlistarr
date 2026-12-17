package monitoring

import cats.effect.IO
import org.http4s.circe._
import org.http4s.dsl.io._
import org.http4s.headers.`Content-Type`
import org.http4s.{HttpRoutes, MediaType}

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
  def dynamicRoutes(metrics: Metrics, version: String, enabled: IO[(Boolean, Boolean)]): HttpRoutes[IO] =
    HttpRoutes.of[IO] {
      case GET -> Root / "metrics" =>
        metrics.renderPrometheus.flatMap(body => Ok(body, `Content-Type`(MediaType.text.plain)))
      case GET -> Root / "healthz" =>
        enabled.flatMap { case (sonarr, radarr) =>
          metrics.healthJson(version, sonarr, radarr).flatMap { case (healthy, json) =>
            if (healthy) Ok(json) else ServiceUnavailable(json)
          }
        }
    }
}
