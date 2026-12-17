package logging

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.AppenderBase

/** One captured log line. `id` increases monotonically so clients can poll with `sinceId`. */
final case class LogEntry(id: Long, timestamp: Long, level: String, logger: String, message: String)

/** Logback appender that keeps the latest [[InMemoryLogAppender.Capacity]] log entries in memory for the Web UI.
  * Messages are passed through [[LogSanitizer]].
  *
  * Logback instantiates the appender from `logback.xml`; entries are stored in the companion object so they can be
  * read without a reference to the appender instance.
  */
class InMemoryLogAppender extends AppenderBase[ILoggingEvent] {
  override protected def append(event: ILoggingEvent): Unit = InMemoryLogAppender.add(event)
}

object InMemoryLogAppender {

  val Capacity = 500

  /** Fixed-size ring buffer. Ids are consecutive, so the slot of an id is found arithmetically and `recent(sinceId)`
    * copies only the newer entries. The parsed [[Level]] is stored next to each entry.
    */
  private val entries = new Array[LogEntry](Capacity)
  private val levels = new Array[Level](Capacity)
  private var lastId = 0L // id of the newest entry; entries hold ids (lastId - count, lastId]
  private var count = 0
  private val lock = new Object

  private[logging] def add(event: ILoggingEvent): Unit =
    record(event.getTimeStamp, event.getLevel, event.getLoggerName, render(event))

  /** Appends an entry, overwriting the oldest one once [[Capacity]] is reached. */
  private[logging] def record(timestamp: Long, level: String, logger: String, message: String): Unit =
    record(timestamp, Level.toLevel(level, Level.DEBUG), logger, message)

  private def record(timestamp: Long, level: Level, logger: String, message: String): Unit =
    lock.synchronized {
      lastId += 1
      val slot = (lastId % Capacity).toInt
      entries(slot) = LogEntry(lastId, timestamp, level.toString, logger, message)
      levels(slot) = level
      if (count < Capacity) count += 1
    }

  /** Buffered entries, oldest first.
    *
    * @param sinceId
    * only entries with a greater id (for incremental polling)
    * @param level
    * minimum level (e.g. `WARN` returns WARN and ERROR); unknown names are treated as DEBUG
    */
  def recent(sinceId: Option[Long] = None, level: Option[String] = None): List[LogEntry] = {
    val minimum = level.map(Level.toLevel(_, Level.DEBUG))
    lock.synchronized {
      val first = math.max(lastId - count + 1, sinceId.fold(Long.MinValue)(_ + 1))
      val out = List.newBuilder[LogEntry]
      var id = first
      while (id <= lastId) {
        val slot = (id % Capacity).toInt
        if (minimum.forall(levels(slot).isGreaterOrEqual(_))) out += entries(slot)
        id += 1
      }
      out.result()
    }
  }

  private[logging] def clear(): Unit = lock.synchronized {
    java.util.Arrays.fill(entries.asInstanceOf[Array[AnyRef]], null)
    java.util.Arrays.fill(levels.asInstanceOf[Array[AnyRef]], null)
    count = 0
  }

  /** The message (plus the exception summary), passed through [[LogSanitizer]]. */
  private[logging] def render(event: ILoggingEvent): String =
    LogSanitizer(Option(event.getThrowableProxy).fold(event.getFormattedMessage) { t =>
      s"${event.getFormattedMessage} - ${t.getClassName}: ${t.getMessage}"
    })
}