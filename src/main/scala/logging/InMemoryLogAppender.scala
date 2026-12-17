package logging

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.AppenderBase

import java.util.concurrent.atomic.AtomicLong
import scala.collection.mutable

/** One captured log line. `id` increases monotonically so clients can poll with `sinceId`. */
final case class LogEntry(id: Long, timestamp: Long, level: String, logger: String, message: String)

/** Logback appender that keeps the latest [[InMemoryLogAppender.Capacity]] log entries in memory for the Web UI.
  *
  * Logback instantiates the appender from `logback.xml`; entries are stored in the companion object so they can be
  * read without a reference to the appender instance.
  */
class InMemoryLogAppender extends AppenderBase[ILoggingEvent] {
  override protected def append(event: ILoggingEvent): Unit = InMemoryLogAppender.add(event)
}

object InMemoryLogAppender {

  val Capacity = 500

  private val nextId = new AtomicLong(0L)
  private val buffer = mutable.Queue.empty[LogEntry]

  private[logging] def add(event: ILoggingEvent): Unit =
    record(event.getTimeStamp, event.getLevel.toString, event.getLoggerName, render(event))

  /** Appends an entry, evicting the oldest one once [[Capacity]] is reached. */
  private[logging] def record(timestamp: Long, level: String, logger: String, message: String): Unit =
    buffer.synchronized {
      buffer.enqueue(LogEntry(nextId.incrementAndGet(), timestamp, level, logger, message))
      while (buffer.size > Capacity) buffer.dequeue()
    }

  /** Buffered entries, oldest first.
    *
    * @param sinceId
    *   only entries with a greater id (for incremental polling)
    * @param level
    *   minimum level (e.g. `WARN` returns WARN and ERROR); unknown names are treated as DEBUG
    */
  def recent(sinceId: Option[Long] = None, level: Option[String] = None): List[LogEntry] = {
    val minimum = level.map(Level.toLevel(_, Level.DEBUG))
    val entries = buffer.synchronized(buffer.toList)
    entries.filter { e =>
      sinceId.forall(e.id > _) && minimum.forall(Level.toLevel(e.level, Level.DEBUG).isGreaterOrEqual(_))
    }
  }

  private[logging] def clear(): Unit = buffer.synchronized(buffer.clear())

  private def render(event: ILoggingEvent): String =
    Option(event.getThrowableProxy).fold(event.getFormattedMessage) { t =>
      s"${event.getFormattedMessage} - ${t.getClassName}: ${t.getMessage}"
    }
}
