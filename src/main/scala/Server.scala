import cats.effect._
import cats.effect.std.Random
import cats.syntax.all._
import configuration.{ConfigurationUtils, FileAndSystemPropertyReader}
import http.HttpClient
import org.slf4j.LoggerFactory

import java.nio.channels.ClosedChannelException
import scala.concurrent.duration._

object Server extends IOApp {

  private val logger = LoggerFactory.getLogger(getClass)

  override protected def reportFailure(err: Throwable): IO[Unit] = err match {
    case _: ClosedChannelException => IO(logger.debug("Suppressing ClosedChannelException error", err))
    case _                         => IO(logger.error("Failure caught and handled by IOApp", err))
  }

  private val version = IO {
    val props  = new java.util.Properties()
    val stream = getClass.getClassLoader.getResourceAsStream("version.properties")
    if (stream != null) try props.load(stream) finally stream.close()
    props.getProperty("version", "unknown")
  }

  // A single HTTP client is shared by every sync for the lifetime of the app (see HttpClient.resource).
  def run(args: List[String]): IO[ExitCode] = HttpClient.resource.use { httpClient =>
    for {
      v <- version
      _ <- IO {
        val rt = Runtime.getRuntime
        logger.info(
          s"watchlistarr v$v starting on Java ${System.getProperty("java.version")}, " +
            s"maxHeap=${rt.maxMemory / (1024 * 1024)}MB, cpus=${rt.availableProcessors}"
        )
      }
      config <- ConfigurationUtils.create(FileAndSystemPropertyReader, httpClient)
      random <- Random.scalaUtilRandom[IO]
      // We should be considerate with the Plex servers, so jitter the RSS interval
      rssDelay = random
        .nextLongBounded(3 * config.refreshInterval.toMillis)
        .map(jitter => config.refreshInterval + jitter.millis)
      _ <- List[IO[Unit]](
        repeat("Plex token ping")(PingTokenSync.run(config, httpClient), IO.pure(24.hours)),
        repeat("Plex RSS sync")(PlexTokenSync.run(config, httpClient, runFullSync = false), rssDelay),
        repeat("Plex delete sync")(
          PlexTokenDeleteSync.run(config, httpClient),
          IO.pure(config.deleteConfiguration.deleteInterval)
        ),
        repeat("Plex full sync")(PlexTokenSync.run(config, httpClient, runFullSync = true), IO.pure(19.minutes))
      ).parSequence_
    } yield ExitCode.Success
  }

  /** Runs `task` forever with `delay` between runs.
    *
    * Memory-leak fix: the previous `for { _ <- task; _ <- sleep; _ <- loop() } yield ()` recursion appended a `map`
    * continuation on every iteration, so the fiber's continuation stack grew without bound. `foreverM` is constant
    * space. Unexpected errors are logged so one bad cycle never kills the loop (or the whole app).
    */
  private def repeat(name: String)(task: IO[Unit], delay: IO[FiniteDuration]): IO[Nothing] =
    (task.handleErrorWith(err => IO(logger.error(s"$name failed unexpectedly", err))) >> delay.flatMap(IO.sleep))
      .foreverM
}
