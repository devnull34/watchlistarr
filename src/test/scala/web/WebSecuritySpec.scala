package web

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import configuration.WebUiConfiguration
import io.circe.parser.decode
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import java.security.KeyStore
import java.security.cert.X509Certificate
import scala.jdk.CollectionConverters._

class WebSecuritySpec extends AnyFlatSpec with Matchers {

  private val Token = "WXYZ-2345-6789-ABCD"

  private def authFile(): Path = Files.createTempDirectory("watchlistarr-sec").resolve("auth.json")

  private def service(file: Path = authFile(), token: Option[String] = Some(Token)): AuthService =
    AuthService.create(file, setupTokenOverride = token).unsafeRunSync()

  "AuthService setup token" should "be required to create the account" in {
    val auth = service()
    auth.setupToken.unsafeRunSync() shouldBe Some(Token)
    auth.setup("admin", "password1", "").unsafeRunSync() shouldBe Left(AuthError.InvalidSetupToken)
    auth.setup("admin", "password1", "WRONG-TOKEN").unsafeRunSync() shouldBe Left(AuthError.InvalidSetupToken)
    auth.initialized.unsafeRunSync() shouldBe false

    auth.setup("admin", "password1", s"  $Token ").unsafeRunSync().isRight shouldBe true
    auth.setupToken.unsafeRunSync() shouldBe None
  }

  it should "be generated (XXXX-XXXX-XXXX-XXXX) when no override is given, and not at all once an account exists" in {
    val file      = authFile()
    val generated = service(file, token = None).setupToken.unsafeRunSync().getOrElse(fail("no setup token"))
    generated should fullyMatch regex "[A-Z2-9]{4}-[A-Z2-9]{4}-[A-Z2-9]{4}-[A-Z2-9]{4}"
    AuthService.newSetupToken() should not be AuthService.newSetupToken()

    service(file, token = None).setup("admin", "password1", generated).unsafeRunSync().isRight shouldBe false // new random token
    val withOverride = service(file)
    withOverride.setup("admin", "password1", Token).unsafeRunSync().isRight shouldBe true
    service(file).setupToken.unsafeRunSync() shouldBe None
  }

  "AuthService.login" should "back off exponentially per client after repeated failures" in {
    val auth = service()
    auth.setup("admin", "password1", Token).unsafeRunSync()

    (1 to AuthService.FreeAttempts).foreach { _ =>
      auth.login("admin", "wrong-pass", "10.0.0.1").unsafeRunSync() shouldBe Left(AuthError.InvalidCredentials)
    }
    // Still allowed: the lock starts with the next failure
    auth.login("admin", "wrong-pass", "10.0.0.1").unsafeRunSync() shouldBe Left(AuthError.InvalidCredentials)

    // Locked out, even with the right password
    auth.login("admin", "password1", "10.0.0.1").unsafeRunSync() match {
      case Left(AuthError.TooManyAttempts(retry)) => retry should (be >= 1L and be <= 2L)
      case other                                  => fail(s"unexpected $other")
    }
    // Other clients are not affected
    auth.login("admin", "password1", "10.0.0.2").unsafeRunSync().isRight shouldBe true

    // After the lock expires a correct login succeeds and resets the counter
    Thread.sleep(1100)
    auth.login("admin", "password1", "10.0.0.1").unsafeRunSync().isRight shouldBe true
    auth.login("admin", "wrong-pass", "10.0.0.1").unsafeRunSync() shouldBe Left(AuthError.InvalidCredentials)
    auth.login("admin", "password1", "10.0.0.1").unsafeRunSync().isRight shouldBe true
  }

  it should "limit concurrent password hashing" in {
    val auth = service()
    auth.setup("admin", "password1", Token).unsafeRunSync()
    import cats.syntax.all._
    val results = (1 to 6).toList.parTraverse(i => auth.login("admin", "password1", s"10.1.0.$i")).unsafeRunSync()
    results.forall(_.isRight) shouldBe true
    AuthService.MaxConcurrentHashes shouldBe 2
  }

  "AuthService.revokeAll" should "invalidate every session, persist the epoch and return a fresh session" in {
    val file = authFile()
    val auth = service(file)
    val a    = auth.setup("admin", "password1", Token).unsafeRunSync().toOption.get
    val b    = auth.login("admin", "password1").unsafeRunSync().toOption.get
    auth.verify(a).unsafeRunSync() shouldBe Some("admin")

    val fresh = auth.revokeAll().unsafeRunSync().fold(e => fail(e.message), identity)
    auth.verify(a).unsafeRunSync() shouldBe None
    auth.verify(b).unsafeRunSync() shouldBe None
    auth.verify(fresh).unsafeRunSync() shouldBe Some("admin")

    val record = decode[AuthRecord](new String(Files.readAllBytes(file), StandardCharsets.UTF_8)).fold(e => fail(e), identity)
    record.sessionEpoch shouldBe 1L
    // A restarted instance honours the persisted epoch
    service(file).verify(fresh).unsafeRunSync() shouldBe Some("admin")
    service(file).verify(a).unsafeRunSync() shouldBe None
  }

  "AuthRecord" should "read auth.json files written before sessionEpoch existed" in {
    decode[AuthRecord]("""{"username":"a","salt":"s","hash":"h","iterations":1,"secret":"x"}""").map(_.sessionEpoch) shouldBe Right(0L)
  }

  "TlsKeystore.sanEntries" should "include localhost, the machine name and address, and configured names" in {
    val san = TlsKeystore.sanEntries(List("watchlistarr.home.arpa", "192.168.1.10", "fe80::1", "bad name"), (Some("Hellcat"), Some("10.0.0.5")))
    san shouldBe List("dns:localhost", "ip:127.0.0.1", "dns:hellcat", "ip:10.0.0.5", "dns:watchlistarr.home.arpa", "ip:192.168.1.10", "ip:fe80::1")
  }

  "TlsKeystore.ensure" should "put the configured host names into the generated certificate" in {
    val path = Files.createTempDirectory("watchlistarr-san").resolve("ks.p12")
    TlsKeystore.ensure(path, "changeit-1", List("watchlistarr.home.arpa", "192.168.50.5")).unsafeRunSync()
    val ks = KeyStore.getInstance("PKCS12")
    val in = Files.newInputStream(path)
    try ks.load(in, "changeit-1".toCharArray)
    finally in.close()
    val cert  = ks.getCertificate(TlsKeystore.Alias).asInstanceOf[X509Certificate]
    val names = cert.getSubjectAlternativeNames.asScala.map(_.asScala.toList(1).toString).toSet
    names should contain allOf ("localhost", "127.0.0.1", "watchlistarr.home.arpa", "192.168.50.5")
  }

  "TlsKeystore.resolve" should "fail instead of generating a keystore for a missing configured path" in {
    val dir     = Files.createTempDirectory("watchlistarr-ks")
    val missing = dir.resolve("custom.p12")
    val webui   = WebUiConfiguration(httpsEnabled = true, tlsKeystorePath = Some(missing.toString))
    val err     = TlsKeystore.resolve(webui, dir.toFile).attempt.unsafeRunSync()
    err.left.map(_.getMessage).left.getOrElse(fail("expected a failure")) should include("does not exist")
    Files.exists(missing) shouldBe false
    TlsKeystore.context(webui, dir.toFile).attempt.unsafeRunSync().isLeft shouldBe true

    // An existing configured keystore is used as is
    TlsKeystore.ensure(missing, "pw-123456").unsafeRunSync()
    val modified = Files.getLastModifiedTime(missing)
    TlsKeystore.resolve(webui, dir.toFile).unsafeRunSync() shouldBe missing
    Files.getLastModifiedTime(missing) shouldBe modified

    // Without a configured path the default keystore is generated
    TlsKeystore.resolve(WebUiConfiguration(), dir.toFile).unsafeRunSync() shouldBe dir.resolve(TlsKeystore.DefaultFileName)
    IO.blocking(Files.exists(dir.resolve(TlsKeystore.DefaultFileName))).unsafeRunSync() shouldBe true
  }
}
