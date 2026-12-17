package configuration

import cats.effect.std.Semaphore
import cats.effect.{IO, Ref}
import cats.syntax.all._
import http.HttpClient
import logging.ConfigurableConsoleEncoder
import org.slf4j.LoggerFactory

import java.io.File
import scala.concurrent.duration._

/** Why a config change was not applied. `saved` tells whether the new content was written to disk anyway (e.g. Sonarr
  * was unreachable while the YAML itself was fine).
  */
final case class ConfigError(message: String, saved: Boolean)

/** Rebuilds [[Configuration]] from `config.yaml` and swaps it into `configRef` without a restart. Shared by the 30 s file
  * watcher, the Web UI and the startup background load, and serialized so two loads never probe Sonarr/Radarr
  * concurrently.
  *
  * The file's mtime is only recorded after a successful reload, so a reload that failed (e.g. Sonarr restarting at the
  * same time) is retried by the watcher with exponential backoff until it succeeds or the file changes again. Instances
  * and Plex RSS feeds whose settings didn't change are reused instead of being probed again.
  *
  * @param onApplied
  * called after every successfully applied configuration (e.g. to trigger an immediate sync)
  */
final class ConfigReloader private (
    val configFile: File,
    val configRef: Ref[IO, Configuration],
    lastModRef: Ref[IO, Option[Long]],
    failureRef: Ref[IO, Option[ConfigReloader.Failure]],
    probeCache: Ref[IO, ConfigurationUtils.ProbeCache],
    client: HttpClient,
    lock: Semaphore[IO],
    retryDelays: List[FiniteDuration],
    backoff: Int => FiniteDuration,
    onApplied: Configuration => IO[Unit],
    onFailed: ConfigError => IO[Unit]
) {

  private val logger = LoggerFactory.getLogger(getClass)

  private def lastModified: IO[Option[Long]] =
    IO.blocking(if (configFile.exists()) Some(configFile.lastModified()) else None)

  /** Builds a configuration from `reader` under the reload lock, sharing the probe cache (startup background load). */
  def build(reader: ConfigurationReader, delays: List[FiniteDuration]): IO[Configuration] =
    lock.permit.surround(ConfigurationUtils.create(reader, client, delays, Some(probeCache)))

  /** Re-reads `config.yaml` and applies it. On failure the previous configuration is kept and a retry is scheduled. */
  def reloadFromDisk: IO[Either[ConfigError, Configuration]] =
    lock.permit.surround {
      for {
        mod <- lastModified
        res <- load
        now <- IO.realTime
        _ <- res match {
          case Right(_) => lastModRef.set(mod) >> failureRef.set(None)
          case Left(_) =>
            failureRef.update { previous =>
              val attempts = previous.filter(_.mod == mod).fold(1)(_.attempts + 1)
              Some(ConfigReloader.Failure(mod, attempts, now.toMillis + backoff(attempts).toMillis))
            }
        }
      } yield res
    }

  /** Applies `config.yaml` if it changed on disk since the last successful load, or retries a failed load once its
    * backoff has elapsed (used by the periodic watcher).
    */
  def reloadIfChanged: IO[Unit] =
    (lastModified, lastModRef.get, failureRef.get, IO.realTime).flatMapN { (current, last, failure, now) =>
      val backingOff = failure.exists(f => f.mod == current && now.toMillis < f.retryAt)
      if (current == last || backingOff) IO.unit
      else
        reloadFromDisk.flatMap {
          case Right(_) => IO(logger.info("Reloaded configuration from config.yaml"))
          case Left(e) =>
            failureRef.get.flatMap { f =>
              val retry = f.fold("")(x => s", retrying in ${backoff(x.attempts).toSeconds}s")
              IO(logger.error(s"Failed to reload config.yaml, keeping previous configuration$retry: ${e.message}"))
            }
        }
    }

  /** Validates and atomically writes `yaml`, then applies it immediately. Invalid YAML is never written. */
  def saveRaw(yaml: String): IO[Either[ConfigError, Configuration]] =
    FileAndSystemPropertyReader.writeRawConfigFile(yaml, configFile).flatMap {
      case Left(err) => IO.pure(Left(ConfigError(err, saved = false)))
      case Right(_) =>
        reloadFromDisk.map(_.left.map(e => e.copy(saved = true))).flatTap {
          case Right(_) => IO(logger.info("Configuration saved from the Web UI and applied"))
          case Left(e) => IO(logger.warn(s"Configuration saved from the Web UI but not applied: ${e.message}"))
        }
    }

  def saveDocument(doc: ConfigDocument): IO[Either[ConfigError, Configuration]] =
    FileAndSystemPropertyReader.readRawConfigFile(configFile).flatMap { existing =>
      ConfigDocument.toYaml(doc, existing) match {
        case Left(err) => IO.pure(Left(ConfigError(err, saved = false)))
        case Right(out) => saveRaw(out)
      }
    }

  private def load: IO[Either[ConfigError, Configuration]] =
    IO.blocking(FileAndSystemPropertyReader.readFresh(configFile)).flatMap {
      case Left(err) =>
        val error = ConfigError(s"Unable to read ${configFile.getName}: ${err.getMessage}", saved = true)
        onFailed(error).as(Left(error))
      case Right(reader) =>
        ConfigurationUtils.create(reader, client, retryDelays, Some(probeCache)).attempt.flatMap {
          case Left(err) =>
            val error = ConfigError(Option(err.getMessage).getOrElse(err.toString), saved = true)
            onFailed(error).as(Left(error))
          case Right(config) =>
            configRef.set(config) >> ConfigReloader.applyLogging(config) >> onApplied(config).as(Right(config))
        }
    }
}

object ConfigReloader {

  /** A failed load of the file version `mod`, retried after `retryAt` (epoch millis). */
  private final case class Failure(mod: Option[Long], attempts: Int, retryAt: Long)

  /** 30 s, 1 min, 2 min, ... capped at 10 min. */
  val DefaultBackoff: Int => FiniteDuration =
    attempts => (30.seconds * math.pow(2, (attempts - 1).min(5).toDouble).toLong).min(10.minutes)

  /** @param retryDelays
    * Sonarr/Radarr probing backoff within one load; none by default so a save from the Web UI answers quickly
    * @param backoff
    * delay before the watcher retries a failed load, by number of consecutive failures
    */
  def create(
      configFile: File,
      configRef: Ref[IO, Configuration],
      client: HttpClient,
      onApplied: Configuration => IO[Unit] = _ => IO.unit,
      onFailed: ConfigError => IO[Unit] = _ => IO.unit,
      retryDelays: List[FiniteDuration] = Nil,
      backoff: Int => FiniteDuration = DefaultBackoff
  ): IO[ConfigReloader] =
    for {
      mod <- IO.blocking(if (configFile.exists()) Some(configFile.lastModified()) else None)
      ref <- Ref.of[IO, Option[Long]](mod)
      failure <- Ref.of[IO, Option[Failure]](None)
      cache <- Ref.of[IO, ConfigurationUtils.ProbeCache](ConfigurationUtils.ProbeCache())
      lock <- Semaphore[IO](1)
    } yield new ConfigReloader(configFile, configRef, ref, failure, cache, client, lock, retryDelays, backoff, onApplied, onFailed)

  /** Applies `log.level` and `log.format` from the configuration at runtime. */
  def applyLogging(config: Configuration): IO[Unit] =
    applyLogLevel(config.logLevel) >> IO(ConfigurableConsoleEncoder.setFormat(config.logFormat))

  /** Applies `log.level` to the root logger at runtime. */
  def applyLogLevel(level: Option[String]): IO[Unit] =
    IO {
      (LoggerFactory.getILoggerFactory, level) match {
        case (ctx: ch.qos.logback.classic.LoggerContext, Some(l)) =>
          val root = ctx.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME)
          val next = ch.qos.logback.classic.Level.toLevel(l, root.getLevel)
          if (next != root.getLevel) root.setLevel(next)
        case _ => ()
      }
    }
}