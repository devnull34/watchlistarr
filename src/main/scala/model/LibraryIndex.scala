package model

/** Compact, immutable lookup structure over a Sonarr/Radarr library (plus its exclusion list).
  *
  * Replaces linear scans (`library.exists(_.matches(item))`, `matchesDuplicate` with a regex per library item) by two hash
  * lookups per watchlist item:
  *   - `(category, guid)` for [[Item.matches]]
  *   - `(category, normalized title, year)` for the title+year part of [[Item.matchesDuplicate]]
  *
  * Only the fields needed for matching are kept, so the index is much smaller than the decoded library.
  */
final class LibraryIndex private (
    byGuid: Map[(String, String), Item],
    byTitleYear: Map[(String, String, Int), Item],
    val size: Int
) {

  /** Equivalent to `library.exists(_.matches(item))`. */
  def contains(item: Item): Boolean = item.guids.exists(g => byGuid.contains((item.category, g)))

  /** Equivalent to `library.exists(_.matchesDuplicate(item))`. */
  def containsDuplicate(item: Item): Boolean =
    contains(item) || LibraryIndex.titleKey(item).exists(byTitleYear.contains)

  /** The library item an item matches by ID, then by title + year. */
  def find(item: Item): Option[Item] =
    item.guids.iterator.flatMap(g => byGuid.get((item.category, g))).nextOption()
      .orElse(LibraryIndex.titleKey(item).flatMap(byTitleYear.get))

  /** A copy that also contains `item` (e.g. right after it was added). */
  def +(item: Item): LibraryIndex = {
    val compact = LibraryIndex.compact(item)
    new LibraryIndex(
      byGuid ++ compact.guids.map(g => (compact.category, g) -> compact),
      LibraryIndex.titleKey(compact).fold(byTitleYear)(k => byTitleYear.updated(k, compact)),
      size + 1
    )
  }
}

object LibraryIndex {

  val empty: LibraryIndex = new LibraryIndex(Map.empty, Map.empty, 0)

  def apply(items: Iterable[Item]): LibraryIndex = {
    val guidBuilder  = Map.newBuilder[(String, String), Item]
    val titleBuilder = Map.newBuilder[(String, String, Int), Item]
    var count        = 0
    items.foreach { raw =>
      val item = compact(raw)
      count += 1
      item.guids.foreach(g => guidBuilder += ((item.category, g) -> item))
      titleKey(item).foreach(k => titleBuilder += (k -> item))
    }
    new LibraryIndex(guidBuilder.result(), titleBuilder.result(), count)
  }

  /** Drops what matching doesn't need (genres, users, source). */
  private def compact(item: Item): Item = Item(item.title, item.guids, item.category, year = item.year)

  private def titleKey(item: Item): Option[(String, String, Int)] =
    item.year.flatMap { y =>
      val normalized = Item.normalizeTitle(item.title)
      if (normalized.isEmpty) None else Some((item.category, normalized, y))
    }
}
