package configuration

import cats.effect.IO
import org.slf4j.LoggerFactory
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.error.MarkedYAMLException

import java.io.{File, FileInputStream}
import java.nio.charset.StandardCharsets
import java.nio.file.{AtomicMoveNotSupportedException, Files, Paths, StandardCopyOption}
import java.util
import scala.jdk.CollectionConverters.{ListHasAsScala, MapHasAsScala}
import scala.util.{Try, Using}

/** A reader backed by `config.yaml` that can tell which keys come from the file itself (as opposed to the system
  * property / environment variable fallback).
  */
trait FileBackedReader extends ConfigurationReader {
  def fileKeys: Set[String]
}

object FileAndSystemPropertyReader extends FileBackedReader {

  private val logger = LoggerFactory.getLogger(getClass)

  // Returns the config file, using system property or default path
  def configFile: File =
    new File(SystemPropertyReader.getConfigOption("configPath").getOrElse("config/config.yaml"))

  /** Reads and parses `file` fresh. A missing file reads system properties / environment variables only. Parse errors
    * never contain the file's content (see [[yamlError]]).
    */
  def readFresh(file: File = configFile): Either[Throwable, ConfigurationReader] = {
    val yaml = new Yaml()

    if (!file.exists()) {
      Right(SystemPropertyReader)
    } else {
      Try(Using.resource(new FileInputStream(file))(yaml.load[Object](_))).toEither.left.map(e => new IllegalArgumentException(yamlError(e))).flatMap {
        case null                    => Right(new FreshYamlReader(Map.empty)) // Empty YAML file, treat as empty config
        case loaded: util.Map[_, _] => Right(new FreshYamlReader(flattenYaml(loaded.asScala.map { case (k, v) => k.toString -> (v: Any) }.toMap)))
        case _                       => Left(new IllegalArgumentException("YAML root is not a map"))
      }
    }
  }

  /** Startup snapshot of `config.yaml` (created from `config-template.yaml` when missing), read by [[getConfigOption]]. */
  private lazy val data: Map[String, String] = {
    val yaml = new Yaml()
    val file = configFile

    try {
      // Ensure parent config folder exists
      val parentDir = file.getParentFile
      if (!parentDir.exists()) parentDir.mkdirs()

      if (!file.exists()) {
        val resourceStream = getClass.getClassLoader.getResourceAsStream("config-template.yaml")
        if (resourceStream != null) {
          try {
            Files.copy(resourceStream, Paths.get(file.toURI), StandardCopyOption.REPLACE_EXISTING)
            logger.info(s"Created config file in ${file.getPath}")
          } finally
            resourceStream.close()
        } else {
          logger.debug("config-template.yaml resource not found")
        }
      }

      if (file.exists()) {
        val result = Using.resource(new FileInputStream(file))(yaml.load[util.Map[String, Object]](_))
        if (result == null) Map.empty[String, String]
        else flattenYaml(Map.from(result.asScala))
      } else {
        Map.empty[String, String]
      }
    } catch {
      case e: Exception =>
        logger.debug(s"Failed to read from config.yaml: ${yamlError(e)}")
        Map.empty[String, String]
    }
  }

  /** The startup snapshot of `config.yaml`, then system properties / environment variables. */
  override def getConfigOption(key: String): Option[String] =
    if (data.contains(key))
      data.get(key)
    else
      SystemPropertyReader.getConfigOption(key)

  override def fileKeys: Set[String] = data.keySet

  /** Top-level keys that must hold a list of maps (one map per instance). */
  private val InstanceListKeys =
    List(Keys.sonarrInstancesPrefix, Keys.radarrInstancesPrefix, Keys.jellyfinInstances, Keys.embyInstances)

  /** Raw contents of the config file, or an empty string when it does not exist. */
  def readRawConfigFile(file: File = configFile): IO[String] =
    IO.blocking {
      if (file.exists()) new String(Files.readAllBytes(file.toPath), StandardCharsets.UTF_8) else ""
    }

  /** Validates `yaml` (must parse, have a map root and well-formed instance lists) and then atomically replaces the
    * config file: the content is written to a temp file in the same folder and moved over the original. Returns a
    * human-readable error instead of failing when validation or writing fails.
    */
  def writeRawConfigFile(yaml: String, file: File = configFile): IO[Either[String, Unit]] =
    IO(validateYaml(yaml)).flatMap {
      case Left(err) => IO.pure(Left(err))
      case Right(_) =>
        IO.blocking(atomicWrite(file, yaml)).attempt.map(_.left.map(e => s"Unable to write ${file.getPath}: ${e.getMessage}"))
    }

  /** Parses `yaml` and checks its structure, returning the flattened key/values on success. */
  def validateYaml(yaml: String): Either[String, Map[String, String]] =
    Try(new Yaml().load[Object](yaml)).toEither.left.map(e => s"Invalid YAML: ${yamlError(e)}").flatMap {
      case null => Right(Map.empty[String, String])
      case root: util.Map[_, _] =>
        val map = root.asScala.map { case (k, v) => k.toString -> (v: Any) }.toMap
        InstanceListKeys.collectFirst {
          case key if map.get(key).exists(v => v != null && !isListOfMaps(v)) => s"'$key' must be a list of maps"
        }.toLeft(flattenYaml(map))
      case _ => Left("YAML root must be a map")
    }

  /** A YAML parse error without the source excerpt SnakeYAML adds to its messages: the offending line may hold an API
    * key or password, and these messages end up in the logs, the Web UI status and HTTP responses.
    */
  private[configuration] def yamlError(e: Throwable): String = e match {
    case m: MarkedYAMLException =>
      val problem = Option(m.getProblem).orElse(Option(m.getContext)).getOrElse("syntax error")
      Option(m.getProblemMark).orElse(Option(m.getContextMark)).fold(problem) { mark =>
        s"$problem (line ${mark.getLine + 1}, column ${mark.getColumn + 1})"
      }
    case other => Option(other.getMessage).map(_.linesIterator.take(1).mkString).filter(_.nonEmpty).getOrElse(other.getClass.getSimpleName)
  }

  private def isListOfMaps(value: Any): Boolean = value match {
    case list: util.List[_] => list.asScala.forall(_.isInstanceOf[util.Map[_, _]])
    case _                  => false
  }

  private def atomicWrite(file: File, content: String): Unit = {
    val target = file.getAbsoluteFile.toPath
    Option(target.getParent).foreach(Files.createDirectories(_))
    val temp = Files.createTempFile(target.getParent, ".config-", ".yaml.tmp")
    try {
      Files.write(temp, content.getBytes(StandardCharsets.UTF_8))
      try Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
      catch { case _: AtomicMoveNotSupportedException => Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING) }
      logger.info(s"Wrote ${file.getPath}")
    } finally {
      Files.deleteIfExists(temp)
      ()
    }
  }

  /** Flattens YAML into dotted keys. Lists of scalars become comma-separated values; lists of maps (instance lists)
    * become indexed keys, e.g. `sonarrInstances.0.baseUrl`.
    */
  private def flattenYaml(yaml: Map[String, _]): Map[String, String] = yaml.flatMap {
    case (k, v: util.List[_]) if !v.isEmpty && v.asScala.forall(_.isInstanceOf[util.Map[_, _]]) =>
      v.asScala.toList.zipWithIndex.flatMap { case (entry, i) =>
        flattenYaml(Map(s"$k.$i" -> entry))
      }

    case (k, v: util.List[_]) =>
      List((k, v.asScala.mkString(",")))

    case (k, v: String) =>
      List((k, v))

    case (k, v: Integer) =>
      List((k, v.toString))

    case (k, v: java.lang.Long) =>
      List((k, v.toString))

    case (k, v: java.math.BigInteger) =>
      List((k, v.toString))

    case (k, v: java.lang.Double) =>
      // 1.0 -> "1", so whole numbers written with a decimal point still parse as integers
      val d = v.doubleValue
      List((k, if (d.isWhole && math.abs(d) < 1e15) d.toLong.toString else v.toString))

    case (k, v: java.lang.Boolean) =>
      List((k, v.toString))

    case (_, null) =>
      Nil

    case (k, v: util.Map[_, _]) =>
      flattenYaml(v.asScala.map { case (innerK, innerV) => innerK.toString -> innerV }.toMap).map {
        case (innerK, innerV) => (s"$k.$innerK", innerV)
      }.toList

    case (k, v) =>
      logger.warn(s"Unhandled config pair of type: ${k.getClass} -> ${v.getClass}")
      List((k, v.toString))
  }

  // Reader for freshly parsed YAML map, falling back to SystemPropertyReader
  private class FreshYamlReader(flat: Map[String, String]) extends FileBackedReader {
    override def getConfigOption(key: String): Option[String] =
      flat.get(key).orElse(SystemPropertyReader.getConfigOption(key))
    override def fileKeys: Set[String] = flat.keySet
  }
}