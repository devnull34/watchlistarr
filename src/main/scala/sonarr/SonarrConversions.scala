package sonarr

import model.Item

private[sonarr] trait SonarrConversions {
  def toItem(series: SonarrSeries): Item = Item(
    series.title,
    List(series.imdbId.map("imdb://" + _), series.tvdbId.map("tvdb://" + _)).flatten,
    "show",
    year = series.year
  )

  def toItem(exclusion: SonarrExclusion): Item = Item(
    exclusion.title.getOrElse(s"Excluded series tvdb ${exclusion.tvdbId.getOrElse("unknown")}"),
    exclusion.tvdbId.map("tvdb://" + _).toList,
    "show"
  )
}
