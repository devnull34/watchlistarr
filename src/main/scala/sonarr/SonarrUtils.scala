package sonarr

import cats.data.EitherT
import cats.effect.IO
import configuration.SonarrConfiguration
import http.{ArrClient, HttpClient}
import io.circe.generic.auto._
import io.circe.syntax.EncoderOps
import model.{Item, Outcome}
import org.http4s.Uri

trait SonarrUtils extends SonarrConversions {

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
