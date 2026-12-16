package model

/** A movie or show, identified by its external GUIDs (`imdb://`, `tmdb://`, `tvdb://`).
  *
  * @param genres
  *   Plex genres, used for anime routing in Sonarr
  * @param users
  *   Plex friends (usernames) who watchlisted this item, used for per-user tags
  */
case class Item(
    title: String,
    guids: List[String],
    category: String,
    genres: List[String] = List.empty,
    users: Set[String] = Set.empty,
    year: Option[Int] = None
) {
  def getTvdbId: Option[Long] = idFor("tvdb://")

  def getTmdbId: Option[Long] = idFor("tmdb://")

  def isAnime: Boolean = genres.exists(_.equalsIgnoreCase("anime"))

  /** External IDs that identify the same title across Plex, Sonarr and Radarr. */
  def canonicalIds: Set[String] = guids.filter(g => Item.CanonicalPrefixes.exists(g.startsWith)).toSet

  def matches(that: Item): Boolean = that.category == category && that.guids.exists(guids.contains)

  /** Matches by canonical external ID, or by normalized title + exact release year when both have a year. */
  def matchesDuplicate(that: Item): Boolean =
    matches(that) || (that.category == category && year.isDefined && year == that.year &&
      Item.normalizeTitle(title).nonEmpty && Item.normalizeTitle(title) == Item.normalizeTitle(that.title))

  private def idFor(prefix: String): Option[Long] =
    guids.find(_.startsWith(prefix)).flatMap(_.stripPrefix(prefix).toLongOption)
}

object Item {
  private val CanonicalPrefixes = List("imdb://", "tmdb://", "tvdb://")

  def normalizeTitle(title: String): String =
    title.toLowerCase.replaceAll("[^a-z0-9]", "")

  /** Merges items of the same category that share any canonical external ID (e.g. the same movie found in the self
    * watchlist, a friend's watchlist and an RSS feed), so it is only sent to Sonarr/Radarr once. GUIDs, genres and
    * requesting users are unioned. Items without canonical IDs are kept as-is.
    */
  def deduplicate(items: Iterable[Item]): List[Item] =
    items
      .foldLeft(Vector.empty[Item]) { (acc, item) =>
        val ids = item.canonicalIds
        acc.indexWhere(other => other.category == item.category && ids.nonEmpty && other.canonicalIds.exists(ids)) match {
          case -1 => acc :+ item
          case i =>
            val other = acc(i)
            acc.updated(
              i,
              other.copy(
                guids = (other.guids ++ item.guids).distinct,
                genres = (other.genres ++ item.genres).distinct,
                users = other.users ++ item.users
              )
            )
        }
      }
      .toList
}
