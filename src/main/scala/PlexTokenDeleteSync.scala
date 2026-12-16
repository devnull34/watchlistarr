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

object PlexTokenDeleteSync extends PlexUtils with SonarrUtils with RadarrUtils {

  private val logger = LoggerFactory.getLogger(getClass)

  def run(config: Configuration, client: HttpClient): IO[Unit] = {
    val plex = config.plexConfiguration

    val cycle = for {
      self <- getSelfWatchlist(plex, client)
      friends <-
        if (plex.skipFriendSync) EitherT.pure[IO, Throwable](Set.empty[Item]) else getOthersWatchlist(plex, client)
      rss <- EitherT.liftF[IO, Throwable, Set[Item]](fetchRssWatchlists(client)(plex))
      movies <- fetchMovies(client)(
        config.radarrConfiguration.radarrApiKey,
        config.radarrConfiguration.radarrBaseUrl,
        bypass = true
      )
      series <- fetchSeries(client)(
        config.sonarrConfiguration.sonarrApiKey,
        config.sonarrConfiguration.sonarrBaseUrl,
        bypass = true
      )
      watchlist = self ++ friends ++ rss
      outcomes <- EitherT.liftF[IO, Throwable, List[Outcome]](
        deleteMissing(client, config)(movies ++ series, watchlist)
      )
    } yield s"watchlist=${watchlist.size}, radarr=${movies.size}, sonarr=${series.size}, " +
      Outcome.summary("deleted", outcomes)

    SyncLogging.timed("Plex delete sync")(cycle)
  }

  private def deleteMissing(client: HttpClient, config: Configuration)(
      existing: Set[Item],
      watchlist: Set[Item]
  ): IO[List[Outcome]] = {
    val del = config.deleteConfiguration

    def delete(item: Item)(enabled: Boolean, run: => EitherT[IO, Throwable, Unit]): IO[Outcome] =
      if (enabled)
        run.value.map {
          case Right(_) => Outcome.Done
          case Left(err) =>
            logger.warn(s"Unable to delete ${item.category} \"${item.title}\": $err")
            Outcome.Failed
        }
      else {
        logger.info(s"Found ${item.category} \"${item.title}\" which is not watchlisted on Plex (deleting disabled)")
        IO.pure(Outcome.Skipped)
      }

    existing.toList.traverse { item =>
      if (watchlist.exists(_.matches(item))) {
        logger.debug(s"${item.category} \"${item.title}\" already exists in Plex")
        IO.pure(Outcome.Present)
      } else
        item.category match {
          case "movie" =>
            delete(item)(
              del.movieDeleting,
              deleteFromRadarr(client, config.radarrConfiguration, del.deleteFiles)(item)
            )
          case "show" =>
            val enabled = item.ended match {
              case Some(true)  => del.endedShowDeleting
              case Some(false) => del.continuingShowDeleting
              case None        => false
            }
            delete(item)(enabled, deleteFromSonarr(client, config.sonarrConfiguration, del.deleteFiles)(item))
          case other =>
            logger.warn(s"Found $other \"${item.title}\", but I don't recognize the category")
            IO.pure(Outcome.Failed)
        }
    }
  }
}
