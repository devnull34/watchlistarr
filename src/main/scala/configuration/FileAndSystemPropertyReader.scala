package configuration

import org.slf4j.LoggerFactory
import org.yaml.snakeyaml.Yaml

import java.io.{File, FileInputStream}
import java.nio.file.{Files, Paths, StandardCopyOption}
import java.util
import scala.jdk.CollectionConverters.{ListHasAsScala, MapHasAsScala}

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

  // Flattens YAML structure into a Map[String, String]
  private def flattenYaml(yaml: Map[String, _]): Map[String, String] = yaml.flatMap {
    case (k, v: util.ArrayList[_]) =>
      List((k, v.asScala.mkString(",")))

    case (k, v: String) =>
      List((k, v))

    case (k, v: Integer) =>
      List((k, v.toString))

    case (k, v: java.lang.Boolean) =>
      List((k, v.toString))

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