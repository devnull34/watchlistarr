package monitoring

import cats.effect.IO
import org.slf4j.LoggerFactory

import java.nio.file.{Files, Path, Paths}
import java.nio.file.attribute.FileTime

/** Liveness marker for the Docker `HEALTHCHECK`: the file's modification time is refreshed on startup and after every
  * successful sync cycle. Location: `-Dhealthcheck.file` / `HEALTHCHECK_FILE`, default `/tmp/watchlistarr-healthy`.
  */
object Health {

  private val logger = LoggerFactory.getLogger(getClass)

  private lazy val file: Path = Paths.get(
    Option(System.getProperty("healthcheck.file"))
      .orElse(sys.env.get("HEALTHCHECK_FILE"))
      .getOrElse("/tmp/watchlistarr-healthy")
  )

  def touch: IO[Unit] =
    IO.blocking {
      if (Files.exists(file)) Files.setLastModifiedTime(file, FileTime.fromMillis(System.currentTimeMillis()))
      else Files.createFile(file)
      ()
    }.handleErrorWith(err => IO(logger.debug(s"Unable to update health marker $file: $err")))

  /** Where the active listeners are recorded for `healthcheck.sh`, so ports set in config.yaml / the Web UI are probed
    * too: `WATCHLISTARR_HEALTH_PORT_FILE`, default `/tmp/watchlistarr-health-port`.
    */
  private lazy val portFile: Path =
    Paths.get(sys.env.getOrElse("WATCHLISTARR_HEALTH_PORT_FILE", "/tmp/watchlistarr-health-port"))

  /** Writes one `<scheme> <port>` line per listener (e.g. `http 9090`), HTTP first. */
  def writePorts(listeners: List[(String, Int)]): IO[Unit] =
    IO.blocking {
      val content = listeners.sortBy(_._1).map { case (scheme, port) => s"$scheme $port\n" }.mkString
      Files.write(portFile, content.getBytes(java.nio.charset.StandardCharsets.UTF_8))
      ()
    }.handleErrorWith(err => IO(logger.debug(s"Unable to write health port file $portFile: $err")))
}
