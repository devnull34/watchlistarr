package model

/** A movie or show, identified by its external GUIDs (`imdb://`, `tmdb://`, `tvdb://`).
  *
  * @param genres
  *   Plex genres, used for anime routing in Sonarr
  * @param users
  *   Plex friends / Jellyfin / Emby users who requested this item, used for per-user tags and routing
  * @param source
  *   where the item came from: `plex`, `jellyfin` or `emby`, used for instance routing
  */
case class Item(
    title: String,
    guids: List[String],
    category: String,
    genres: List[String] = List.empty,
    users: Set[String] = Set.empty,
    year: Option[Int] = None,
    source: String = Item.DefaultSource
) {
  /** The first requesting user, if any. */
  def user: Option[String] = users.headOption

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

  val DefaultSource = "plex"

  /** Lowercase ASCII letters and digits only (same as `toLowerCase.replaceAll("[^a-z0-9]", "")`, without a regex). */
  def normalizeTitle(title: String): String = {
    val lower = title.toLowerCase
    val sb    = new java.lang.StringBuilder(lower.length)
    var i     = 0
    while (i < lower.length) {
      val c = lower.charAt(i)
      if ((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')) sb.append(c)
      i += 1
    }
    sb.toString
  }

  /** Merges items of the same category and source that share any canonical external ID (e.g. the same movie found in the self
    * watchlist, a friend's watchlist and an RSS feed), so it is only sent to Sonarr/Radarr once. Items from different sources are kept apart so
    * each can be routed by its source; the library fold in the sync still prevents double adds. GUIDs, genres and
    * requesting users are unioned. Items without canonical IDs are kept as-is.
    *
    * Linear time: every `(category, source, canonical id)` points at the earliest group containing it, so each item is
    * merged with a hash lookup per ID instead of a scan over all groups.
    */
  def deduplicate(items: Iterable[Item]): List[Item] = {
    val groups = scala.collection.mutable.ArrayBuffer.empty[Item]
    val index  = scala.collection.mutable.HashMap.empty[(String, String, String), Int]

    items.foreach { item =>
      val keys = item.canonicalIds.toList.map(id => (item.category, item.source, id))
      keys.flatMap(index.get).minOption match {
        case None =>
          groups += item
          val i = groups.size - 1
          keys.foreach(k => index.update(k, i))
        case Some(i) =>
          val other = groups(i)
          groups(i) = other.copy(
            guids = (other.guids ++ item.guids).distinct,
            genres = (other.genres ++ item.genres).distinct,
            users = other.users ++ item.users
          )
          keys.foreach(k => index.update(k, index.get(k).fold(i)(math.min(_, i))))
      }
    }
    groups.toList
  }
}
