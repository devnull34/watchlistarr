package web

import cats.effect.std.Semaphore
import cats.effect.{IO, Ref}
import io.circe.generic.semiauto.deriveCodec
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
  */
final case class AuthRecord(username: String, salt: String, hash: String, iterations: Int, secret: String)

object AuthRecord {
  implicit val codec: Codec[AuthRecord] = deriveCodec
}

sealed trait AuthError { def message: String }

object AuthError {
  case object AlreadyInitialized               extends AuthError { val message = "An account already exists" }
  case object InvalidCredentials               extends AuthError { val message = "Invalid username or password" }
  final case class Invalid(message: String)    extends AuthError
  final case class Unavailable(message: String) extends AuthError
}

/** Single-account authentication for the Web UI.
  *
  * Sessions are stateless: the cookie holds `base64url(username \n expiresAtMillis)` and an HMAC-SHA256 signature over
  * it. Changing the password rotates the secret, which invalidates every other session.
  */
final class AuthService private (file: Path, state: Ref[IO, AuthService.State], lock: Semaphore[IO], sessionTtl: FiniteDuration) {

  import AuthService._

  private val logger = LoggerFactory.getLogger(getClass)

  /** Whether an account exists (a corrupt `auth.json` also counts, so it can't be overwritten through setup). */
  def initialized: IO[Boolean] = state.get.map {
    case State.Uninitialized => false
    case _                   => true
  }

  /** Creates the one account, only while none exists. Returns a session token. */
  def setup(username: String, password: String): IO[Either[AuthError, String]] =
    lock.permit.surround {
      state.get.flatMap {
        case State.Uninitialized =>
          validate(username.trim, password) match {
            case Some(err) => IO.pure(Left(err))
            case None =>
              for {
                record <- IO.blocking(newRecord(username.trim, password))
                _      <- persist(record)
                _      <- state.set(State.Ready(record))
                _      <- IO(logger.info(s"Web UI account '${record.username}' created"))
              } yield Right(issue(record))
          }
        case _ => IO.pure(Left(AuthError.AlreadyInitialized))
      }
    }

  /** Verifies the credentials and returns a session token. Failures are slowed down to make guessing expensive. */
  def login(username: String, password: String): IO[Either[AuthError, String]] =
    state.get.flatMap {
      case State.Uninitialized => IO.pure(Left(AuthError.Unavailable("No account has been created yet")))
      case State.Broken(msg)   => IO.pure(Left(AuthError.Unavailable(msg)))
      case State.Ready(record) =>
        IO.blocking(checkPassword(record, password)).flatMap { passwordOk =>
          val nameOk = MessageDigest.isEqual(utf8(record.username.toLowerCase), utf8(username.trim.toLowerCase))
          if (passwordOk && nameOk) IO.pure(Right(issue(record)))
          else
            IO(logger.warn("Failed Web UI login attempt")) >> IO.sleep(FailedLoginDelay).as(Left(AuthError.InvalidCredentials))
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
          IO.blocking(checkPassword(record, currentPassword)).flatMap {
            case false => IO.sleep(FailedLoginDelay).as(Left(AuthError.Invalid("Current password is incorrect")))
            case true =>
              validate(record.username, newPassword) match {
                case Some(err) => IO.pure(Left(err))
                case None =>
                  for {
                    next <- IO.blocking(newRecord(record.username, newPassword))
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
    val payload = b64(utf8(s"${record.username}\n${System.currentTimeMillis() + sessionTtl.toMillis}"))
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
  private val FailedLoginDelay         = 300.millis
  private val random                   = new SecureRandom()

  sealed private trait State
  private object State {
    case object Uninitialized                     extends State
    final case class Ready(record: AuthRecord)    extends State
    final case class Broken(message: String)      extends State
  }

  /** Loads `file` if it exists. A corrupt file locks the Web UI (fail closed) instead of allowing a new setup. */
  def create(file: Path, sessionTtl: FiniteDuration = DefaultSessionTtl): IO[AuthService] = {
    val logger = LoggerFactory.getLogger(getClass)
    for {
      initial <- IO.blocking {
        if (!Files.exists(file)) State.Uninitialized
        else
          decode[AuthRecord](new String(Files.readAllBytes(file), StandardCharsets.UTF_8)) match {
            case Right(record) => State.Ready(record)
            case Left(err) =>
              val msg = s"${file.getFileName} is unreadable, delete it to create a new account"
              logger.error(s"$msg: ${err.getMessage}")
              State.Broken(msg)
          }
      }
      ref  <- Ref.of[IO, State](initial)
      lock <- Semaphore[IO](1)
    } yield new AuthService(file, ref, lock, sessionTtl)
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
              case Array(user, expires) if user == record.username && expires.toLongOption.exists(_ > now) => Some(user)
              case _                                                                                   => None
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
