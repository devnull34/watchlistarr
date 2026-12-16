package sonarr

private[sonarr] case class SonarrSeries(
    title: String,
    imdbId: Option[String],
    tvdbId: Option[Long],
    id: Long,
    ended: Option[Boolean]
)

/** Entry of `GET /api/v3/importlistexclusion` (Sonarr v3/v4). `title` may be null on Sonarr v4. */
private[sonarr] case class SonarrExclusion(
    title: Option[String],
    tvdbId: Option[Long],
    id: Long
)
