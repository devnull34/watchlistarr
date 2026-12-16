package radarr

import model.Item

private[radarr] trait RadarrConversions {
  def toItem(movie: RadarrMovie): Item = Item(
    movie.title,
    List(movie.imdbId.map("imdb://" + _), movie.tmdbId.map("tmdb://" + _)).flatten,
    "movie",
    year = movie.year
  )

  def toItem(exclusion: RadarrMovieExclusion): Item = Item(
    exclusion.movieTitle.getOrElse(s"Excluded movie tmdb ${exclusion.tmdbId.getOrElse("unknown")}"),
    exclusion.tmdbId.map("tmdb://" + _).toList,
    "movie"
  )
}
