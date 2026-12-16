package radarr

/** Entry of `GET /api/v3/exclusions` (Radarr v3-v7). `movieTitle` may be null. */
private[radarr] case class RadarrMovieExclusion(movieTitle: Option[String], tmdbId: Option[Long])
