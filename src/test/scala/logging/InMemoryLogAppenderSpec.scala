package logging

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import ch.qos.logback.classic.LoggerContext

import scala.io.Source

class InMemoryLogAppenderSpec extends AnyFlatSpec with Matchers {

  private val loggerName = "logging.InMemoryLogAppenderSpec.probe"

  private def mine(entries: List[LogEntry]) = entries.filter(_.logger == loggerName)

  "logback.xml" should "register the in-memory appender on the root logger" in {
    val xml = Source.fromResource("logback.xml").mkString
    xml should include("""<appender name="MEMORY" class="logging.InMemoryLogAppender"/>""")
    xml should include("""<appender-ref ref="MEMORY"/>""")
  }

  /** Uses a private logback context: under sbt the global SLF4J factory may still be initializing (parallel suites) or
    * load logback.xml through another class loader.
    */
  "InMemoryLogAppender" should "capture events logged through logback" in {
    val context  = new LoggerContext()
    val appender = new InMemoryLogAppender
    appender.setContext(context)
    appender.start()
    val logger = context.getLogger(loggerName)
    logger.addAppender(appender)
    logger.info("hello {}", "world")
    logger.warn("careful", new IllegalStateException("bad state"))

    val entries = mine(InMemoryLogAppender.recent())
    entries.map(_.message) should contain("hello world")
    entries.map(_.message) should contain("careful - java.lang.IllegalStateException: bad state")
    entries.map(_.level) should contain allOf ("INFO", "WARN")
  }

  it should "filter by sinceId and minimum level" in {
    InMemoryLogAppender.record(1L, "INFO", loggerName, "first")
    val since = InMemoryLogAppender.recent().last.id
    InMemoryLogAppender.record(2L, "DEBUG", loggerName, "second")
    InMemoryLogAppender.record(3L, "ERROR", loggerName, "third")

    mine(InMemoryLogAppender.recent(sinceId = Some(since))).map(_.message) shouldBe List("second", "third")
    mine(InMemoryLogAppender.recent(sinceId = Some(since), level = Some("warn"))).map(_.message) shouldBe List("third")
  }

  it should "keep only the latest entries with increasing ids" in {
    (1 to InMemoryLogAppender.Capacity + 100).foreach(i => InMemoryLogAppender.record(i.toLong, "INFO", loggerName, s"m$i"))
    val entries = InMemoryLogAppender.recent()
    entries.size shouldBe InMemoryLogAppender.Capacity
    entries.map(_.id) shouldBe entries.map(_.id).sorted
    entries.map(_.message) should contain(s"m${InMemoryLogAppender.Capacity + 100}")
    entries.map(_.message) should not contain "m1"
  }
}
