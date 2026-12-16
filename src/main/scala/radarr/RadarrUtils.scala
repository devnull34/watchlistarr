package radarr

import cats.data.EitherT
import cats.effect.IO
import configuration.RadarrConfiguration
import http.{ArrClient, HttpClient}
import io.circe.generic.auto._
import io.circe.syntax.EncoderOps
import model.{Item, Outcome}
import org.http4s.Uri

trait RadarrUtils extends RadarrConversions {

  protected def fetchMovies(
      client: HttpClient
  )(apiKey: String, baseUrl: Uri, bypass: Boolean): EitherT[IO, Throwable, Set[Item]] =
    for {
      movies <- ArrClient.get[List[RadarrMovie]](client, "Radarr")(baseUrl, apiKey, "movie")
      exclusions <-
        if (bypass) EitherT.pure[IO, Throwable](List.empty[RadarrMovieExclusion])
        else ArrClient.get[List[RadarrMovieExclusion]](client, "Radarr")(baseUrl, apiKey, "exclusions")
    } yield (movies.map(toItem) ++ exclusions.map(toItem)).toSet

  /** Adds a movie to Radarr. With `perUserTags`, a tag per requesting Plex friend is resolved/created and attached. */
  protected def addToRadarr(client: HttpClient)(config: RadarrConfiguration, perUserTags: Boolean)(
      item: Item
  ): IO[Outcome] =
    for {
      userTagIds <-
        if (perUserTags && item.users.nonEmpty)
          ArrClient.ensureTags(client)(config.radarrBaseUrl, config.radarrApiKey, item.users.map(ArrClient.tagLabel))
        else IO.pure(Set.empty[Int])
      movie = RadarrPost(
        item.title,
        item.getTmdbId.getOrElse(0L),
        config.radarrQualityProfileId,
        config.radarrRootFolder,
        minimumAvailability = config.radarrAvailability,
        tags = (config.radarrTagIds ++ userTagIds).toList.sorted
      )
      result <- ArrClient.post(client)(config.radarrBaseUrl, config.radarrApiKey, "movie")(movie.asJson).value
    } yield ArrClient.addOutcome("Radarr", s"movie \"${item.title}\" (tmdb ${movie.tmdbId})")(result)
}
