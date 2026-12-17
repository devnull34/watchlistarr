import cats.effect._
import cats.effect.std.{Queue, Random, Semaphore}
import cats.syntax.all._
import configuration.{ConfigReloader, Configuration, ConfigurationUtils, FileAndSystemPropertyReader, NotificationConfiguration}
import http.HttpClient
import media.JellyfinEmbyClient
import model.Item
import monitoring.{Health, Metrics, MetricsServer}
import notifications.NotificationService
import org.http4s.client.Client
import org.slf4j.LoggerFactory
import web.{AuthService, SyncStatus, WebRoutes, WebServer}

import java.nio.channels.ClosedChannelException
import scala.concurrent.duration._

object Server extends IOApp {

  private val logger = LoggerFactory.getLogger(getClass)

  /** `/healthz` reports 503 when no sync cycle finished for 3 full-sync intervals, but never sooner than this. */
  private val MinStaleAfter: FiniteDuration = 15.minutes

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
      val reader     = FileAndSystemPropertyReader
      for {
        v <- version
        _ <- IO {
          val rt = Runtime.getRuntime
          logger.info(
            s"watchlistarr v$v starting on Java ${System.getProperty("java.version")}, " +
              s"maxHeap=${rt.maxMemory / (1024 * 1024)}MB, cpus=${rt.availableProcessors}"
          )
        }
        bootstrap = ConfigurationUtils.bootstrap(reader)
        _       <- ConfigReloader.applyLogging(bootstrap)
        _       <- Health.touch
        metrics <- Metrics.create
        _ <-
          if (oneShot || bootstrap.runOnce)
            ConfigurationUtils.create(reader, httpClient).flatMap(runOnce(_, services, metrics))
          else if (bootstrap.webui.enabled)
            // Bring the Web UI up immediately, even with an empty or broken config; the real configuration (which probes
            // Sonarr/Radarr) is loaded in the background and sync starts once it is valid.
            runServer(bootstrap, services, metrics, v, loadInBackground = true)
          else
            ConfigurationUtils.create(reader, httpClient).flatMap(runServer(_, services, metrics, v, loadInBackground = false))
      } yield ExitCode.Success
    }
  }

  /** Clients shared by every sync cycle. Notifiers are rebuilt per cycle so hot-reloaded settings take effect. Full and
    * RSS syncs share `syncLock`, so they never download the same libraries or POST the same item concurrently.
    */
  private final case class SyncServices(httpClient: HttpClient, rawClient: Client[IO]) {
    private val mediaServers = new JellyfinEmbyClient(rawClient)

    def runFull(config: Configuration, metrics: Option[Metrics]): IO[Boolean] =
      PlexTokenSync.runFull(config, httpClient, metrics, notifier(config.notifications), mediaServers.fetchFavorites)

    def runRss(config: Configuration, previous: Ref[IO, Set[Item]], metrics: Metrics, onDeferred: IO[Unit]): IO[Boolean] =
      PlexTokenSync.runRss(config, httpClient, previous, Some(metrics), notifier(config.notifications), onDeferred)

    def notifier(config: NotificationConfiguration): NotificationService =
      new NotificationService(config, rawClient)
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

  private def runServer(
      initial: Configuration,
      services: SyncServices,
      metrics: Metrics,
      version: String,
      loadInBackground: Boolean
  ): IO[Unit] = {
    val httpClient = services.httpClient
    val configFile = FileAndSystemPropertyReader.configFile.getAbsoluteFile
    val configDir  = configFile.getParentFile

    for {
      random     <- Random.scalaUtilRandom[IO]
      configRef  <- Ref.of[IO, Configuration](initial)
      syncStatus <- Ref.of[IO, SyncStatus](SyncStatus())
      wake       <- Queue.dropping[IO, Unit](1)
      lastRss    <- Ref.of[IO, Set[Item]](Set.empty)
      syncLock   <- Semaphore[IO](1)
      trigger     = wake.offer(())
      reloader <- ConfigReloader.create(
        configFile,
        configRef,
        httpClient,
        onApplied = _ => syncStatus.update(_.copy(configError = None)) >> metrics.markAlive >> trigger,
        onFailed = err => syncStatus.update(_.copy(configError = Some(err.message)))
      )
      webRoutes <-
        if (!initial.webui.enabled) IO.pure(None)
        else
          AuthService.create(configDir.toPath.resolve("auth.json")).map { auth =>
            Some(
              new WebRoutes(auth, reloader, trigger, syncStatus, metrics, services.notifier, version, initial.webui).routes
            )
          }
      monitoringRoutes = MetricsServer.dynamicRoutes(
        metrics,
        version,
        configRef.get.map(c => (c.sonarrInstances.nonEmpty, c.radarrInstances.nonEmpty)),
        configRef.get.map(_.metricsEnabled),
        configRef.get.map(c => Option.when(c.syncReady)((c.fullSyncInterval * 3).max(MinStaleAfter)))
      )
      _ <- WebServer.resource(initial.webui, configDir, WebServer.app(monitoringRoutes, webRoutes)).use { servers =>
        val backgroundLoad =
          reloader.build(FileAndSystemPropertyReader, ConfigurationUtils.DefaultStartupRetryDelays).attempt.flatMap {
            case Right(loaded) =>
              // A configuration saved from the Web UI meanwhile wins over this (older) startup snapshot
              configRef.modify(current => if (current eq initial) (loaded, true) else (current, false)).flatMap { set =>
                (syncStatus.update(_.copy(configError = None)) >> ConfigReloader.applyLogging(loaded) >>
                  metrics.markAlive >> trigger).whenA(set)
              }
            case Left(err) =>
              val msg = Option(err.getMessage).getOrElse(err.toString)
              syncStatus.update(_.copy(configError = Some(msg))) >>
                IO(logger.error(s"Configuration is incomplete or invalid, sync is paused until it is fixed in the Web UI: $msg"))
          }

        val fullSync: IO[Boolean] = configRef.get.flatMap { c =>
          if (!c.syncReady) IO(logger.debug("Full sync paused: no Sonarr or Radarr instance configured")).as(false)
          else
            (syncStatus.update(_.copy(running = true)) >> syncLock.permit.surround(services.runFull(c, Some(metrics)))).attempt.flatMap { result =>
              IO.realTime.flatMap { now =>
                val (ok, error) = result match {
                  case Right(true)  => (true, None)
                  case Right(false) => (false, Some("Full sync failed, see the logs for details"))
                  case Left(err)    => (false, Some(Option(err.getMessage).getOrElse(err.toString)))
                }
                syncStatus.update(
                  _.copy(
                    running = false,
                    lastSyncAt = Some(now.toMillis),
                    lastSyncOutcome = Some(if (ok) "success" else "failure"),
                    lastError = error
                  )
                ) >> IO.fromEither(result)
              }
            }
        }

        val rssSync: IO[Boolean] = configRef.get.flatMap { c =>
          if (!c.syncReady || c.plexConfiguration.plexWatchlistUrls.isEmpty) IO.pure(false)
          else syncLock.permit.surround(services.runRss(c, lastRss, metrics, onDeferred = trigger))
        }

        for {
          _ <- Health.writePorts(servers.map(s => (if (s.isSecure) "https" else "http") -> s.address.getPort))
          _ <- IO(logger.info("No Plex RSS feeds available, RSS sync disabled")).whenA(
            !loadInBackground && initial.plexConfiguration.plexWatchlistUrls.isEmpty
          )
          _ <- backgroundLoad.start.whenA(loadInBackground)
          _ <- List[IO[Unit]](
            repeat("Plex token ping")(
              configRef.get.flatMap { c =>
                if (c.plexConfiguration.plexTokens.isEmpty) IO.pure(false) else PingTokenSync.run(c, httpClient).as(false)
              },
              IO.pure(24.hours),
              random
            ),
            repeat("Plex full sync")(fullSync, configRef.get.map(_.fullSyncInterval), random, wake = Some(wake)),
            repeat("Plex RSS sync")(rssSync, configRef.get.map(_.refreshInterval), random),
            repeat("Config hot-reload")(reloader.reloadIfChanged.as(false), IO.pure(30.seconds), random)
          ).parSequence_
        } yield ()
      }
    } yield ()
  }

  /** Runs `task` forever with `delay` between runs, refreshing the health marker after each successful cycle.
    * `foreverM` is constant space, and unexpected errors are logged so one bad cycle never kills the loop. An element
    * offered to `wake` ends the current delay early (e.g. "Sync now" in the Web UI, or a newly applied configuration).
    */
  private def repeat(name: String)(
      task: IO[Boolean],
      delay: IO[FiniteDuration],
      random: Random[IO],
      wake: Option[Queue[IO, Unit]] = None
  ): IO[Nothing] = {
    val jitteredDelay = delay.flatMap { d =>
      random.nextLongBounded(math.max(1L, d.toMillis / 5)).map(j => d + j.millis)
    }
    val pause = jitteredDelay.flatMap { d =>
      wake.fold(IO.sleep(d))(q => IO.race(IO.sleep(d), q.take).void)
    }
    (task
      .flatMap(Health.touch.whenA(_))
      .handleErrorWith(err => IO(logger.error(s"$name failed unexpectedly", err))) >> pause).foreverM
  }
}
