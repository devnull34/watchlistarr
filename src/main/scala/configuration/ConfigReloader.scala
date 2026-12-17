package configuration

import cats.effect.std.Semaphore
import cats.effect.{IO, Ref}
import cats.syntax.all._
import http.HttpClient
import org.slf4j.LoggerFactory

import java.io.File
import scala.concurrent.duration.FiniteDuration

/** Why a config change was not applied. `saved` tells whether the new content was written to disk anyway (e.g. Sonarr
  * was unreachable while the YAML itself was fine).
  */
final case class ConfigError(message: String, saved: Boolean)

/** Rebuilds [[Configuration]] from `config.yaml` and swaps it into `configRef` without a restart. Shared by the 30 s file
  * watcher and the Web UI, and serialized so two reloads never probe Sonarr/Radarr concurrently.
  *
  * @param onApplied
  *   called after every successfully applied configuration (e.g. to trigger an immediate sync)
  */
final class ConfigReloader private (
    val configFile: File,
    val configRef: Ref[IO, Configuration],
    lastModRef: Ref[IO, Option[Long]],
    client: HttpClient,
    lock: Semaphore[IO],
    retryDelays: List[FiniteDuration],
    onApplied: Configuration => IO[Unit],
    onFailed: ConfigError => IO[Unit]
) {

  private val logger = LoggerFactory.getLogger(getClass)

  private def lastModified: IO[Option[Long]] =
    IO.blocking(if (configFile.exists()) Some(configFile.lastModified()) else None)

  /** Re-reads `config.yaml` and applies it. On failure the previous configuration is kept. */
  def reloadFromDisk: IO[Either[ConfigError, Configuration]] =
    lock.permit.surround {
      for {
        mod <- lastModified
        _   <- lastModRef.set(mod)
        res <- load
      } yield res
    }

  /** Applies `config.yaml` if it changed on disk since the last load (used by the periodic watcher). */
  def reloadIfChanged: IO[Unit] =
    (lastModified, lastModRef.get).flatMapN { (current, last) =>
      if (current == last) IO.unit
      else
        reloadFromDisk.flatMap {
          case Right(_) => IO(logger.info("Reloaded configuration from config.yaml"))
          case Left(e)  => IO(logger.error(s"Failed to reload config.yaml, keeping previous configuration: ${e.message}"))
        }
    }

  /** Validates and atomically writes `yaml`, then applies it immediately. Invalid YAML is never written. */
  def saveRaw(yaml: String): IO[Either[ConfigError, Configuration]] =
    FileAndSystemPropertyReader.writeRawConfigFile(yaml, configFile).flatMap {
      case Left(err) => IO.pure(Left(ConfigError(err, saved = false)))
      case Right(_) =>
        reloadFromDisk.map(_.left.map(e => e.copy(saved = true))).flatTap {
          case Right(_) => IO(logger.info("Configuration saved from the Web UI and applied"))
          case Left(e)  => IO(logger.warn(s"Configuration saved from the Web UI but not applied: ${e.message}"))
        }
    }

  def saveDocument(doc: ConfigDocument): IO[Either[ConfigError, Configuration]] =
    FileAndSystemPropertyReader.readRawConfigFile(configFile).flatMap { existing =>
      ConfigDocument.toYaml(doc, existing) match {
        case Left(err)  => IO.pure(Left(ConfigError(err, saved = false)))
        case Right(out) => saveRaw(out)
      }
    }

  private def load: IO[Either[ConfigError, Configuration]] =
    IO.blocking(FileAndSystemPropertyReader.readFresh(configFile)).flatMap {
      case Left(err) =>
        val error = ConfigError(s"Unable to read ${configFile.getName}: ${err.getMessage}", saved = true)
        onFailed(error).as(Left(error))
      case Right(reader) =>
        ConfigurationUtils.create(reader, client, retryDelays).attempt.flatMap {
          case Left(err) =>
            val error = ConfigError(Option(err.getMessage).getOrElse(err.toString), saved = true)
            onFailed(error).as(Left(error))
          case Right(config) =>
            configRef.set(config) >> ConfigReloader.applyLogLevel(config.logLevel) >> onApplied(config).as(Right(config))
        }
    }
}

object ConfigReloader {

  /** @param retryDelays
    *   Sonarr/Radarr probing backoff; none by default so a save from the Web UI answers quickly
    */
  def create(
      configFile: File,
      configRef: Ref[IO, Configuration],
      client: HttpClient,
      onApplied: Configuration => IO[Unit] = _ => IO.unit,
      onFailed: ConfigError => IO[Unit] = _ => IO.unit,
      retryDelays: List[FiniteDuration] = Nil
  ): IO[ConfigReloader] =
    for {
      mod  <- IO.blocking(if (configFile.exists()) Some(configFile.lastModified()) else None)
      ref  <- Ref.of[IO, Option[Long]](mod)
      lock <- Semaphore[IO](1)
    } yield new ConfigReloader(configFile, configRef, ref, client, lock, retryDelays, onApplied, onFailed)

  /** Applies `log.level` to the root logger at runtime. The log format is only read at startup. */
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
