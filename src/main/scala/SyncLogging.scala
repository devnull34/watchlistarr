import cats.data.EitherT
import cats.effect.IO
import cats.syntax.all._
import org.slf4j.LoggerFactory

object SyncLogging {

  private val logger = LoggerFactory.getLogger("Sync")

  /** Runs a sync cycle, logging start, finish (with duration + summary) or failure. Never fails itself.
    *
    * @param onFailure
    *   invoked with the cause when the cycle is aborted (e.g. to send a notification); its own errors are ignored
    *
    * @return
    *   true if the cycle completed, false if it was aborted
    */
  def timed(name: String, onFailure: Throwable => IO[Unit] = _ => IO.unit)(
      cycle: EitherT[IO, Throwable, String]
  ): IO[Boolean] =
    for {
      _      <- IO(logger.info(s"$name started"))
      start  <- IO.monotonic
      result <- cycle.value.attempt.map(_.flatten)
      tookMs <- IO.monotonic.map(end => (end - start).toMillis)
      _ <- IO(result match {
        case Right(summary) => logger.info(s"$name finished in ${tookMs}ms: $summary")
        case Left(err)      => logger.warn(s"$name aborted after ${tookMs}ms: $err")
      })
      _ <- result.left.toOption.traverse_(err => onFailure(err).handleError(_ => ()))
    } yield result.isRight
}
