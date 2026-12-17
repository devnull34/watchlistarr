package web

import cats.effect.unsafe.implicits.global
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import scala.concurrent.duration._

class AuthServiceSpec extends AnyFlatSpec with Matchers {

  private def authFile(): Path = Files.createTempDirectory("watchlistarr-auth").resolve("auth.json")

  private val SetupToken = "TEST-SETUP-TOKEN"

  private def service(file: Path = authFile(), ttl: FiniteDuration = AuthService.DefaultSessionTtl): AuthService =
    AuthService.create(file, ttl, Some(SetupToken)).unsafeRunSync()

  "AuthService.setup" should "create the account once and persist only a salted PBKDF2 hash" in {
    val file = authFile()
    val auth = service(file)
    auth.initialized.unsafeRunSync() shouldBe false

    val token = auth.setup(" admin ", "s3cret-pass", SetupToken).unsafeRunSync().fold(e => fail(e.message), identity)
    auth.initialized.unsafeRunSync() shouldBe true
    auth.verify(token).unsafeRunSync() shouldBe Some("admin")

    val stored = new String(Files.readAllBytes(file), StandardCharsets.UTF_8)
    stored should include("\"username\" : \"admin\"")
    stored should include(s"\"iterations\" : ${AuthService.Iterations}")
    stored should not include "s3cret-pass"
  }

  it should "refuse a second setup with AlreadyInitialized" in {
    val auth = service()
    auth.setup("admin", "password1", SetupToken).unsafeRunSync().isRight shouldBe true
    auth.setup("other", "password2", SetupToken).unsafeRunSync() shouldBe Left(AuthError.AlreadyInitialized)
  }

  it should "reject an empty username or a password shorter than 6 characters" in {
    val auth = service()
    auth.setup("  ", "password1", SetupToken).unsafeRunSync() shouldBe a[Left[_, _]]
    auth.setup("admin", "12345", SetupToken).unsafeRunSync() match {
      case Left(AuthError.Invalid(msg)) => msg should include("at least 6")
      case other                        => fail(s"unexpected $other")
    }
    auth.initialized.unsafeRunSync() shouldBe false
  }

  "AuthService.login" should "accept valid credentials and reject invalid ones" in {
    val file = authFile()
    service(file).setup("admin", "password1", SetupToken).unsafeRunSync()

    // A fresh instance reads the persisted account
    val auth = service(file)
    auth.initialized.unsafeRunSync() shouldBe true
    val token = auth.login("Admin", "password1").unsafeRunSync().fold(e => fail(e.message), identity)
    auth.verify(token).unsafeRunSync() shouldBe Some("admin")

    auth.login("admin", "wrong-password").unsafeRunSync() shouldBe Left(AuthError.InvalidCredentials)
    auth.login("nobody", "password1").unsafeRunSync() shouldBe Left(AuthError.InvalidCredentials)
  }

  it should "not log in before an account exists" in {
    service().login("admin", "password1").unsafeRunSync() shouldBe a[Left[_, _]]
  }

  "AuthService.verify" should "reject tampered, foreign, malformed and expired session tokens" in {
    val auth  = service()
    val token = auth.setup("admin", "password1", SetupToken).unsafeRunSync().toOption.get

    val Array(payload, signature) = token.split('.')
    val forgedPayload             = java.util.Base64.getUrlEncoder.withoutPadding.encodeToString(s"admin\n${Long.MaxValue}".getBytes)
    auth.verify(s"$forgedPayload.$signature").unsafeRunSync() shouldBe None
    auth.verify(s"$payload.${signature.reverse}").unsafeRunSync() shouldBe None
    auth.verify("garbage").unsafeRunSync() shouldBe None
    auth.verify("").unsafeRunSync() shouldBe None

    // Another installation has another secret
    val other = service()
    other.setup("admin", "password1", SetupToken).unsafeRunSync()
    other.verify(token).unsafeRunSync() shouldBe None

    val expiring = service(ttl = -1.second)
    val expired  = expiring.setup("admin", "password1", SetupToken).unsafeRunSync().toOption.get
    expiring.verify(expired).unsafeRunSync() shouldBe None
  }

  "AuthService.changePassword" should "require the current password and invalidate older sessions" in {
    val auth = service()
    val old  = auth.setup("admin", "password1", SetupToken).unsafeRunSync().toOption.get

    auth.changePassword("wrong", "password2").unsafeRunSync() shouldBe a[Left[_, _]]
    auth.changePassword("password1", "123").unsafeRunSync() shouldBe a[Left[_, _]]

    val fresh = auth.changePassword("password1", "password2").unsafeRunSync().fold(e => fail(e.message), identity)
    auth.verify(old).unsafeRunSync() shouldBe None
    auth.verify(fresh).unsafeRunSync() shouldBe Some("admin")
    auth.login("admin", "password1").unsafeRunSync() shouldBe Left(AuthError.InvalidCredentials)
    auth.login("admin", "password2").unsafeRunSync().isRight shouldBe true
  }

  "AuthService.create" should "fail closed on a corrupt auth.json" in {
    val file = authFile()
    Files.createDirectories(file.getParent)
    Files.write(file, "{not json".getBytes(StandardCharsets.UTF_8))
    val auth = service(file)
    auth.initialized.unsafeRunSync() shouldBe true
    auth.setup("admin", "password1", SetupToken).unsafeRunSync() shouldBe Left(AuthError.AlreadyInitialized)
    auth.login("admin", "password1").unsafeRunSync() shouldBe a[Left[_, _]]
  }
}
