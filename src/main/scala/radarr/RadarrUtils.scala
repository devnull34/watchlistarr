package radarr

import cats.data.EitherT
import cats.effect.IO
import configuration.RadarrConfiguration
import http.{ArrClient, HttpClient}
import io.circe.generic.auto._
import io.circe.syntax.EncoderOps
import model.{Item, Outcome}
import org.http4s.Uri
import org.slf4j.LoggerFactory

trait RadarrUtils extends RadarrConversions {

  // Maps Radarr's availability statuses to a rank for filtering
  private val availabilityRank: Map[String, Int] = Map(
    "tba" -> 0,
    "announced" -> 0,
    "incinemas" -> 1,
    "released" -> 2
  )

  /**
    * Returns true if the given status is below the required minimum availability.
    * If required is None, defaults to "released".
    * Only returns true if both status and required map to ranks.
    */
  private def isBelowMinimumAvailability(
      status: Option[String],
      required: Option[String]
  ): Boolean = {
    val requiredValue = required.getOrElse("released")
    (status.flatMap(availabilityRank.get), availabilityRank.get(requiredValue)) match {
      case (Some(statusRank), Some(requiredRank)) => statusRank < requiredRank
      case _                                      => false
    }
  }

  protected def fetchMovies(
      client: HttpClient
  )(apiKey: String, baseUrl: Uri, bypass: Boolean): EitherT[IO, Throwable, Set[Item]] =
    for {
      movies <- ArrClient.get[List[RadarrMovie]](client, "Radarr")(baseUrl, apiKey, "movie")
      exclusions <-
        if (bypass) EitherT.pure[IO, Throwable](List.empty[RadarrMovieExclusion])
        else ArrClient.get[List[RadarrMovieExclusion]](client, "Radarr")(baseUrl, apiKey, "exclusions")
    } yield (movies.map(toItem) ++ exclusions.map(toItem)).toSet

  /** Adds a movie to Radarr. With `perUserTags`, a tag per requesting Plex friend is resolved/created and attached.
    * If config.radarrSkipUnreleased is true, will skip movies below minimumAvailability.
    */
  protected def addToRadarr(
      client: HttpClient
  )(config: RadarrConfiguration, perUserTags: Boolean)(
      item: Item
  ): IO[Outcome] = {
    val logger = LoggerFactory.getLogger(getClass)

    def proceedWithAdd: IO[Outcome] =
      for {
        userTagIds <-
          if (perUserTags && item.users.nonEmpty)
            ArrClient.ensureTags(client)(
              config.radarrBaseUrl,
              config.radarrApiKey,
              item.users.map(ArrClient.tagLabel)
            )
          else IO.pure(Set.empty[Int])
        movie = RadarrPost(
          item.title,
          item.getTmdbId.getOrElse(0L),
          config.radarrQualityProfileId,
          config.radarrRootFolder,
          minimumAvailability = config.radarrAvailability,
          tags = (config.radarrTagIds ++ userTagIds).toList.sorted
        )
        result <- ArrClient
          .post(client)(config.radarrBaseUrl, config.radarrApiKey, "movie")(movie.asJson)
          .value
      } yield ArrClient.addOutcome("Radarr", s"""movie "${item.title}" (tmdb ${movie.tmdbId})""")(result)

    (config.radarrSkipUnreleased, item.getTmdbId) match {
      case (true, Some(tmdbId)) =>
        val lookupUrl = (config.radarrBaseUrl / "api" / "v3" / "movie" / "lookup" / "tmdb")
          .withQueryParam("tmdbId", tmdbId)
        client
          .httpRequest(org.http4s.Method.GET, lookupUrl, Some(config.radarrApiKey), None)
          .map(_.flatMap(_.as[RadarrMovie]))
          .flatMap {
            case Right(movie) if isBelowMinimumAvailability(movie.status, config.radarrAvailability) =>
              IO(
                logger.info(
                  s"""Skipping movie "${item.title}" (tmdb $tmdbId): status ${movie.status.getOrElse("unknown")} is below minimumAvailability ${config.radarrAvailability.getOrElse("released")}"""
                )
              ).as(Outcome.Skipped)
            case _ =>
              proceedWithAdd
          }
      case _ =>
        proceedWithAdd
    }
  }
}