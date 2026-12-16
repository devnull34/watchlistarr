package radarr

import cats.data.EitherT
import cats.effect.IO
import configuration.RadarrConfiguration
import http.{ArrClient, HttpClient}
import io.circe.generic.auto._
import io.circe.syntax.EncoderOps
import model.Item
import org.http4s.Uri
import org.slf4j.LoggerFactory

trait RadarrUtils extends RadarrConversions {

  private val logger = LoggerFactory.getLogger(getClass)

  protected def fetchMovies(
      client: HttpClient
  )(apiKey: String, baseUrl: Uri, bypass: Boolean): EitherT[IO, Throwable, Set[Item]] =
    for {
      movies <- ArrClient.get[List[RadarrMovie]](client, "Radarr")(baseUrl, apiKey, "movie")
      exclusions <-
        if (bypass) EitherT.pure[IO, Throwable](List.empty[RadarrMovieExclusion])
        else ArrClient.get[List[RadarrMovieExclusion]](client, "Radarr")(baseUrl, apiKey, "exclusions")
    } yield (movies.map(toItem) ++ exclusions.map(toItem)).toSet

  /** Returns true if Radarr accepted the movie. */
  protected def addToRadarr(client: HttpClient)(config: RadarrConfiguration)(item: Item): IO[Boolean] = {
    val movie = RadarrPost(
      item.title,
      item.getTmdbId.getOrElse(0L),
      config.radarrQualityProfileId,
      config.radarrRootFolder,
      minimumAvailability = config.radarrAvailability,
      tags = config.radarrTagIds.toList
    )

    ArrClient
      .post(client)(config.radarrBaseUrl, config.radarrApiKey, "movie")(movie.asJson)
      .value
      .map {
        case Right(_) =>
          logger.info(s"Sent movie \"${item.title}\" (tmdb ${movie.tmdbId}) to Radarr")
          true
        case Left(err) =>
          logger.warn(s"Radarr rejected movie \"${item.title}\" (tmdb ${movie.tmdbId}): $err")
          false
      }
  }

  protected def deleteFromRadarr(client: HttpClient, config: RadarrConfiguration, deleteFiles: Boolean)(
      item: Item
  ): EitherT[IO, Throwable, Unit] =
    item.getRadarrId match {
      case None => EitherT.leftT[IO, Unit](new Throwable(s"Unable to extract Radarr ID from movie to delete: $item"))
      case Some(id) =>
        ArrClient
          .delete(client)(config.radarrBaseUrl, config.radarrApiKey, "movie", id, deleteFiles, "addImportExclusion")
          .map(_ => logger.info(s"Deleted movie \"${item.title}\" from Radarr"))
    }
}
