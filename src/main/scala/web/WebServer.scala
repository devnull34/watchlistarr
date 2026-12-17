package web

import cats.data.Kleisli
import cats.effect.{IO, Resource}
import cats.syntax.all._
import com.comcast.ip4s._
import configuration.WebUiConfiguration
import org.http4s.ember.server.EmberServerBuilder
import org.http4s.server.Server
import org.http4s.{Header, HttpApp, HttpRoutes}
import org.slf4j.LoggerFactory
import org.typelevel.ci.CIString

import java.io.File
import scala.concurrent.duration._

/** Binds the HTTP and/or HTTPS listeners. `/metrics` and `/healthz` are always served; the Web UI only when given. */
object WebServer {

  private val logger = LoggerFactory.getLogger(getClass)

  private val SecurityHeaders = List(
    "X-Content-Type-Options"  -> "nosniff",
    "X-Frame-Options"         -> "DENY",
    "Referrer-Policy"         -> "no-referrer",
    "Content-Security-Policy" -> "default-src 'self'; img-src 'self' data:; style-src 'self'; script-src 'self'; frame-ancestors 'none'"
  ).map { case (k, v) => Header.Raw(CIString(k), v) }

  def app(monitoringRoutes: HttpRoutes[IO], webRoutes: Option[HttpRoutes[IO]]): HttpApp[IO] = {
    val inner = (monitoringRoutes <+> webRoutes.getOrElse(HttpRoutes.empty[IO])).orNotFound
    Kleisli(req => inner.run(req).map(_.putHeaders(SecurityHeaders.map(h => h: Header.ToRaw): _*)))
  }

  /** Starts every enabled listener concurrently. An HTTPS setup failure (e.g. `keytool` missing) is logged and HTTPS is
    * skipped rather than stopping the application.
    */
  def resource(webui: WebUiConfiguration, configDir: File, httpApp: HttpApp[IO]): Resource[IO, List[Server]] = {
    val what = if (webui.enabled) "Web UI, /metrics, /healthz" else "/metrics, /healthz"

    val http: Option[Resource[IO, Option[Server]]] =
      Option.when(webui.httpEnabled)(
        builder(webui.httpPort, httpApp).build
          .evalTap(_ => IO(logger.info(s"HTTP server listening on 0.0.0.0:${webui.httpPort} ($what)")))
          .map(Option(_))
      )

    val https: Option[Resource[IO, Option[Server]]] =
      Option.when(webui.httpsEnabled)(
        Resource.eval(TlsKeystore.context(webui, configDir).attempt).flatMap {
          case Right(tls) =>
            builder(webui.httpsPort, httpApp).withTLS(tls).build
              .evalTap(_ => IO(logger.info(s"HTTPS server listening on 0.0.0.0:${webui.httpsPort} ($what)")))
              .map(Option(_))
          case Left(err) =>
            Resource.eval(IO(logger.error(s"HTTPS disabled, unable to set up the TLS keystore: ${err.getMessage}")).as(None))
        }
      )

    val listeners = http.toList ++ https.toList
    if (listeners.isEmpty)
      Resource.eval(IO(logger.warn("Both HTTP and HTTPS are disabled: /metrics, /healthz and the Web UI are unreachable")).as(Nil))
    else listeners.parSequence.map(_.flatten)
  }

  private def builder(port: Int, httpApp: HttpApp[IO]) =
    EmberServerBuilder
      .default[IO]
      .withHost(ipv4"0.0.0.0")
      .withPort(Port.fromInt(port).getOrElse(port"9090"))
      .withHttpApp(httpApp)
      // Don't hold shutdown for 30 s on idle keep-alive connections (browsers polling the logs)
      .withShutdownTimeout(5.seconds)
}
