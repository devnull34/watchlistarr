package web

import cats.effect.IO
import configuration.WebUiConfiguration
import fs2.io.net.tls.TLSContext
import org.slf4j.LoggerFactory

import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths}
import java.util.concurrent.TimeUnit

/** HTTPS keystore handling: uses the configured PKCS12 keystore or generates a self-signed one with `keytool`. */
object TlsKeystore {

  private val logger = LoggerFactory.getLogger(getClass)

  val Alias           = "watchlistarr"
  val DefaultFileName = "watchlistarr.p12"

  /** Used when `webui.tlsKeystorePassword` is not set. The generated key is self-signed and lives next to the config, so
    * the password only satisfies the PKCS12 format.
    */
  val DefaultPassword = "watchlistarr"

  /** Keystore path: the configured one, else `<configDir>/watchlistarr.p12`. */
  def keystorePath(webui: WebUiConfiguration, configDir: File): Path =
    webui.tlsKeystorePath.map(Paths.get(_)).getOrElse(configDir.toPath.resolve(DefaultFileName))

  def password(webui: WebUiConfiguration): String = webui.tlsKeystorePassword.getOrElse(DefaultPassword)

  /** Generates a self-signed RSA 2048 PKCS12 keystore at `path` unless it already exists. */
  def ensure(path: Path, password: String): IO[Path] =
    IO.blocking(Files.exists(path)).flatMap {
      case true  => IO.pure(path)
      case false => generate(path, password).as(path)
    }

  private def generate(path: Path, password: String): IO[Unit] =
    IO.blocking {
      Option(path.toAbsolutePath.getParent).foreach(Files.createDirectories(_))
      val exe     = if (System.getProperty("os.name", "").toLowerCase.contains("win")) "keytool.exe" else "keytool"
      val bundled = Paths.get(System.getProperty("java.home"), "bin", exe)
      val keytool = if (Files.isExecutable(bundled)) bundled.toString else "keytool"
      val command = java.util.List.of(
        keytool, "-genkeypair", "-alias", Alias, "-keyalg", "RSA", "-keysize", "2048", "-storetype", "PKCS12",
        "-keystore", path.toAbsolutePath.toString, "-validity", "3650", "-dname", "CN=watchlistarr, O=watchlistarr",
        "-ext", "SAN=dns:localhost,ip:127.0.0.1", "-storepass:env", "WATCHLISTARR_KS_PASS", "-keypass:env",
        "WATCHLISTARR_KS_PASS", "-noprompt"
      )
      val builder = new ProcessBuilder(command).redirectErrorStream(true)
      // Passed through the environment so the password never shows up in the process list
      builder.environment().put("WATCHLISTARR_KS_PASS", password)
      val process = builder.start()
      val output  = new String(process.getInputStream.readAllBytes(), StandardCharsets.UTF_8).trim
      if (!process.waitFor(60, TimeUnit.SECONDS)) {
        process.destroyForcibly()
        throw new IllegalStateException("keytool timed out generating the HTTPS keystore")
      }
      if (process.exitValue() != 0 || !Files.exists(path))
        throw new IllegalStateException(s"keytool failed (exit ${process.exitValue()}): $output")
    } >> IO(logger.info(s"Generated self-signed HTTPS keystore at $path"))

  /** TLS context for Ember, generating the keystore first when needed. */
  def context(webui: WebUiConfiguration, configDir: File): IO[TLSContext[IO]] = {
    val path = keystorePath(webui, configDir)
    val pass = password(webui).toCharArray
    ensure(path, password(webui)).flatMap(p => TLSContext.Builder.forAsync[IO].fromKeyStoreFile(fs2.io.file.Path.fromNioPath(p), pass, pass))
  }
}
