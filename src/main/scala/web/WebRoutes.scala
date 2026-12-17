package web

import cats.data.{Kleisli, OptionT}
import cats.effect.{IO, Ref}
import cats.syntax.all._
import configuration._
import io.circe.generic.semiauto.deriveDecoder
import io.circe.syntax._
import io.circe.{Decoder, Json}
import logging.InMemoryLogAppender
import monitoring.Metrics
import notifications.NotificationService
import org.http4s._
import org.http4s.circe._
import org.http4s.dsl.io._
import org.http4s.headers.{`Cache-Control`, `Content-Type`, `Retry-After`}
import org.http4s.CacheDirective.`no-cache`
import org.slf4j.LoggerFactory
import org.typelevel.ci._

/** State of the periodic full sync, shown on the Web UI status page.
  *
  * @param lastSyncAt
  *   epoch millis when the last full sync finished
  * @param configError
  *   why the last configuration (re)load failed, cleared once a configuration is applied
  */
final case class SyncStatus(
    lastSyncAt: Option[Long] = None,
    lastSyncOutcome: Option[String] = None,
    lastError: Option[String] = None,
    running: Boolean = false,
    configError: Option[String] = None
)

/** Web UI static files and JSON API.
  *
  * `/api/auth/{status,setup,login,logout}` are public; every other `/api` route answers `401` without a valid session.
  *
  * CSRF: every state-changing `/api` request must carry `X-Requested-With: XMLHttpRequest` (which a cross-site form or
  * simple request can't set), send JSON bodies as `application/json`, and, when the browser sends `Origin`, come from
  * the same host the request was addressed to.
  *
  * @param syncTrigger
  *   requests an immediate full sync without waiting for it
  * @param runningWebUi
  *   listener settings the server was started with, to tell the user when a restart is needed
  * @param fallback
  *   values not in `config.yaml` (system properties set from environment variables)
  */
final class WebRoutes(
    auth: AuthService,
    reloader: ConfigReloader,
    syncTrigger: IO[Unit],
    syncStatus: Ref[IO, SyncStatus],
    metrics: Metrics,
    notifier: NotificationConfiguration => NotificationService,
    version: String,
    runningWebUi: WebUiConfiguration,
    fallback: String => Option[String] = SystemPropertyReader.getConfigOption
) {

  import WebRoutes._

  private val logger = LoggerFactory.getLogger(getClass)

  private def configRef = reloader.configRef

  def routes: HttpRoutes[IO] = csrfGuard(publicApi <+> protectedApi) <+> staticRoutes

  /** Rejects state-changing `/api` requests that a browser could have sent cross-site (see the class comment). */
  private def csrfGuard(routes: HttpRoutes[IO]): HttpRoutes[IO] = Kleisli { (req: Request[IO]) =>
    val isApi = req.pathInfo.segments.headOption.exists(_.encoded == "api")
    if (!isApi || SafeMethods.contains(req.method)) routes(req)
    else
      csrfViolation(req) match {
        case Some(reason) =>
          OptionT.liftF(
            IO(logger.warn(s"Rejected ${req.method} ${req.pathInfo.renderString}: $reason")) >>
              IO.pure(Response[IO](Status.Forbidden).withEntity(error(s"Request rejected: $reason")))
          )
        case None => routes(req)
      }
  }

  private def sessionCookieSecure(req: Request[IO]): Boolean = WebRoutes.isHttps(req)

  private def sessionUser(req: Request[IO]): IO[Option[String]] =
    req.cookies.find(_.name == CookieName).flatTraverse(c => auth.verify(c.content))

  private def sessionCookie(req: Request[IO], token: String): ResponseCookie =
    ResponseCookie(
      CookieName,
      token,
      maxAge = Some(auth.sessionMaxAge.toSeconds),
      path = Some("/"),
      httpOnly = true,
      secure = sessionCookieSecure(req),
      sameSite = Some(SameSite.Lax)
    )

  private def expiredCookie(req: Request[IO]): ResponseCookie =
    ResponseCookie(
      CookieName,
      "",
      expires = Some(HttpDate.Epoch),
      maxAge = Some(0L),
      path = Some("/"),
      httpOnly = true,
      secure = sessionCookieSecure(req),
      sameSite = Some(SameSite.Lax)
    )

  private def authError(err: AuthError): IO[Response[IO]] = err match {
    case AuthError.AlreadyInitialized => Conflict(error(err.message))
    case AuthError.InvalidCredentials => IO.pure(Response[IO](Status.Unauthorized).withEntity(error(err.message)))
    case AuthError.Invalid(msg)       => BadRequest(error(msg))
    case AuthError.Unavailable(msg)   => Conflict(error(msg))
    case AuthError.InvalidSetupToken  => Forbidden(error(err.message))
    case e: AuthError.TooManyAttempts =>
      IO.pure(
        Response[IO](Status.TooManyRequests)
          .withEntity(error(e.message))
          .putHeaders(`Retry-After`.unsafeFromLong(e.retryAfterSeconds))
      )
  }

  /** Decodes a JSON body, which must be sent as `application/json` (not a CORS-safelisted `text/plain`). */
  private def withBody[A: Decoder](req: Request[IO])(f: A => IO[Response[IO]]): IO[Response[IO]] =
    if (!isJson(req)) UnsupportedMediaType(error("Content-Type must be application/json"))
    else
      req.attemptAs[Json].value.flatMap {
        case Left(_) => BadRequest(error("Request body must be JSON"))
        case Right(json) =>
          json.as[A] match {
            case Left(err) => BadRequest(error(s"Invalid request: ${err.getMessage}"))
            case Right(a)  => f(a)
          }
      }

  /** Address used for the login backoff: the TCP peer (forwarded headers are spoofable and not trusted). */
  private def clientAddress(req: Request[IO]): String = req.remoteAddr.fold("unknown")(_.toUriString)

  private val publicApi: HttpRoutes[IO] = HttpRoutes.of[IO] {
    case req @ GET -> Root / "api" / "auth" / "status" =>
      for {
        init <- auth.initialized
        user <- sessionUser(req)
        resp <- Ok(
          Json.obj(
            "initialized"        -> init.asJson,
            "authenticated"      -> user.isDefined.asJson,
            "username"           -> user.asJson,
            "setupTokenRequired" -> (!init).asJson
          )
        )
      } yield resp

    case req @ POST -> Root / "api" / "auth" / "setup" =>
      withBody[SetupRequest](req) { c =>
        auth.setup(c.username, c.password, c.setupToken.getOrElse("")).flatMap {
          case Left(err)    => authError(err)
          case Right(token) => Ok(Json.obj("username" -> c.username.trim.asJson)).map(_.addCookie(sessionCookie(req, token)))
        }
      }

    case req @ POST -> Root / "api" / "auth" / "login" =>
      withBody[Credentials](req) { c =>
        auth.login(c.username, c.password, clientAddress(req)).flatMap {
          case Left(err)    => authError(err)
          case Right(token) => Ok(Json.obj("username" -> c.username.trim.asJson)).map(_.addCookie(sessionCookie(req, token)))
        }
      }

    case req @ POST -> Root / "api" / "auth" / "logout" =>
      Ok(Json.obj("ok" -> true.asJson)).map(_.addCookie(expiredCookie(req)))
  }

  /** Answers every remaining `/api` request: 401 without a session, 404 for unknown routes. */
  private val protectedApi: HttpRoutes[IO] = Kleisli { (req: Request[IO]) =>
    if (!req.pathInfo.segments.headOption.exists(_.encoded == "api")) OptionT.none[IO, Response[IO]]
    else
      OptionT.liftF(sessionUser(req).flatMap {
        case None       => IO.pure(Response[IO](Status.Unauthorized).withEntity(error("Authentication required")))
        case Some(user) => authenticated(user).run(req).getOrElseF(NotFound(error("Not found")))
      })
  }

  private def authenticated(user: String): HttpRoutes[IO] = HttpRoutes.of[IO] {
    case GET -> Root / "api" / "status" => status(user).flatMap(Ok(_))

    case POST -> Root / "api" / "sync" / "trigger" =>
      for {
        config <- configRef.get
        _      <- syncTrigger
        _      <- IO(logger.info(s"Full sync requested from the Web UI by $user"))
        resp <- Accepted(
          Json.obj(
            "triggered" -> true.asJson,
            "syncReady" -> config.syncReady.asJson,
            "message" -> (if (config.syncReady) "Full sync started"
                          else "Sync is paused until a Sonarr or Radarr instance is configured").asJson
          )
        )
      } yield resp

    case req @ GET -> Root / "api" / "logs" =>
      val sinceId = req.params.get("sinceId").map(_.toLongOption)
      val level   = req.params.get("level").map(_.trim.toUpperCase).filter(_.nonEmpty).getOrElse("ALL")
      if (sinceId.exists(_.isEmpty)) BadRequest(error("sinceId must be a number"))
      else if (!LogLevels.contains(level)) BadRequest(error(s"level must be one of ${LogLevels.mkString(", ")}"))
      else {
        val entries = InMemoryLogAppender.recent(sinceId.flatten, Some(level).filter(_ != "ALL"))
        Ok(
          Json.obj(
            "entries" -> Json.fromValues(entries.map { e =>
              Json.obj(
                "id"        -> e.id.asJson,
                "timestamp" -> e.timestamp.asJson,
                "level"     -> e.level.asJson,
                "logger"    -> e.logger.asJson,
                "message"   -> e.message.asJson
              )
            }),
            "lastId" -> entries.lastOption.map(_.id).orElse(sinceId.flatten).getOrElse(0L).asJson
          )
        )
      }

    case GET -> Root / "api" / "config" / "raw" =>
      FileAndSystemPropertyReader.readRawConfigFile(reloader.configFile).flatMap { raw =>
        if (raw.trim.nonEmpty) Ok(Json.obj("yaml" -> raw.asJson, "exists" -> true.asJson, "path" -> path.asJson))
        else
          ConfigDocument.toYaml(ConfigDocument.fromFlat(Map.empty, fallback)) match {
            case Right(generated) =>
              Ok(Json.obj("yaml" -> generated.asJson, "exists" -> reloader.configFile.exists().asJson, "path" -> path.asJson))
            case Left(err) => InternalServerError(error(err))
          }
      }

    case req @ PUT -> Root / "api" / "config" / "raw" =>
      withBody[RawConfig](req)(body => applied(user, reloader.saveRaw(body.yaml)))

    case GET -> Root / "api" / "config" / "structured" =>
      FileAndSystemPropertyReader.readRawConfigFile(reloader.configFile).flatMap { raw =>
        ConfigDocument.fromYaml(raw, fallback) match {
          case Right(doc) => Ok(doc.asJson)
          case Left(err)  => Conflict(error(s"config.yaml is invalid, fix it in the Config File tab first: $err"))
        }
      }

    case req @ PUT -> Root / "api" / "config" / "structured" =>
      withBody[ConfigDocument](req)(doc => applied(user, reloader.saveDocument(doc)))

    case req @ POST -> Root / "api" / "notifications" / "test" =>
      withBody[TestRequest](req) { body =>
        val channel = body.channel.map(_.trim).filter(_.nonEmpty)
        for {
          config  <- configRef.get
          service  = notifier(config.notifications)
          results <- service.sendTest(channel)
          resp <- Ok(
            Json.obj(
              "configured" -> service.channels.asJson,
              "results" -> Json.fromValues(results.map { case (name, result) =>
                Json.obj("channel" -> name.asJson, "ok" -> result.isRight.asJson, "error" -> result.left.toOption.asJson)
              })
            )
          )
        } yield resp
      }

    case req @ POST -> Root / "api" / "auth" / "change-password" =>
      withBody[PasswordChange](req) { c =>
        auth.changePassword(c.currentPassword, c.newPassword).flatMap {
          case Left(AuthError.InvalidCredentials) => BadRequest(error("Current password is incorrect"))
          case Left(err)                          => authError(err)
          case Right(token)                       => Ok(Json.obj("ok" -> true.asJson)).map(_.addCookie(sessionCookie(req, token)))
        }
      }

    case req @ POST -> Root / "api" / "auth" / "revoke-all" =>
      auth.revokeAll().flatMap {
        case Left(err) => authError(err)
        case Right(token) =>
          IO(logger.info(s"All Web UI sessions revoked by $user")) >>
            Ok(Json.obj("ok" -> true.asJson)).map(_.addCookie(sessionCookie(req, token)))
      }
  }

  private def path: String = reloader.configFile.getPath

  private def applied(user: String, save: IO[Either[ConfigError, Configuration]]): IO[Response[IO]] =
    IO(logger.info(s"Configuration change submitted from the Web UI by $user")) >> save.flatMap {
      case Right(config) =>
        Ok(
          Json.obj(
            "ok"              -> true.asJson,
            "applied"         -> true.asJson,
            "syncReady"       -> config.syncReady.asJson,
            "restartRequired" -> restartRequired(config.webui).asJson,
            "message" -> (if (config.syncReady) "Saved and applied"
                          else "Saved and applied. Sync stays paused until a Sonarr or Radarr instance is configured").asJson
          )
        )
      case Left(err) =>
        BadRequest(Json.obj("ok" -> false.asJson, "saved" -> err.saved.asJson, "error" -> err.message.asJson))
    }

  private def restartRequired(next: WebUiConfiguration): Boolean = {
    val r = runningWebUi
    r.enabled != next.enabled || r.httpEnabled != next.httpEnabled || r.httpPort != next.httpPort ||
    r.httpsEnabled != next.httpsEnabled || r.httpsPort != next.httpsPort || r.tlsKeystorePath != next.tlsKeystorePath ||
    r.tlsKeystorePassword != next.tlsKeystorePassword || r.tlsHostnames != next.tlsHostnames
  }

  private def status(user: String): IO[Json] =
    for {
      config <- configRef.get
      snap   <- metrics.snapshot
      sync   <- syncStatus.get
      now    <- IO.realTime
    } yield Json.obj(
      "version"         -> version.asJson,
      "username"        -> user.asJson,
      "uptimeSeconds"   -> ((now.toMillis - snap.startTimeMillis) / 1000L).asJson,
      "plexTokenValid"  -> snap.plexTokenValid.asJson,
      "plexTokenCount"  -> config.plexConfiguration.plexTokens.size.asJson,
      "rssFeedCount"    -> config.plexConfiguration.plexWatchlistUrls.size.asJson,
      "syncReady"       -> config.syncReady.asJson,
      "syncRunning"     -> sync.running.asJson,
      "lastSyncAt"      -> sync.lastSyncAt.asJson,
      "lastSyncOutcome" -> sync.lastSyncOutcome.asJson,
      "lastError"       -> sync.lastError.asJson,
      "configError"     -> sync.configError.asJson,
      "refreshIntervalSeconds" -> config.refreshInterval.toSeconds.asJson,
      "fullSyncIntervalMinutes" -> config.fullSyncInterval.toMinutes.asJson,
      "counts" -> Json.obj(
        "radarrCount"          -> config.radarrInstances.size.asJson,
        "sonarrCount"          -> config.sonarrInstances.size.asJson,
        "jellyfinCount"        -> config.mediaServers.count(_.serverType == "jellyfin").asJson,
        "embyCount"            -> config.mediaServers.count(_.serverType == "emby").asJson,
        "notificationsEnabled" -> config.notifications.enabled.asJson
      ),
      "itemsSynced"  -> snap.itemsSynced.asJson,
      "arrApiErrors" -> snap.arrApiErrors.asJson
    )

  private val staticRoutes: HttpRoutes[IO] = HttpRoutes.of[IO] {
    case req @ GET -> Root                         => static("index.html", req)
    case req @ GET -> Root / "index.html"          => static("index.html", req)
    case req @ GET -> Root / "favicon.ico"         => static("icon.png", req)
    case req @ GET -> Root / file if Assets(file) => static(file, req)
  }

  private def static(file: String, req: Request[IO]): IO[Response[IO]] =
    StaticFile
      .fromResource[IO](s"webui/$file", Some(req))
      .map(_.putHeaders(`Cache-Control`(`no-cache`())))
      .getOrElseF(NotFound())
}

object WebRoutes {

  val CookieName = "watchlistarr_session"

  /** Header every state-changing `/api` request must carry (sent by `app.js`). */
  val CsrfHeader      = ci"X-Requested-With"
  val CsrfHeaderValue = "XMLHttpRequest"

  private val Assets      = Set("app.js", "style.css", "logo.png", "icon.png")
  private val LogLevels   = List("ALL", "DEBUG", "INFO", "WARN", "ERROR")
  private val SafeMethods = Set(Method.GET, Method.HEAD, Method.OPTIONS)

  final case class Credentials(username: String, password: String)
  final case class SetupRequest(username: String, password: String, setupToken: Option[String])
  final case class PasswordChange(currentPassword: String, newPassword: String)
  final case class RawConfig(yaml: String)
  final case class TestRequest(channel: Option[String])

  implicit private val credentialsDecoder: Decoder[Credentials]  = deriveDecoder
  implicit private val setupDecoder: Decoder[SetupRequest]       = deriveDecoder
  implicit private val passwordDecoder: Decoder[PasswordChange] = deriveDecoder
  implicit private val rawDecoder: Decoder[RawConfig]            = deriveDecoder
  implicit private val testDecoder: Decoder[TestRequest]         = deriveDecoder

  /** HTTPS directly, or behind a TLS-terminating reverse proxy that sets `X-Forwarded-Proto: https`. */
  def isHttps(req: Request[IO]): Boolean =
    req.isSecure.getOrElse(false) ||
      req.headers.get(ci"X-Forwarded-Proto").exists(_.head.value.split(',').headOption.exists(_.trim.equalsIgnoreCase("https")))

  private def isJson(req: Request[IO]): Boolean =
    req.headers.get[`Content-Type`].exists(_.mediaType == MediaType.application.json)

  /** Why a state-changing request looks cross-site, if it does. */
  private[web] def csrfViolation(req: Request[IO]): Option[String] = {
    val header = req.headers.get(CsrfHeader).map(_.head.value)
    if (!header.exists(_.equalsIgnoreCase(CsrfHeaderValue))) Some(s"missing $CsrfHeader header")
    else if (req.contentLength.exists(_ > 0) && !isJson(req)) Some("Content-Type must be application/json")
    else
      req.headers.get(ci"Origin").map(_.head.value.trim) match {
        case None => None
        case Some(origin) =>
          val originHost = Option(origin).filter(_ != "null").flatMap(o => Uri.fromString(o).toOption).flatMap(_.authority).map(hostPort)
          val requestHosts = (req.headers.get(ci"X-Forwarded-Host").toList.flatMap(_.head.value.split(',').map(_.trim)) ++
            req.headers.get(ci"Host").map(_.head.value.trim).toList).map(_.toLowerCase).map(stripDefaultPort)
          originHost match {
            case Some(h) if requestHosts.contains(stripDefaultPort(h)) => None
            case _                                                    => Some(s"Origin $origin does not match the request host")
          }
      }
  }

  private def hostPort(a: Uri.Authority): String =
    (a.host.renderString + a.port.fold("")(p => s":$p")).toLowerCase

  /** `host:80` / `host:443` compare equal to `host` (browsers omit default ports in `Origin`). */
  private def stripDefaultPort(hostPort: String): String = hostPort.stripSuffix(":80").stripSuffix(":443")

  private def error(message: String): Json = Json.obj("error" -> message.asJson)
}
