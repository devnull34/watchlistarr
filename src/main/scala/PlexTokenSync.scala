import cats.data.EitherT
import cats.effect.{IO, Ref}
import cats.syntax.all._
import configuration.Configuration
import http.HttpClient
import model.{Item, Outcome}
import org.slf4j.LoggerFactory
import plex.PlexUtils
import radarr.RadarrUtils
import sonarr.SonarrUtils

object PlexTokenSync extends PlexUtils with SonarrUtils with RadarrUtils {

  private val logger = LoggerFactory.getLogger(getClass)

  /** Full sync: own watchlists (per token), friends' watchlists and RSS feeds. Returns true if the cycle completed. */
  def runFull(config: Configuration, client: HttpClient, metrics: Option[Metrics] = None): IO[Boolean] = {
    val plex = config.plexConfiguration

    def execute: IO[Boolean] = {
      val cycle = for {
        self <- EitherT.liftF[IO, Throwable, Set[Item]](getSelfWatchlist(plex, client))
        friends <- EitherT.liftF[IO, Throwable, Set[Item]](
          if (plex.skipFriendSync) IO.pure(Set.empty[Item]) else getOthersWatchlist(plex, client)
        )
        rss     <- EitherT.liftF[IO, Throwable, Set[Item]](fetchRssWatchlists(client)(plex))
        summary <- sync(config, client, metrics)(self ++ friends ++ rss)
      } yield s"self=${self.size}, friends=${friends.size}, rss=${rss.size}, $summary"

      SyncLogging.timed("Plex full sync")(cycle).flatTap(ok => metrics.traverse_(_.recordCycle("full", ok)))
    }

    for {
      valid <- if (metrics.isDefined) checkTokens(client)(plex) else IO.pure(true)
      _     <- metrics.traverse_(_.setPlexTokenValid(valid))
      ok <-
        if (!valid)
          IO(logger.error("Skipping Plex full sync because all configured Plex tokens failed authentication")) >>
            metrics.traverse_(_.incError("plex")) >>
            metrics.traverse_(_.recordCycle("full", success = false)).as(false)
        else execute
    } yield ok
  }

  /** RSS sync. Skips the (expensive) Sonarr/Radarr library download when the RSS items are empty or unchanged since
    * the last completed RSS sync, tracked in `previous`. Returns true unless the cycle was aborted.
    */
  def runRss(
      config: Configuration,
      client: HttpClient,
      previous: Ref[IO, Set[Item]],
      metrics: Option[Metrics] = None
  ): IO[Boolean] =
    for {
      valid <- if (metrics.isDefined) checkTokens(client)(config.plexConfiguration) else IO.pure(true)
      _     <- metrics.traverse_(_.setPlexTokenValid(valid))
      completed <-
        if (!valid)
          IO(logger.error("Skipping Plex RSS sync because all configured Plex tokens failed authentication")) >>
            metrics.traverse_(_.incError("plex")) >>
            metrics.traverse_(_.recordCycle("rss", success = false)).as(false)
        else
          for {
            rss  <- fetchRssWatchlists(client)(config.plexConfiguration)
            last <- previous.get
            ok <-
              if (rss.isEmpty || rss == last)
                IO(logger.debug(s"Plex RSS sync skipped: ${if (rss.isEmpty) "no items" else "no changes"}")).as(true)
              else
                SyncLogging
                  .timed("Plex RSS sync")(sync(config, client, metrics)(rss).map(s => s"rss=${rss.size}, $s"))
                  .flatTap(res => previous.set(rss).whenA(res))
                  .flatTap(res => metrics.traverse_(_.recordCycle("rss", res)))
          } yield ok
    } yield completed

  /** Deduplicates the watchlist, downloads only the libraries that are needed, and adds what is missing. */
  private def sync(config: Configuration, client: HttpClient, metrics: Option[Metrics])(
      watchlist: Set[Item]
  ): EitherT[IO, Throwable, String] = {
    val items = Item.deduplicate(watchlist)
    val none  = EitherT.pure[IO, Throwable](Set.empty[Item])

    for {
      movies <- config.radarrConfiguration match {
        case Some(r) if items.exists(_.category == "movie") =>
          fetchMovies(client)(r.radarrApiKey, r.radarrBaseUrl, r.radarrBypassIgnored)
        case _ => none
      }
      series <- config.sonarrConfiguration match {
        case Some(s) if items.exists(_.category == "show") =>
          fetchSeries(client)(s.sonarrApiKey, s.sonarrBaseUrl, s.sonarrBypassIgnored)
        case _ => none
      }
      outcomes <- EitherT.liftF[IO, Throwable, List[Outcome]](addMissing(client, config, metrics)(movies ++ series, items))
    } yield s"watchlist=${items.size}, radarr=${movies.size}, sonarr=${series.size}, " +
      Outcome.summary("added", outcomes)
  }

  /** Sequential on purpose (be gentle with Sonarr/Radarr). Items added during this cycle are folded into the known
    * library, so a title reached through several watchlists is never POSTed twice.
    */
  private def addMissing(client: HttpClient, config: Configuration, metrics: Option[Metrics])(
      existing: Set[Item],
      watchlist: List[Item]
  ): IO[List[Outcome]] =
    watchlist
      .foldLeftM((existing, List.empty[Outcome])) { case ((known, outcomes), item) =>
        val outcome =
          if (known.exists(_.matches(item))) {
            logger.debug(s"${item.category} \"${item.title}\" already exists in Sonarr/Radarr")
            IO.pure(Outcome.Present)
          } else if (known.exists(_.matchesDuplicate(item))) {
            logger.info(
              s"${item.category} \"${item.title}\" (${item.year.getOrElse("unknown")}) matched existing library item by title+year, skipping duplicate add"
            )
            metrics.traverse_(_.incSkipped("duplicate")).as(Outcome.Present)
          } else add(client, config, metrics)(item)

        outcome.map { o =>
          val nowKnown = if (o == Outcome.Done || o == Outcome.Present) known + item else known
          (nowKnown, o :: outcomes)
        }
      }
      .map(_._2.reverse)

  private def add(client: HttpClient, config: Configuration, metrics: Option[Metrics])(item: Item): IO[Outcome] = {
    val perUserTags = config.plexConfiguration.perUserTags
    val target      = if (item.category == "show") "sonarr" else "radarr"

    def skip(reason: String, metricReason: String): IO[Outcome] =
      IO(logger.debug(s"Skipping ${item.category} \"${item.title}\": $reason")) >>
        metrics.traverse_(_.incSkipped(metricReason)).as(Outcome.Skipped)

    val result = item.category match {
      case "show" =>
        config.sonarrConfiguration match {
          case None                              => skip("Sonarr is not configured", "unconfigured")
          case Some(_) if item.getTvdbId.isEmpty => skip("no tvdb ID available", "missing_id")
          case Some(sonarr)                      => addToSonarr(client)(sonarr, perUserTags)(item)
        }
      case "movie" =>
        config.radarrConfiguration match {
          case None                              => skip("Radarr is not configured", "unconfigured")
          case Some(_) if item.getTmdbId.isEmpty => skip("no tmdb ID available", "missing_id")
          case Some(radarr)                      => addToRadarr(client)(radarr, perUserTags)(item)
        }
      case other =>
        IO(logger.warn(s"Found $other \"${item.title}\", but I don't recognize the category")).as(Outcome.Failed)
    }

    result.flatTap {
      case Outcome.Done    => metrics.traverse_(_.incSynced(target))
      case Outcome.Failed  => metrics.traverse_(_.incError(target))
      case Outcome.Skipped => IO.unit
      case Outcome.Present => IO.unit
    }
  }
}
