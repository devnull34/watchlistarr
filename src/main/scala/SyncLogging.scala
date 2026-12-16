import cats.data.EitherT
import cats.effect.IO
import org.slf4j.LoggerFactory

/** Result of processing a single watchlist/library item during a sync. */
sealed trait Outcome
object Outcome {
  case object Done    extends Outcome // added / deleted
  case object Present extends Outcome // already in sync, nothing to do
  case object Skipped extends Outcome // intentionally not acted on (missing id, deleting disabled, ...)
  case object Failed  extends Outcome

  def summary(doneLabel: String, outcomes: Iterable[Outcome]): String = {
    def count(o: Outcome) = outcomes.count(_ == o)
    s"$doneLabel=${count(Done)}, present=${count(Present)}, skipped=${count(Skipped)}, errors=${count(Failed)}"
  }
}

object SyncLogging {

  private val logger = LoggerFactory.getLogger("Sync")

  /** Runs a sync cycle, logging start, finish (with duration + summary) or failure. Never fails itself. */
  def timed(name: String)(cycle: EitherT[IO, Throwable, String]): IO[Unit] =
    for {
      _      <- IO(logger.info(s"$name started"))
      start  <- IO.monotonic
      result <- cycle.value.attempt.map(_.flatten)
      tookMs <- IO.monotonic.map(end => (end - start).toMillis)
      _ <- IO(result match {
        case Right(summary) => logger.info(s"$name finished in ${tookMs}ms: $summary")
        case Left(err)      => logger.warn(s"$name aborted after ${tookMs}ms: $err")
      })
    } yield ()
}
