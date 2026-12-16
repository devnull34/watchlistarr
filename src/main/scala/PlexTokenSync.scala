import cats.data.EitherT
import cats.effect.IO
import cats.syntax.all._
import configuration.Configuration
import http.HttpClient
import model.Item
import org.slf4j.LoggerFactory
import plex.PlexUtils
import radarr.RadarrUtils
import sonarr.SonarrUtils

object PlexTokenSync extends PlexUtils with SonarrUtils with RadarrUtils {

  private val logger = LoggerFactory.getLogger(getClass)

  def run(config: Configuration, client: HttpClient, runFullSync: Boolean): IO[Unit] = {
    val plex  = config.plexConfiguration
    val empty = EitherT.pure[IO, Throwable](Set.empty[Item])

    val cycle = for {
      self    <- if (runFullSync) getSelfWatchlist(plex, client) else empty
      friends <- if (runFullSync && !plex.skipFriendSync) getOthersWatchlist(plex, client) else empty
      rss     <- EitherT.liftF[IO, Throwable, Set[Item]](fetchRssWatchlists(client)(plex))
      movies <- fetchMovies(client)(
        config.radarrConfiguration.radarrApiKey,
        config.radarrConfiguration.radarrBaseUrl,
        config.radarrConfiguration.radarrBypassIgnored
      )
      series <- fetchSeries(client)(
        config.sonarrConfiguration.sonarrApiKey,
        config.sonarrConfiguration.sonarrBaseUrl,
        config.sonarrConfiguration.sonarrBypassIgnored
      )
      watchlist = self ++ friends ++ rss
      outcomes <- EitherT.liftF[IO, Throwable, List[Outcome]](
        addMissing(client, config)(movies ++ series, watchlist)
      )
    } yield s"watchlist=${watchlist.size} (self=${self.size}, friends=${friends.size}, rss=${rss.size}), " +
      s"radarr=${movies.size}, sonarr=${series.size}, " + Outcome.summary("added", outcomes)

    SyncLogging.timed(if (runFullSync) "Plex full sync" else "Plex RSS sync")(cycle)
  }

  // Sequential on purpose: be gentle with Sonarr/Radarr
  private def addMissing(client: HttpClient, config: Configuration)(
      existing: Set[Item],
      watchlist: Set[Item]
  ): IO[List[Outcome]] =
    watchlist.toList.traverse { item =>
      if (existing.exists(_.matches(item))) {
        logger.debug(s"${item.category} \"${item.title}\" already exists in Sonarr/Radarr")
        IO.pure(Outcome.Present)
      } else
        item.category match {
          case "show" if item.getTvdbId.isDefined =>
            addToSonarr(client)(config.sonarrConfiguration)(item).map(toOutcome)
          case "movie" if item.getTmdbId.isDefined =>
            addToRadarr(client)(config.radarrConfiguration)(item).map(toOutcome)
          case "show" | "movie" =>
            logger.debug(s"Skipping ${item.category} \"${item.title}\": no tvdb/tmdb ID available")
            IO.pure(Outcome.Skipped)
          case other =>
            logger.warn(s"Found $other \"${item.title}\", but I don't recognize the category")
            IO.pure(Outcome.Failed)
        }
    }

  private def toOutcome(success: Boolean): Outcome = if (success) Outcome.Done else Outcome.Failed
}
