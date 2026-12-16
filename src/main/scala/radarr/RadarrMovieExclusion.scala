package radarr

/** Entry of `GET /api/v3/exclusions` (Radarr v3-v7). `movieTitle` may be null; `imdbId` is not returned by Radarr. */
private[radarr] case class RadarrMovieExclusion(
    movieTitle: Option[String],
    imdbId: Option[String],
    tmdbId: Option[Long],
    id: Long
)
