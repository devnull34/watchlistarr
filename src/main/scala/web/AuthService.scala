package web

import cats.effect.std.Semaphore
import cats.effect.{IO, Ref}
import io.circe.generic.extras.semiauto.deriveConfiguredCodec
import io.circe.generic.extras.{Configuration => CirceConfiguration}
import io.circe.parser.decode
import io.circe.syntax._
import io.circe.Codec
import org.slf4j.LoggerFactory

import java.nio.charset.StandardCharsets
import java.nio.file.attribute.PosixFilePermissions
import java.nio.file.{AtomicMoveNotSupportedException, Files, Path, StandardCopyOption}
import java.security.{MessageDigest, SecureRandom}
import java.util.Base64
import javax.crypto.spec.{PBEKeySpec, SecretKeySpec}
import javax.crypto.{Mac, SecretKeyFactory}
import scala.concurrent.duration._
import scala.util.Try

/** Persisted account: PBKDF2 password hash and the HMAC secret that signs session cookies. Lives in `config/auth.json`,
  * never in `config.yaml` or the logs.
  *
  * @param sessionEpoch
  *   embedded in every session token; bumping it ("sign out everywhere") invalidates all issued sessions
  */
final case class AuthRecord(username: String, salt: String, hash: String, iterations: Int, secret: String, sessionEpoch: Long = 0L)

object AuthRecord {
  implicit private val circeConfig: CirceConfiguration = CirceConfiguration.default.withDefaults
  implicit val codec: Codec[AuthRecord]                 = deriveConfiguredCodec
}

sealed trait AuthError { def message: String }

object AuthError {
  case object AlreadyInitialized               extends AuthError { val message = "An account already exists" }
  case object InvalidCredentials               extends AuthError { val message = "Invalid username or password" }
  final case class Invalid(message: String)    extends AuthError
  final case class Unavailable(message: String) extends AuthError
  case object InvalidSetupToken                extends AuthError {
    val message = "Invalid setup token. It is printed in the watchlistarr logs (or set with WEBUI_SETUP_TOKEN)"
  }
  final case class TooManyAttempts(retryAfterSeconds: Long) extends AuthError {
    def message = s"Too many failed login attempts, try again in $retryAfterSeconds s"
  }
}

/** Single-account authentication for the Web UI.
  *
  * Sessions are stateless: the cookie holds `base64url(username \n expiresAtMillis \n sessionEpoch)` and an HMAC-SHA256
  * signature over it. Changing the password rotates the secret, and "sign out everywhere" bumps the epoch; both
  * invalidate every issued session.
  *
  * The first account can only be created with the one-time setup token printed to the logs at startup, so whoever
  * reaches the port first can't take over a fresh install. Password hashing is limited to [[MaxConcurrentHashes]] at a
  * time, and failed logins back off exponentially per client address.
  */
final class AuthService private (
    file: Path,
    state: Ref[IO, AuthService.State],
    lock: Semaphore[IO],
    hashing: Semaphore[IO],
    failures: Ref[IO, Map[String, AuthService.Failures]],
    sessionTtl: FiniteDuration,
    setupTokenValue: Option[String]
) {

  import AuthService._

  private val logger = LoggerFactory.getLogger(getClass)

  /** Whether an account exists (a corrupt `auth.json` also counts, so it can't be overwritten through setup). */
  def initialized: IO[Boolean] = state.get.map {
    case State.Uninitialized => false
    case _                   => true
  }

  /** The one-time token required by [[setup]], while no account exists. */
  private[web] def setupToken: IO[Option[String]] = initialized.map(init => if (init) None else setupTokenValue)

  /** Creates the one account, only while none exists and only with the setup token. Returns a session token. */
  def setup(username: String, password: String, setupToken: String): IO[Either[AuthError, String]] =
    lock.permit.surround {
      state.get.flatMap {
        case State.Uninitialized if !setupTokenValue.exists(t => MessageDigest.isEqual(utf8(t), utf8(setupToken.trim))) =>
          IO(logger.warn("Web UI setup attempted with an invalid setup token")) >>
            IO.sleep(FailedLoginDelay).as(Left(AuthError.InvalidSetupToken))
        case State.Uninitialized =>
          validate(username.trim, password) match {
            case Some(err) => IO.pure(Left(err))
            case None =>
              for {
                record <- hashing.permit.surround(IO.blocking(newRecord(username.trim, password)))
                _      <- persist(record)
                _      <- state.set(State.Ready(record))
                _      <- IO(logger.info(s"Web UI account '${record.username}' created"))
              } yield Right(issue(record))
          }
        case _ => IO.pure(Left(AuthError.AlreadyInitialized))
      }
    }

  /** Verifies the credentials and returns a session token. Failures are slowed down and, per `client` address, back
    * off exponentially after [[FreeAttempts]] failures; at most [[MaxConcurrentHashes]] passwords are hashed at once.
    */
  def login(username: String, password: String, client: String = "unknown"): IO[Either[AuthError, String]] =
    state.get.flatMap {
      case State.Uninitialized => IO.pure(Left(AuthError.Unavailable("No account has been created yet")))
      case State.Broken(msg)   => IO.pure(Left(AuthError.Unavailable(msg)))
      case State.Ready(record) =>
        IO.realTime.map(_.toMillis).flatMap { now =>
          failures.get.map(_.get(client).filter(_.lockedUntil > now)).flatMap {
            case Some(f) =>
              IO.pure(Left(AuthError.TooManyAttempts(math.max(1L, (f.lockedUntil - now + 999) / 1000))))
            case None =>
              hashing.permit.surround(IO.blocking(checkPassword(record, password))).flatMap { passwordOk =>
                val nameOk = MessageDigest.isEqual(utf8(record.username.toLowerCase), utf8(username.trim.toLowerCase))
                if (passwordOk && nameOk) failures.update(_ - client).as(Right(issue(record)))
                else
                  recordFailure(client, now).flatMap { count =>
                    IO(logger.warn(s"Failed Web UI login attempt from $client ($count consecutive)"))
                  } >> IO.sleep(FailedLoginDelay).as(Left(AuthError.InvalidCredentials))
              }
          }
        }
    }

  /** Counts a failed login and locks the client out for `2^(n - FreeAttempts)` seconds (capped) once past the free
    * attempts. Returns the consecutive failure count. Old entries are pruned so the map stays small.
    */
  private def recordFailure(client: String, now: Long): IO[Int] =
    failures.modify { all =>
      val pruned = if (all.size > MaxTrackedClients) all.filter(_._2.lastFailure > now - FailureMemory.toMillis) else all
      val count  = pruned.get(client).filter(_.lastFailure > now - FailureMemory.toMillis).fold(0)(_.count) + 1
      val lock   = if (count <= FreeAttempts) 0L else math.min(MaxBackoff.toMillis, 1000L << math.min(count - FreeAttempts - 1, 20))
      (pruned.updated(client, Failures(count, now, now + lock)), count)
    }

  /** Invalidates every issued session ("sign out everywhere") and returns a fresh token for the caller. */
  def revokeAll(): IO[Either[AuthError, String]] =
    lock.permit.surround {
      state.get.flatMap {
        case State.Ready(record) =>
          val next = record.copy(sessionEpoch = record.sessionEpoch + 1)
          for {
            _ <- persist(next)
            _ <- state.set(State.Ready(next))
            _ <- IO(logger.info("All Web UI sessions revoked"))
          } yield Right(issue(next))
        case _ => IO.pure(Left(AuthError.Unavailable("No account has been created yet")))
      }
    }

  /** The username of a valid, unexpired session token. */
  def verify(token: String): IO[Option[String]] =
    state.get.map {
      case State.Ready(record) => verifyToken(record, token, System.currentTimeMillis())
      case _                   => None
    }

  /** Replaces the password after checking the current one, rotating the signing secret. Returns a fresh session token. */
  def changePassword(currentPassword: String, newPassword: String): IO[Either[AuthError, String]] =
    lock.permit.surround {
      state.get.flatMap {
        case State.Ready(record) =>
          hashing.permit.surround(IO.blocking(checkPassword(record, currentPassword))).flatMap {
            case false => IO.sleep(FailedLoginDelay).as(Left(AuthError.Invalid("Current password is incorrect")))
            case true =>
              validate(record.username, newPassword) match {
                case Some(err) => IO.pure(Left(err))
                case None =>
                  for {
                    next <- hashing.permit.surround(IO.blocking(newRecord(record.username, newPassword)))
                      .map(_.copy(sessionEpoch = record.sessionEpoch + 1))
                    _    <- persist(next)
                    _    <- state.set(State.Ready(next))
                    _    <- IO(logger.info("Web UI password changed"))
                  } yield Right(issue(next))
              }
          }
        case _ => IO.pure(Left(AuthError.Unavailable("No account has been created yet")))
      }
    }

  def sessionMaxAge: FiniteDuration = sessionTtl

  private def issue(record: AuthRecord): String = {
    val payload = b64(utf8(s"${record.username}\n${System.currentTimeMillis() + sessionTtl.toMillis}\n${record.sessionEpoch}"))
    s"$payload.${b64(sign(record, payload))}"
  }

  private def persist(record: AuthRecord): IO[Unit] =
    IO.blocking {
      val target = file.toAbsolutePath
      Option(target.getParent).foreach(Files.createDirectories(_))
      val temp = Files.createTempFile(target.getParent, ".auth-", ".json.tmp")
      try {
        Try(Files.setPosixFilePermissions(temp, PosixFilePermissions.fromString("rw-------")))
        Files.write(temp, utf8(record.asJson.spaces2))
        try Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        catch { case _: AtomicMoveNotSupportedException => Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING) }
        ()
      } finally {
        Files.deleteIfExists(temp)
        ()
      }
    }
}

object AuthService {

  val Iterations                       = 100000
  val MinPasswordLength                = 6
  val MaxUsernameLength                = 64
  val DefaultSessionTtl: FiniteDuration = 30.days
  val MaxConcurrentHashes              = 2
  val FreeAttempts                     = 3
  val MaxBackoff: FiniteDuration       = 15.minutes
  val SetupTokenEnv                    = "WEBUI_SETUP_TOKEN"
  private val FailureMemory            = 1.hour
  private val MaxTrackedClients        = 1024
  private val FailedLoginDelay         = 300.millis
  private val random                   = new SecureRandom()

  /** Consecutive failed logins of one client, and until when it is locked out (epoch millis). */
  final private[web] case class Failures(count: Int, lastFailure: Long, lockedUntil: Long)

  sealed private trait State
  private object State {
    case object Uninitialized                     extends State
    final case class Ready(record: AuthRecord)    extends State
    final case class Broken(message: String)      extends State
  }

  /** Loads `file` if it exists. A corrupt file locks the Web UI (fail closed) instead of allowing a new setup.
    *
    * Without an account, a one-time setup token is required to create it: `setupTokenOverride` (by default the
    * `WEBUI_SETUP_TOKEN` environment variable) or a random one, which is logged prominently.
    */
  def create(
      file: Path,
      sessionTtl: FiniteDuration = DefaultSessionTtl,
      setupTokenOverride: Option[String] = sys.env.get(SetupTokenEnv)
  ): IO[AuthService] = {
    val logger = LoggerFactory.getLogger(getClass)
    for {
      initial <- IO.blocking {
        if (!Files.exists(file)) State.Uninitialized
        else
          decode[AuthRecord](new String(Files.readAllBytes(file), StandardCharsets.UTF_8)) match {
            case Right(record) => State.Ready(record)
            case Left(err) =>
              val msg = s"${file.getFileName} is unreadable, delete it to create a new account"
              // A parsing failure message quotes the file's content (hash, signing secret): never log it
              val reason = err match {
                case _: io.circe.ParsingFailure => "not valid JSON"
                case other                      => other.getMessage
              }
              logger.error(s"$msg: $reason")
              State.Broken(msg)
          }
      }
      token = setupTokenOverride.map(_.trim).filter(_.nonEmpty)
      setupToken <- initial match {
        case State.Uninitialized =>
          val value = token.getOrElse(newSetupToken())
          IO {
            if (token.isDefined) logger.warn(s"No Web UI account exists yet: create it with the setup token from $SetupTokenEnv")
            else
              logger.warn(
                s"""
                   |================================================================
                   |  No Web UI account exists yet. Open the Web UI and enter this
                   |  one-time setup token to create the administrator account:
                   |
                   |      $value
                   |
                   |  (set $SetupTokenEnv to choose your own)
                   |================================================================""".stripMargin
              )
          }.as(Some(value))
        case _ => IO.pure(None)
      }
      ref      <- Ref.of[IO, State](initial)
      lock     <- Semaphore[IO](1)
      hashing  <- Semaphore[IO](MaxConcurrentHashes.toLong)
      failures <- Ref.of[IO, Map[String, Failures]](Map.empty)
    } yield new AuthService(file, ref, lock, hashing, failures, sessionTtl, setupToken)
  }

  /** `XXXX-XXXX-XXXX-XXXX` from an alphabet without look-alike characters (~80 bits). */
  private[web] def newSetupToken(): String = {
    val alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
    (1 to 4).map(_ => (1 to 4).map(_ => alphabet.charAt(random.nextInt(alphabet.length))).mkString).mkString("-")
  }

  private[web] def validate(username: String, password: String): Option[AuthError] =
    if (username.isEmpty) Some(AuthError.Invalid("Username is required"))
    else if (username.length > MaxUsernameLength) Some(AuthError.Invalid(s"Username must be at most $MaxUsernameLength characters"))
    else if (username.exists(c => c.isControl || c == '\n')) Some(AuthError.Invalid("Username contains invalid characters"))
    else if (password.length < MinPasswordLength)
      Some(AuthError.Invalid(s"Password must be at least $MinPasswordLength characters"))
    else None

  private def newRecord(username: String, password: String): AuthRecord = {
    val salt   = bytes(16)
    val secret = bytes(32)
    AuthRecord(username, b64(salt), b64(hash(password, salt, Iterations)), Iterations, b64(secret))
  }

  private[web] def hash(password: String, salt: Array[Byte], iterations: Int): Array[Byte] = {
    val spec = new PBEKeySpec(password.toCharArray, salt, iterations, 256)
    try SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded
    finally spec.clearPassword()
  }

  private def checkPassword(record: AuthRecord, password: String): Boolean =
    Try(MessageDigest.isEqual(hash(password, unb64(record.salt), record.iterations), unb64(record.hash))).getOrElse(false)

  private def sign(record: AuthRecord, payload: String): Array[Byte] = {
    val mac = Mac.getInstance("HmacSHA256")
    mac.init(new SecretKeySpec(unb64(record.secret), "HmacSHA256"))
    mac.doFinal(utf8(payload))
  }

  private def verifyToken(record: AuthRecord, token: String, now: Long): Option[String] =
    token.split('.') match {
      case Array(payload, signature) =>
        Try(unb64(signature)).toOption.filter(MessageDigest.isEqual(_, sign(record, payload))).flatMap { _ =>
          Try(new String(unb64(payload), StandardCharsets.UTF_8)).toOption.flatMap {
            _.split('\n') match {
              case Array(user, expires, epoch)
                  if user == record.username && expires.toLongOption.exists(_ > now) &&
                    epoch.toLongOption.contains(record.sessionEpoch) =>
                Some(user)
              case _ => None
            }
          }
        }
      case _ => None
    }

  private def bytes(n: Int): Array[Byte] = { val b = new Array[Byte](n); random.nextBytes(b); b }
  private def utf8(s: String): Array[Byte] = s.getBytes(StandardCharsets.UTF_8)
  private def b64(b: Array[Byte]): String  = Base64.getUrlEncoder.withoutPadding.encodeToString(b)
  private def unb64(s: String): Array[Byte] = Base64.getUrlDecoder.decode(s)
}
