import cats.effect._
import cats.effect.std.Random
import cats.syntax.all._
import configuration.{Configuration, ConfigurationUtils, FileAndSystemPropertyReader}
import http.HttpClient
import media.JellyfinEmbyClient
import model.Item
import notifications.NotificationService
import org.http4s.client.Client
import org.slf4j.LoggerFactory

import java.nio.channels.ClosedChannelException
import scala.concurrent.duration._

object Server extends IOApp {

  private val logger = LoggerFactory.getLogger(getClass)

  override protected def reportFailure(err: Throwable): IO[Unit] = err match {
    case _: ClosedChannelException => IO(logger.debug("Suppressing ClosedChannelException error", err))
    case _ => IO(logger.error("Failure caught and handled by IOApp", err))
  }

  private val version = IO {
    val props = new java.util.Properties()
    val stream = getClass.getClassLoader.getResourceAsStream("version.properties")
    if (stream != null) try props.load(stream) finally stream.close()
    props.getProperty("version", "unknown")
  }

  def run(args: List[String]): IO[ExitCode] = {
    val oneShot = args.contains("--once")

    HttpClient.rawResource.use { rawClient =>
      val httpClient = HttpClient.fromClient(rawClient)
      val services   = SyncServices(httpClient, rawClient)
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
        _ <- Health.touch
        metrics <- Metrics.create
        _ <- if (oneShot || config.runOnce) {
          runOnce(config, services, metrics)
        } else {
          runServer(config, services, metrics, v)
        }
      } yield ExitCode.Success
    }
  }

  /** Clients shared by every sync cycle. Notifiers are rebuilt per cycle so hot-reloaded settings take effect. */
  private final case class SyncServices(httpClient: HttpClient, rawClient: Client[IO]) {
    private val mediaServers = new JellyfinEmbyClient(rawClient)

    def runFull(config: Configuration, metrics: Option[Metrics]): IO[Boolean] =
      PlexTokenSync.runFull(config, httpClient, metrics, notifier(config), mediaServers.fetchFavorites)

    def runRss(config: Configuration, previous: Ref[IO, Set[Item]]): IO[Boolean] =
      PlexTokenSync.runRss(config, httpClient, previous, None, notifier(config))

    private def notifier(config: Configuration): NotificationService =
      new NotificationService(config.notifications, rawClient)
  }

  private def runOnce(config: Configuration, services: SyncServices, metrics: Metrics): IO[Unit] =
    for {
      success <- services.runFull(config, Some(metrics))
      _ <- Health.touch.whenA(success)
      _ <- IO {
        if (success) logger.info("One-shot full sync completed successfully")
        else logger.error("One-shot full sync failed")
      }
    } yield ()

  private def runServer(config: Configuration, services: SyncServices, metrics: Metrics, version: String): IO[Unit] = {
    val httpClient = services.httpClient

    val sonarrEnabled = config.sonarrInstances.nonEmpty
    val radarrEnabled = config.radarrInstances.nonEmpty

    val serverResource = MetricsServer.resource(config.metricsPort, metrics, version, sonarrEnabled, radarrEnabled)

    serverResource.use { _ =>
      for {
        random <- Random.scalaUtilRandom[IO]
        configRef <- Ref.of[IO, Configuration](config)
        lastModRef <- Ref.of[IO, Option[Long]](FileAndSystemPropertyReader.lastModifiedMillis)
        lastRss <- Ref.of[IO, Set[Item]](Set.empty)

        rssSync <-
          if (config.plexConfiguration.plexWatchlistUrls.isEmpty)
            IO(logger.info("No Plex RSS feeds available, RSS sync disabled")).as(List.empty[IO[Unit]])
          else IO.pure(List(repeat("Plex RSS sync")(
            configRef.get.flatMap(c => services.runRss(c, lastRss)),
            configRef.get.map(_.refreshInterval),
            random
          )))

        _ <- (List[IO[Unit]](
          repeat("Plex token ping")(
            configRef.get.flatMap(c => PingTokenSync.run(c, httpClient).as(false)),
            IO.pure(24.hours),
            random
          ),
          repeat("Plex full sync")(
            configRef.get.flatMap(c => services.runFull(c, Some(metrics))),
            configRef.get.map(_.fullSyncInterval),
            random
          ),
          repeat("Config hot-reload")(
            maybeReloadConfig(configRef, lastModRef, httpClient).as(false),
            IO.pure(30.seconds),
            random
          )
        ) ++ rssSync).parSequence_
      } yield ()
    }
  }

  private def maybeReloadConfig(
    configRef: Ref[IO, Configuration],
    lastModRef: Ref[IO, Option[Long]],
    httpClient: HttpClient
  ): IO[Unit] = {
    val currentLastMod = FileAndSystemPropertyReader.lastModifiedMillis
    lastModRef.get.flatMap {
      case last if currentLastMod == last => IO.unit
      case _ =>
        FileAndSystemPropertyReader.readFresh() match {
          case Right(reader) =>
            ConfigurationUtils.create(reader, httpClient).attempt.flatMap {
              case Right(newConfig) =>
                configRef.set(newConfig) >>
                  lastModRef.set(currentLastMod) >>
                  IO(logger.info("Reloaded configuration from config.yaml"))
              case Left(err) =>
                lastModRef.set(currentLastMod) >>
                  IO(logger.error("Failed to reload config.yaml, keeping previous configuration", err))
            }
          case Left(err) =>
            lastModRef.set(currentLastMod) >>
              IO(logger.error("Failed to read config.yaml, keeping previous configuration", err))
        }
    }
  }

  /** Runs `task` forever with `delay` between runs, refreshing the health marker after each successful cycle.
    * `foreverM` is constant space, and unexpected errors are logged so one bad cycle never kills the loop.
    */
  private def repeat(name: String)(task: IO[Boolean], delay: IO[FiniteDuration], random: Random[IO]): IO[Nothing] = {
    val jitteredDelay = delay.flatMap { d =>
      random.nextLongBounded(math.max(1L, d.toMillis / 5)).map(j => d + j.millis)
    }
    (task
      .flatMap(Health.touch.whenA(_))
      .handleErrorWith(err => IO(logger.error(s"$name failed unexpectedly", err))) >> jitteredDelay.flatMap(IO.sleep)).foreverM
  }
}