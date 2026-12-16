import cats.effect.{IO, Resource}
import com.comcast.ip4s._
import org.http4s.{HttpRoutes, MediaType}
import org.http4s.circe._
import org.http4s.dsl.io._
import org.http4s.ember.server.EmberServerBuilder
import org.http4s.headers.`Content-Type`
import org.http4s.server.Server
import org.slf4j.LoggerFactory

object MetricsServer {

  def routes(
    metrics: Metrics,
    version: String,
    sonarrEnabled: => Boolean,
    radarrEnabled: => Boolean
  ): HttpRoutes[IO] = HttpRoutes.of[IO] {
    case GET -> Root / "metrics" =>
      metrics.renderPrometheus.flatMap { body =>
        Ok(body, `Content-Type`(MediaType.text.plain))
      }
    case GET -> Root / "healthz" =>
      metrics.healthJson(version, sonarrEnabled, radarrEnabled).flatMap {
        case (healthy, json) =>
          if (healthy) Ok(json)
          else ServiceUnavailable(json)
      }
  }

  def resource(
    port: Int,
    metrics: Metrics,
    version: String,
    sonarrEnabled: => Boolean,
    radarrEnabled: => Boolean
  ): Resource[IO, Server] = {
    val logger = LoggerFactory.getLogger(getClass)
    val bindPort = Port.fromInt(port).getOrElse(port"9090")
    EmberServerBuilder
      .default[IO]
      .withHost(ipv4"0.0.0.0")
      .withPort(bindPort)
      .withHttpApp(routes(metrics, version, sonarrEnabled, radarrEnabled).orNotFound)
      .build
      .evalTap(_ =>
        IO(logger.info(s"Metrics and health server listening on 0.0.0.0:${bindPort.value} (/metrics, /healthz)"))
      )
  }
}