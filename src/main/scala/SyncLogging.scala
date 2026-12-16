import cats.data.EitherT
import cats.effect.IO
import org.slf4j.LoggerFactory

object SyncLogging {

  private val logger = LoggerFactory.getLogger("Sync")

  /** Runs a sync cycle, logging start, finish (with duration + summary) or failure. Never fails itself.
    *
    * @return
    *   true if the cycle completed, false if it was aborted
    */
  def timed(name: String)(cycle: EitherT[IO, Throwable, String]): IO[Boolean] =
    for {
      _      <- IO(logger.info(s"$name started"))
      start  <- IO.monotonic
      result <- cycle.value.attempt.map(_.flatten)
      tookMs <- IO.monotonic.map(end => (end - start).toMillis)
      _ <- IO(result match {
        case Right(summary) => logger.info(s"$name finished in ${tookMs}ms: $summary")
        case Left(err)      => logger.warn(s"$name aborted after ${tookMs}ms: $err")
      })
    } yield result.isRight
}
