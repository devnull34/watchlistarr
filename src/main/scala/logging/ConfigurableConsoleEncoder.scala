package logging

import ch.qos.logback.classic.PatternLayout
import ch.qos.logback.classic.spi.{ILoggingEvent, ThrowableProxyUtil}
import ch.qos.logback.core.encoder.EncoderBase
import io.circe.Json
import io.circe.syntax._
import java.nio.charset.StandardCharsets
import java.time.Instant

class ConfigurableConsoleEncoder extends EncoderBase[ILoggingEvent] {
  @volatile private var patternLayout: PatternLayout = _
  private val isJson: Boolean = sys.props.get("log.format")
    .orElse(sys.env.get("LOG_FORMAT"))
    .exists(_.equalsIgnoreCase("json"))

  override def start(): Unit = {
    if (!isJson) {
      val layout = new PatternLayout()
      layout.setPattern("%d{HH:mm:ss.SSS} [%thread] %-5level %logger{36} - %msg%n")
      layout.setContext(context)
      layout.start()
      patternLayout = layout
    }
    super.start()
  }

  override def encode(event: ILoggingEvent): Array[Byte] = {
    if (isJson) {
      val baseFields: List[(String, Json)] = List(
        "timestamp" -> Instant.ofEpochMilli(event.getTimeStamp).toString.asJson,
        "level"     -> event.getLevel.toString.asJson,
        "thread"    -> event.getThreadName.asJson,
        "logger"    -> event.getLoggerName.asJson,
        "message"   -> event.getFormattedMessage.asJson
      )
      val exceptionField: Option[(String, Json)] =
        Option(event.getThrowableProxy).map { tp =>
          "exception" -> ThrowableProxyUtil.asString(tp).asJson
        }
      val allFields = baseFields ++ exceptionField
      val jsonLine = Json.obj(allFields: _*).noSpaces + "\n"
      jsonLine.getBytes(StandardCharsets.UTF_8)
    } else {
      patternLayout.doLayout(event).getBytes(StandardCharsets.UTF_8)
    }
  }

  override def headerBytes(): Array[Byte] = Array.emptyByteArray

  override def footerBytes(): Array[Byte] = Array.emptyByteArray
}