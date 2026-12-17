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
}
