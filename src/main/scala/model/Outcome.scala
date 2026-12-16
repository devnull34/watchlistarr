package model

/** Result of processing a single watchlist item during a sync. */
sealed trait Outcome

object Outcome {
  case object Done    extends Outcome // added to Sonarr/Radarr
  case object Present extends Outcome // already in Sonarr/Radarr, nothing to do
  case object Skipped extends Outcome // intentionally not acted on (missing id, app not configured, ...)
  case object Failed  extends Outcome

  def summary(doneLabel: String, outcomes: Iterable[Outcome]): String = {
    def count(o: Outcome) = outcomes.count(_ == o)
    s"$doneLabel=${count(Done)}, present=${count(Present)}, skipped=${count(Skipped)}, errors=${count(Failed)}"
  }
}
