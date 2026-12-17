package web

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import configuration.WebUiConfiguration
import monitoring.{Metrics, MetricsServer}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.net.{ServerSocket, URI}
import java.net.http.{HttpClient => JHttpClient, HttpRequest, HttpResponse}
import java.nio.file.{Files, Path}
import java.security.KeyStore
import java.security.cert.X509Certificate
import javax.net.ssl.{SSLContext, SSLParameters, TrustManager, X509TrustManager}

class TlsKeystoreSpec extends AnyFlatSpec with Matchers {

  private def tempDir(): Path = Files.createTempDirectory("watchlistarr-tls")

  private def freePort(): Int = { val s = new ServerSocket(0); try s.getLocalPort finally s.close() }

  "TlsKeystore.ensure" should "generate a self-signed RSA PKCS12 keystore once" in {
    val path = tempDir().resolve("nested").resolve("watchlistarr.p12")
    TlsKeystore.ensure(path, "changeit-123").unsafeRunSync() shouldBe path
    Files.exists(path) shouldBe true

    val ks = KeyStore.getInstance("PKCS12")
    val in = Files.newInputStream(path)
    try ks.load(in, "changeit-123".toCharArray) finally in.close()
    ks.containsAlias(TlsKeystore.Alias) shouldBe true
    ks.isKeyEntry(TlsKeystore.Alias) shouldBe true
    val cert = ks.getCertificate(TlsKeystore.Alias).asInstanceOf[X509Certificate]
    cert.getPublicKey.getAlgorithm shouldBe "RSA"
    cert.getSubjectX500Principal.getName should include("CN=watchlistarr")
    cert.getSubjectX500Principal shouldBe cert.getIssuerX500Principal

    val modified = Files.getLastModifiedTime(path)
    TlsKeystore.ensure(path, "changeit-123").unsafeRunSync()
    Files.getLastModifiedTime(path) shouldBe modified
  }

  "TlsKeystore.restrictPermissions" should "make the keystore readable by its owner only (0600) where POSIX permissions exist" in {
    val path = Files.createTempFile("watchlistarr", ".p12")
    TlsKeystore.restrictPermissions(path)
    if (path.getFileSystem.supportedFileAttributeViews().contains("posix"))
      java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(path)) shouldBe "rw-------"
    else Files.exists(path) shouldBe true
  }

  "TlsKeystore.keystorePath" should "default to watchlistarr.p12 in the config folder" in {
    val dir = tempDir()
    TlsKeystore.keystorePath(WebUiConfiguration(), dir.toFile) shouldBe dir.resolve("watchlistarr.p12")
    TlsKeystore.keystorePath(WebUiConfiguration(tlsKeystorePath = Some("/x/y.p12")), dir.toFile).toString should endWith("y.p12")
  }

  "TlsKeystore.context" should "build a TLSContext from a generated keystore" in {
    val dir = tempDir()
    noException should be thrownBy TlsKeystore.context(WebUiConfiguration(httpsEnabled = true), dir.toFile).unsafeRunSync()
    Files.exists(dir.resolve(TlsKeystore.DefaultFileName)) shouldBe true
  }

  "WebServer.resource" should "serve /healthz over HTTPS with the generated self-signed certificate" in {
    val dir     = tempDir()
    val port    = freePort()
    val webui   = WebUiConfiguration(httpEnabled = false, httpsEnabled = true, httpsPort = port, tlsKeystorePassword = Some("pw-123456"))
    val metrics = Metrics.create.unsafeRunSync()
    val app     = WebServer.app(MetricsServer.dynamicRoutes(metrics, "test", IO.pure((true, false))), None)

    val trustAll = Array[TrustManager](new X509TrustManager {
      def checkClientTrusted(chain: Array[X509Certificate], authType: String): Unit = ()
      def checkServerTrusted(chain: Array[X509Certificate], authType: String): Unit = ()
      def getAcceptedIssuers: Array[X509Certificate]                                = Array.empty
    })
    val ssl = SSLContext.getInstance("TLS")
    ssl.init(null, trustAll, new java.security.SecureRandom())
    val params = new SSLParameters()
    params.setEndpointIdentificationAlgorithm(null)
    val client = JHttpClient.newBuilder().sslContext(ssl).sslParameters(params).build()

    val (servers, body) = WebServer.resource(webui, dir.toFile, app).use { servers =>
      IO.blocking {
        val req = HttpRequest.newBuilder(URI.create(s"https://127.0.0.1:$port/healthz")).GET().build()
        val res = client.send(req, HttpResponse.BodyHandlers.ofString())
        res.statusCode() shouldBe 200
        (servers.size, res.body())
      }
    }.unsafeRunSync()

    servers shouldBe 1
    body should include("\"status\":\"ok\"")
    Files.exists(dir.resolve(TlsKeystore.DefaultFileName)) shouldBe true
  }
}
