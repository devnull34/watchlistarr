package radarr

import model.Item

private[radarr] trait RadarrConversions {
  def toItem(movie: RadarrMovie): Item = Item(
    movie.title,
    List(movie.imdbId, movie.tmdbId.map("tmdb://" + _), Some(s"radarr://${movie.id}")).collect { case Some(x) => x },
    "movie",
    None
  )

  def toItem(movie: RadarrMovieExclusion): Item = toItem(
    RadarrMovie(
      movie.movieTitle.getOrElse(movie.tmdbId.fold(s"Excluded movie ${movie.id}")(id => s"Excluded movie tmdb $id")),
      movie.imdbId,
      movie.tmdbId,
      movie.id
    )
  )
}
