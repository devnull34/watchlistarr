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
import org.http4s.headers.`Cache-Control`
import org.http4s.CacheDirective.`no-cache`
import org.slf4j.LoggerFactory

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

  def routes: HttpRoutes[IO] = publicApi <+> protectedApi <+> staticRoutes

  private def sessionUser(req: Request[IO]): IO[Option[String]] =
    req.cookies.find(_.name == CookieName).flatTraverse(c => auth.verify(c.content))

  private def sessionCookie(req: Request[IO], token: String): ResponseCookie =
    ResponseCookie(
      CookieName,
      token,
      maxAge = Some(auth.sessionMaxAge.toSeconds),
      path = Some("/"),
      httpOnly = true,
      secure = req.isSecure.getOrElse(false),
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
      secure = req.isSecure.getOrElse(false),
      sameSite = Some(SameSite.Lax)
    )

  private def authError(err: AuthError): IO[Response[IO]] = err match {
    case AuthError.AlreadyInitialized => Conflict(error(err.message))
    case AuthError.InvalidCredentials => IO.pure(Response[IO](Status.Unauthorized).withEntity(error(err.message)))
    case AuthError.Invalid(msg)       => BadRequest(error(msg))
    case AuthError.Unavailable(msg)   => Conflict(error(msg))
  }

  private def withBody[A: Decoder](req: Request[IO])(f: A => IO[Response[IO]]): IO[Response[IO]] =
    req.attemptAs[Json].value.flatMap {
      case Left(_) => BadRequest(error("Request body must be JSON"))
      case Right(json) =>
        json.as[A] match {
          case Left(err) => BadRequest(error(s"Invalid request: ${err.getMessage}"))
          case Right(a)  => f(a)
        }
    }

  private val publicApi: HttpRoutes[IO] = HttpRoutes.of[IO] {
    case req @ GET -> Root / "api" / "auth" / "status" =>
      for {
        init <- auth.initialized
        user <- sessionUser(req)
        resp <- Ok(Json.obj("initialized" -> init.asJson, "authenticated" -> user.isDefined.asJson, "username" -> user.asJson))
      } yield resp

    case req @ POST -> Root / "api" / "auth" / "setup" =>
      withBody[Credentials](req) { c =>
        auth.setup(c.username, c.password).flatMap {
          case Left(err)    => authError(err)
          case Right(token) => Ok(Json.obj("username" -> c.username.trim.asJson)).map(_.addCookie(sessionCookie(req, token)))
        }
      }

    case req @ POST -> Root / "api" / "auth" / "login" =>
      withBody[Credentials](req) { c =>
        auth.login(c.username, c.password).flatMap {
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
      req.attemptAs[Json].value.flatMap { body =>
        val channel = body.toOption.flatMap(_.hcursor.get[Option[String]]("channel").toOption.flatten).map(_.trim).filter(_.nonEmpty)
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
    r.tlsKeystorePassword != next.tlsKeystorePassword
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

  private val Assets    = Set("app.js", "style.css", "logo.png", "icon.png")
  private val LogLevels = List("ALL", "DEBUG", "INFO", "WARN", "ERROR")

  final case class Credentials(username: String, password: String)
  final case class PasswordChange(currentPassword: String, newPassword: String)
  final case class RawConfig(yaml: String)

  implicit private val credentialsDecoder: Decoder[Credentials]  = deriveDecoder
  implicit private val passwordDecoder: Decoder[PasswordChange] = deriveDecoder
  implicit private val rawDecoder: Decoder[RawConfig]            = deriveDecoder

  private def error(message: String): Json = Json.obj("error" -> message.asJson)
}
