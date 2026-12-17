package configuration

import cats.effect.IO
import org.slf4j.LoggerFactory
import org.yaml.snakeyaml.Yaml

import java.io.{File, FileInputStream}
import java.nio.charset.StandardCharsets
import java.nio.file.{AtomicMoveNotSupportedException, Files, Paths, StandardCopyOption}
import java.util
import scala.jdk.CollectionConverters.{ListHasAsScala, MapHasAsScala}
import scala.util.Try

object FileAndSystemPropertyReader extends ConfigurationReader {

  private val logger = LoggerFactory.getLogger(getClass)

  // Returns the config file, using system property or default path
  def configFile: File =
    new File(SystemPropertyReader.getConfigOption("configPath").getOrElse("config/config.yaml"))

  // Returns the last modified time of the config file, if it exists
  def lastModifiedMillis: Option[Long] =
    if (configFile.exists()) Some(configFile.lastModified()) else None

  // Reads and parses configFile fresh, returning a ConfigurationReader or error
  def readFresh(): Either[Throwable, ConfigurationReader] = {
    val yaml = new Yaml()
    val file = configFile

    if (!file.exists()) {
      Right(SystemPropertyReader)
    } else {
      try {
        val inputStream = new FileInputStream(file)
        try {
          val loaded = yaml.load[util.Map[String, Object]](inputStream)
          if (loaded == null) {
            // Empty YAML file, treat as empty config
            Right(new FreshYamlReader(Map.empty))
          } else if (!loaded.isInstanceOf[util.Map[_, _]]) {
            Left(new IllegalArgumentException("YAML root is not a map"))
          } else {
            val flat = flattenYaml(Map.from(loaded.asScala))
            Right(new FreshYamlReader(flat))
          }
        } finally {
          inputStream.close()
        }
      } catch {
        case ex: Exception =>
          Left(ex)
      }
    }
  }

  // Initial snapshot, for backwards compatibility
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
        val inputStream = new FileInputStream(file)
        val result = yaml.load[util.Map[String, Object]](inputStream)
        inputStream.close()
        if (result == null) Map.empty[String, String]
        else flattenYaml(Map.from(result.asScala))
      } else {
        Map.empty[String, String]
      }
    } catch {
      case e: Exception =>
        logger.debug(s"Failed to read from config.yaml: ${e.getMessage}")
        Map.empty[String, String]
    }
  }

  // Backwards-compatible: reads from initial snapshot, then system properties
  override def getConfigOption(key: String): Option[String] =
    if (data.contains(key))
      data.get(key)
    else
      SystemPropertyReader.getConfigOption(key)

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
  private[configuration] def validateYaml(yaml: String): Either[String, Map[String, String]] =
    Try(new Yaml().load[Object](yaml)).toEither.left.map(e => s"Invalid YAML: ${e.getMessage}").flatMap {
      case null => Right(Map.empty[String, String])
      case root: util.Map[_, _] =>
        val map = root.asScala.map { case (k, v) => k.toString -> (v: Any) }.toMap
        InstanceListKeys.collectFirst {
          case key if map.get(key).exists(v => v != null && !isListOfMaps(v)) => s"'$key' must be a list of maps"
        }.toLeft(flattenYaml(map))
      case _ => Left("YAML root must be a map")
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
  private class FreshYamlReader(flat: Map[String, String]) extends ConfigurationReader {
    override def getConfigOption(key: String): Option[String] =
      flat.get(key).orElse(SystemPropertyReader.getConfigOption(key))
  }
}