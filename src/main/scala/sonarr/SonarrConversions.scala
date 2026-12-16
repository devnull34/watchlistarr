package sonarr

import model.Item

private[sonarr] trait SonarrConversions {
  def toItem(series: SonarrSeries): Item = Item(
    series.title,
    List(series.imdbId, series.tvdbId.map("tvdb://" + _), Some(s"sonarr://${series.id}")).collect { case Some(x) => x },
    "show",
    series.ended
  )

  def toItem(exclusion: SonarrExclusion): Item = toItem(
    SonarrSeries(
      exclusion.title.getOrElse(exclusion.tvdbId.fold(s"Excluded series ${exclusion.id}")(id => s"Excluded series tvdb $id")),
      None,
      exclusion.tvdbId,
      exclusion.id,
      None
    )
  )
}
