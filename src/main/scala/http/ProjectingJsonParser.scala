package http

import io.circe.{Json, JsonNumber, JsonObject}
import io.circe.jawn.CirceSupportParser
import org.typelevel.jawn.{FContext, Facade, Parser}

import java.nio.ByteBuffer
import scala.collection.mutable
import scala.util.Try

/** Parses JSON while keeping only object fields named in `keep`, at every depth.
  *
  * Used for Sonarr/Radarr library downloads: `/api/v3/series` carries seasons, images, statistics and alternate titles
  * per entry (tens of KB each), but matching only needs a handful of scalar fields. Values under dropped keys are never
  * materialized as nested trees, so a large library is parsed with a small, constant overhead per entry instead of a
  * full circe AST.
  */
object ProjectingJsonParser {

  def parse(bytes: Array[Byte], keep: Set[String]): Try[Json] =
    Parser.parseFromByteBuffer(ByteBuffer.wrap(bytes))(new ProjectingFacade(keep))

  /** Plain (unfiltered) parse of a byte array into circe's AST. */
  def parseAll(bytes: Array[Byte]): Try[Json] =
    Parser.parseFromByteBuffer(ByteBuffer.wrap(bytes))(CirceSupportParser.facade)

  /** A facade instance is stateful (it tracks which nested values are being discarded): one per parse. */
  private final class ProjectingFacade(keep: Set[String]) extends Facade.NoIndexFacade[Json] {

    /** Open containers, innermost first. */
    private var stack: List[Ctx] = Nil

    /** True when the value being parsed now will be thrown away. */
    private def discarding: Boolean = stack match {
      case Nil       => false
      case head :: _ => head.discard || head.discardNext
    }

    private abstract class Ctx(val discard: Boolean) extends FContext.NoIndexFContext[Json] {
      var discardNext = false
      def finishValue: Json
      final def finish(): Json = {
        stack = stack.tail
        if (discard) Json.Null else finishValue
      }
    }

    private def push(ctx: Ctx): Ctx = { stack = ctx :: stack; ctx }

    def singleContext(): FContext[Json] = push(new Ctx(discard = false) {
      private var value: Json = Json.Null
      def add(s: CharSequence): Unit = value = Json.fromString(s.toString)
      def add(v: Json): Unit        = value = v
      def finishValue: Json         = value
      def isObj: Boolean            = false
    })

    def arrayContext(): FContext[Json] = push(new Ctx(discarding) {
      private val values = if (discard) null else Vector.newBuilder[Json]
      def add(s: CharSequence): Unit = if (!discard) values += Json.fromString(s.toString)
      def add(v: Json): Unit        = if (!discard) values += v
      def finishValue: Json         = Json.fromValues(values.result())
      def isObj: Boolean            = false
    })

    def objectContext(): FContext[Json] = push(new Ctx(discarding) {
      private var key: String = _
      private val fields      = if (discard) null else mutable.LinkedHashMap.empty[String, Json]
      def add(s: CharSequence): Unit =
        if (key == null) {
          key = s.toString
          discardNext = discard || !keep.contains(key)
        } else addValue(Json.fromString(s.toString))
      def add(v: Json): Unit = addValue(v)
      private def addValue(v: Json): Unit = {
        if (!discardNext) fields.update(key, v)
        key = null
        discardNext = false
      }
      def finishValue: Json = Json.fromJsonObject(JsonObject.fromIterable(fields))
      def isObj: Boolean    = true
    })

    def jnull: Json  = Json.Null
    def jfalse: Json = Json.False
    def jtrue: Json  = Json.True

    def jnum(s: CharSequence, decIndex: Int, expIndex: Int): Json =
      if (discarding) Json.Null
      else
        JsonNumber.fromString(s.toString).fold(Json.fromString(s.toString))(Json.fromJsonNumber)

    def jstring(s: CharSequence): Json = if (discarding) Json.Null else Json.fromString(s.toString)
  }
}
