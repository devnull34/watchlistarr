import cats.effect._
import cats.effect.std.Random
import cats.syntax.all._
import configuration.{ConfigurationUtils, FileAndSystemPropertyReader}
import http.HttpClient
import model.Item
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
      config  <- ConfigurationUtils.create(FileAndSystemPropertyReader, httpClient)
      _       <- Health.touch
      random  <- Random.scalaUtilRandom[IO]
      lastRss <- Ref.of[IO, Set[Item]](Set.empty)
      // We should be considerate with the Plex servers: each RSS poll waits refreshInterval plus a random jitter of
      // 0-20% of refreshInterval (e.g. 120s-144s for the default 120s)
      rssDelay = random
        .nextLongBounded(math.max(1L, config.refreshInterval.toMillis / 5))
        .map(jitter => config.refreshInterval + jitter.millis)
      rssSync <-
        if (config.plexConfiguration.plexWatchlistUrls.isEmpty)
          IO(logger.info("No Plex RSS feeds available, RSS sync disabled")).as(List.empty[IO[Unit]])
        else IO.pure(List(repeat("Plex RSS sync")(PlexTokenSync.runRss(config, httpClient, lastRss), rssDelay)))
      _ <- (List[IO[Unit]](
        repeat("Plex token ping")(PingTokenSync.run(config, httpClient).as(false), IO.pure(24.hours)),
        repeat("Plex full sync")(PlexTokenSync.runFull(config, httpClient), IO.pure(config.fullSyncInterval))
      ) ++ rssSync).parSequence_
    } yield ExitCode.Success
  }

  /** Runs `task` forever with `delay` between runs, refreshing the health marker after each successful cycle.
    * `foreverM` is constant space, and unexpected errors are logged so one bad cycle never kills the loop.
    */
  private def repeat(name: String)(task: IO[Boolean], delay: IO[FiniteDuration]): IO[Nothing] =
    (task
      .flatMap(Health.touch.whenA(_))
      .handleErrorWith(err => IO(logger.error(s"$name failed unexpectedly", err))) >> delay.flatMap(IO.sleep)).foreverM
}
