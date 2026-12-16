package sonarr

import cats.data.EitherT
import cats.effect.IO
import configuration.SonarrConfiguration
import http.{ArrClient, HttpClient}
import io.circe.generic.auto._
import io.circe.syntax.EncoderOps
import model.Item
import org.http4s.Uri
import org.slf4j.LoggerFactory

trait SonarrUtils extends SonarrConversions {

  private val logger = LoggerFactory.getLogger(getClass)

  protected def fetchSeries(
      client: HttpClient
  )(apiKey: String, baseUrl: Uri, bypass: Boolean): EitherT[IO, Throwable, Set[Item]] = {
    val get = ArrClient.get[List[SonarrSeries]](client, "Sonarr")(baseUrl, apiKey, _)
    for {
      shows <- get("series")
      exclusions <-
        if (bypass) EitherT.pure[IO, Throwable](List.empty[SonarrExclusion])
        else ArrClient.get[List[SonarrExclusion]](client, "Sonarr")(baseUrl, apiKey, "importlistexclusion")
    } yield (shows.map(toItem) ++ exclusions.map(toItem)).toSet
  }

  /** Returns true if Sonarr accepted the series. */
  protected def addToSonarr(client: HttpClient)(config: SonarrConfiguration)(item: Item): IO[Boolean] = {
    val show = SonarrPost(
      item.title,
      item.getTvdbId.getOrElse(0L),
      config.sonarrQualityProfileId,
      config.sonarrRootFolder,
      SonarrAddOptions(config.sonarrSeasonMonitoring),
      config.sonarrLanguageProfileId,
      tags = config.sonarrTagIds.toList
    )

    ArrClient
      .post(client)(config.sonarrBaseUrl, config.sonarrApiKey, "series")(show.asJson)
      .value
      .map {
        case Right(_) =>
          logger.info(s"Sent show \"${item.title}\" (tvdb ${show.tvdbId}) to Sonarr")
          true
        case Left(err) =>
          logger.warn(s"Sonarr rejected show \"${item.title}\" (tvdb ${show.tvdbId}): $err")
          false
      }
  }

  protected def deleteFromSonarr(client: HttpClient, config: SonarrConfiguration, deleteFiles: Boolean)(
      item: Item
  ): EitherT[IO, Throwable, Unit] =
    item.getSonarrId match {
      case None => EitherT.leftT[IO, Unit](new Throwable(s"Unable to extract Sonarr ID from show to delete: $item"))
      case Some(id) =>
        ArrClient
          .delete(client)(config.sonarrBaseUrl, config.sonarrApiKey, "series", id, deleteFiles, "addImportListExclusion")
          .map(_ => logger.info(s"Deleted show \"${item.title}\" from Sonarr"))
    }
}
