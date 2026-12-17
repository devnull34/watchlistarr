package web

import cats.effect.IO
import configuration.WebUiConfiguration
import fs2.io.net.tls.TLSContext
import org.slf4j.LoggerFactory

import java.io.File
import java.net.InetAddress
import java.nio.charset.StandardCharsets
import java.nio.file.attribute.PosixFilePermissions
import java.nio.file.{Files, Path, Paths}
import java.util.concurrent.TimeUnit
import scala.util.Try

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

  /** Subject alternative names for the self-signed certificate: `localhost`, `127.0.0.1`, this machine's host name and
    * address, and `extra` (`webui.tlsHostnames`). IP literals become `ip:` entries, everything else `dns:`.
    */
  def sanEntries(extra: List[String] = Nil, local: => (Option[String], Option[String]) = localHost): List[String] = {
    val (hostName, address) = local
    val names               = List("localhost", "127.0.0.1") ++ hostName.toList ++ address.toList ++ extra
    names
      .map(_.trim.stripPrefix("[").stripSuffix("]"))
      .filter(n => n.nonEmpty && n.forall(c => c.isLetterOrDigit || c == '.' || c == '-' || c == ':' || c == '*'))
      .map(n => if (isIpLiteral(n)) s"ip:$n" else s"dns:${n.toLowerCase}")
      .distinct
  }

  private def isIpLiteral(s: String): Boolean =
    s.contains(':') || (s.split('.').length == 4 && s.split('.').forall(p => p.nonEmpty && p.length <= 3 && p.forall(_.isDigit)))

  /** Host name and address of this machine, when they resolve. */
  private def localHost: (Option[String], Option[String]) =
    Try(InetAddress.getLocalHost).toOption.fold[(Option[String], Option[String])]((None, None)) { a =>
      (Option(a.getHostName).filter(_.nonEmpty), Option(a.getHostAddress).filterNot(_.startsWith("127.")))
    }

  /** Generates a self-signed RSA 2048 PKCS12 keystore (mode 0600) at `path` unless it already exists. */
  def ensure(path: Path, password: String, hostnames: List[String] = Nil): IO[Path] =
    IO.blocking(Files.exists(path)).flatMap {
      case true  => IO.pure(path)
      case false => generate(path, password, sanEntries(hostnames)).as(path)
    }

  /** The keystore to use: a configured `webui.tlsKeystorePath` must exist (it is never generated or overwritten);
    * otherwise the default `<configDir>/watchlistarr.p12` is generated on first use.
    */
  def resolve(webui: WebUiConfiguration, configDir: File): IO[Path] = {
    val path = keystorePath(webui, configDir)
    webui.tlsKeystorePath match {
      case Some(configured) =>
        IO.blocking(Files.isRegularFile(path)).flatMap {
          case true => IO.pure(path)
          case false =>
            IO.raiseError(
              new IllegalStateException(
                s"webui.tlsKeystorePath '$configured' does not exist. Provide the PKCS12 keystore or remove the setting " +
                  "to use a generated self-signed certificate"
              )
            )
        }
      case None => ensure(path, password(webui), webui.tlsHostnames)
    }
  }

  private def generate(path: Path, password: String, san: List[String]): IO[Unit] =
    IO.blocking {
      Option(path.toAbsolutePath.getParent).foreach(Files.createDirectories(_))
      val exe     = if (System.getProperty("os.name", "").toLowerCase.contains("win")) "keytool.exe" else "keytool"
      val bundled = Paths.get(System.getProperty("java.home"), "bin", exe)
      val keytool = if (Files.isExecutable(bundled)) bundled.toString else "keytool"
      val command = java.util.List.of(
        keytool, "-genkeypair", "-alias", Alias, "-keyalg", "RSA", "-keysize", "2048", "-storetype", "PKCS12",
        "-keystore", path.toAbsolutePath.toString, "-validity", "3650", "-dname", "CN=watchlistarr, O=watchlistarr",
        "-ext", s"SAN=${san.mkString(",")}", "-storepass:env", "WATCHLISTARR_KS_PASS", "-keypass:env",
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
      restrictPermissions(path)
    } >> IO(logger.info(s"Generated self-signed HTTPS keystore at $path (SAN: ${san.mkString(", ")})"))

  /** `rw-------` (0600): the keystore holds the private key. A no-op on file systems without POSIX permissions. */
  private[web] def restrictPermissions(path: Path): Unit = {
    Try(Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-------")))
    ()
  }

  /** TLS context for Ember, generating the default keystore first when needed. */
  def context(webui: WebUiConfiguration, configDir: File): IO[TLSContext[IO]] = {
    val pass = password(webui).toCharArray
    resolve(webui, configDir).flatMap(p => TLSContext.Builder.forAsync[IO].fromKeyStoreFile(fs2.io.file.Path.fromNioPath(p), pass, pass))
  }
}
