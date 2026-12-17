package sonarr

import cats.data.EitherT
import cats.effect.IO
import configuration.SonarrConfiguration
import http.{ArrClient, HttpClient}
import io.circe.generic.auto._
import io.circe.syntax.EncoderOps
import model.{Item, Outcome}
import org.http4s.{Method, Uri}
import org.slf4j.LoggerFactory

trait SonarrUtils extends SonarrConversions {

  private val sonarrLogger = LoggerFactory.getLogger(classOf[SonarrUtils])

  /** Completes an item without a TVDB ID (common for Jellyfin 10.9+ favorites, which only carry TMDB/IMDb IDs) through
    * Sonarr's `series/lookup`: first by IMDb ID (`imdb:tt...`), then by title, accepting a result with the same IMDb ID
    * or the same normalized title and year. The item is returned unchanged when nothing matches.
    */
  protected def withTvdbId(client: HttpClient)(config: SonarrConfiguration)(item: Item): IO[Item] =
    if (item.getTvdbId.isDefined) IO.pure(item)
    else {
      val imdb = item.guids.find(_.startsWith("imdb://")).map(_.stripPrefix("imdb://"))
      val terms = imdb.map(id => s"imdb:$id").toList :+ item.title

      def lookup(term: String): IO[List[SonarrSeries]] = {
        val url = (ArrClient.apiUri(config.sonarrBaseUrl, "series") / "lookup").withQueryParam("term", term)
        client.httpRequest(Method.GET, url, Some(config.sonarrApiKey)).map {
          case Right(json) => json.as[List[SonarrSeries]].getOrElse(Nil)
          case Left(err) =>
            sonarrLogger.debug(s"Sonarr series lookup for \"${item.title}\" failed: $err")
            Nil
        }
      }

      def accept(s: SonarrSeries): Boolean =
        s.tvdbId.exists(_ > 0) && (
          imdb.exists(s.imdbId.contains) ||
            (Item.normalizeTitle(s.title) == Item.normalizeTitle(item.title) && item.year.forall(y => s.year.contains(y)))
        )

      terms
        .foldLeft(IO.pure(Option.empty[Long])) { (found, term) =>
          found.flatMap {
            case some @ Some(_) => IO.pure(some)
            case None           => lookup(term).map(_.find(accept).flatMap(_.tvdbId))
          }
        }
        .flatMap {
          case Some(id) =>
            IO(sonarrLogger.info(s"Resolved TVDB ID $id for show \"${item.title}\" through Sonarr lookup"))
              .as(item.copy(guids = item.guids :+ s"tvdb://$id"))
          case None => IO.pure(item)
        }
    }

  protected def fetchSeries(
      client: HttpClient
  )(apiKey: String, baseUrl: Uri, bypass: Boolean): EitherT[IO, Throwable, Set[Item]] =
    for {
      shows <- ArrClient.get[List[SonarrSeries]](client, "Sonarr")(baseUrl, apiKey, "series")
      exclusions <-
        if (bypass) EitherT.pure[IO, Throwable](List.empty[SonarrExclusion])
        else ArrClient.get[List[SonarrExclusion]](client, "Sonarr")(baseUrl, apiKey, "importlistexclusion")
    } yield (shows.map(toItem) ++ exclusions.map(toItem)).toSet

  /** Adds a series to Sonarr. Items with the Plex genre "Anime" are sent with `seriesType: anime` and, when configured,
    * the anime root folder / quality profile. With `perUserTags`, a tag per requesting Plex friend is attached.
    */
  protected def addToSonarr(client: HttpClient)(config: SonarrConfiguration, perUserTags: Boolean)(
      item: Item
  ): IO[Outcome] =
    for {
      userTagIds <-
        if (perUserTags && item.users.nonEmpty)
          ArrClient.ensureTags(client)(config.sonarrBaseUrl, config.sonarrApiKey, item.users.map(ArrClient.tagLabel))
        else IO.pure(Set.empty[Int])
      anime = item.isAnime
      show = SonarrPost(
        item.title,
        item.getTvdbId.getOrElse(0L),
        if (anime) config.sonarrAnimeQualityProfileId.getOrElse(config.sonarrQualityProfileId)
        else config.sonarrQualityProfileId,
        if (anime) config.sonarrAnimeRootFolder.getOrElse(config.sonarrRootFolder) else config.sonarrRootFolder,
        SonarrAddOptions(config.sonarrSeasonMonitoring),
        config.sonarrLanguageProfileId,
        tags = (config.sonarrTagIds ++ userTagIds).toList.sorted,
        seriesType = if (anime) "anime" else "standard"
      )
      result <- ArrClient.post(client)(config.sonarrBaseUrl, config.sonarrApiKey, "series")(show.asJson).value
    } yield ArrClient.addOutcome("Sonarr", s"${show.seriesType} show \"${item.title}\" (tvdb ${show.tvdbId})")(result)
}
