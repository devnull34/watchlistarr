package logging

import ch.qos.logback.classic.PatternLayout
import ch.qos.logback.classic.spi.{ILoggingEvent, ThrowableProxyUtil}
import ch.qos.logback.core.encoder.EncoderBase
import io.circe.Json
import io.circe.syntax._
import java.nio.charset.StandardCharsets
import java.time.Instant

/** `log.format` = `json` or plain text. Every line is passed through [[LogSanitizer]]. Read from `-Dlog.format` / `LOG_FORMAT` at startup and from the configuration
  * (`log.format` in config.yaml) whenever it is (re)loaded, see [[ConfigurableConsoleEncoder.setFormat]].
  */
object ConfigurableConsoleEncoder {
  private val startupJson: Boolean =
    sys.props.get("log.format").orElse(sys.env.get("LOG_FORMAT")).exists(_.equalsIgnoreCase("json"))

  @volatile private var json: Boolean = startupJson

  def isJson: Boolean = json

  /** Switches every console encoder to the given format; `None` restores the startup default. */
  def setFormat(format: Option[String]): Unit =
    json = format.map(_.trim.equalsIgnoreCase("json")).getOrElse(startupJson)
}

class ConfigurableConsoleEncoder extends EncoderBase[ILoggingEvent] {
  @volatile private var patternLayout: PatternLayout = _

  override def start(): Unit = {
    {
      val layout = new PatternLayout()
      layout.setPattern("%d{HH:mm:ss.SSS} [%thread] %-5level %logger{36} - %msg%n")
      layout.setContext(context)
      layout.start()
      patternLayout = layout
    }
    super.start()
  }

  override def encode(event: ILoggingEvent): Array[Byte] = {
    if (ConfigurableConsoleEncoder.isJson) {
      val baseFields: List[(String, Json)] = List(
        "timestamp" -> Instant.ofEpochMilli(event.getTimeStamp).toString.asJson,
        "level"     -> event.getLevel.toString.asJson,
        "thread"    -> event.getThreadName.asJson,
        "logger"    -> event.getLoggerName.asJson,
        "message"   -> LogSanitizer(event.getFormattedMessage).asJson
      )
      val exceptionField: Option[(String, Json)] =
        Option(event.getThrowableProxy).map { tp =>
          "exception" -> LogSanitizer(ThrowableProxyUtil.asString(tp)).asJson
        }
      val allFields = baseFields ++ exceptionField
      val jsonLine = Json.obj(allFields: _*).noSpaces + "\n"
      jsonLine.getBytes(StandardCharsets.UTF_8)
    } else {
      LogSanitizer(patternLayout.doLayout(event)).getBytes(StandardCharsets.UTF_8)
    }
  }

  override def headerBytes(): Array[Byte] = Array.emptyByteArray

  override def footerBytes(): Array[Byte] = Array.emptyByteArray
}