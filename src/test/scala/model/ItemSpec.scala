package model

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.util.UUID

class ItemSpec extends AnyFlatSpec with Matchers {
  "Item.matches" should "match to another identical item" in {
    val item1 = Item(punch, List(punch, punch), punch)
    val item2 = item1

    item1.matches(item2) shouldBe true
    item2.matches(item1) shouldBe true
  }

  it should "ignore the title" in {
    val item1 = Item(punch, List(punch, punch), punch)
    val item2 = item1.copy(title = punch)

    item1.matches(item2) shouldBe true
    item2.matches(item1) shouldBe true
  }

  it should "fail if the categories do not match" in {
    val item1 = Item(punch, List(punch, punch), punch)
    val item2 = item1.copy(category = punch)

    item1.matches(item2) shouldBe false
    item2.matches(item1) shouldBe false
  }

  it should "succeed if one of the guids match" in {
    val item1 = Item(punch, List(punch, punch), punch)
    val item2 = item1.copy(guids = List(punch, item1.guids.head, punch))
    val item3 = item1.copy(guids = List(punch, item1.guids.last, punch))

    item1.matches(item2) shouldBe true
    item2.matches(item1) shouldBe true
    item1.matches(item3) shouldBe true
    item3.matches(item1) shouldBe true
    item2.matches(item3) shouldBe false
    item3.matches(item2) shouldBe false
  }

  it should "fail if the guids do not match" in {
    val item1 = Item(punch, List(punch, punch), punch)
    val item2 = item1.copy(guids = List(punch))

    item1.matches(item2) shouldBe false
    item2.matches(item1) shouldBe false
  }

  "Item.getTvdbId" should "return a tvdbId" in {
    val item = Item(punch, List(punch, "tvdb://12345"), punch)

    item.getTvdbId shouldBe Some(12345L)
  }

  it should "return none if there is no tvdbId" in {
    val item = Item(punch, List(punch, "tmdb://12345"), punch)

    item.getTvdbId shouldBe None
  }

  it should "return none if there is a badly formatted tvdbId" in {
    val item = Item(punch, List(punch, "tvdb://l2345"), punch)

    item.getTvdbId shouldBe None
  }

  "Item.getTmdbId" should "return a tmdbId" in {
    val item = Item(punch, List(punch, "tmdb://12345"), punch)

    item.getTmdbId shouldBe Some(12345L)
  }

  it should "return none if there is no tmdbId" in {
    val item = Item(punch, List(punch, "tvdb://12345"), punch)

    item.getTmdbId shouldBe None
  }

  it should "return none if there is a badly formatted tmdbId" in {
    val item = Item(punch, List(punch, "tmdb://l2345"), punch)

    item.getTmdbId shouldBe None
  }

  "Item.isAnime" should "detect the Anime genre case-insensitively" in {
    Item(punch, List.empty, "show", genres = List("Animation", "anime")).isAnime shouldBe true
    Item(punch, List.empty, "show", genres = List("Animation")).isAnime shouldBe false
  }

  "Item.deduplicate" should "merge items sharing a canonical id and union their guids, genres and users" in {
    val self   = Item("Movie", List("imdb://tt1", "tmdb://1"), "movie", genres = List("Drama"))
    val friend = Item("Movie (2020)", List("tmdb://1"), "movie", users = Set("friend-1"))
    val rss    = Item("Movie", List("imdb://tt1", "tvdb://9"), "movie", users = Set("friend-2"))
    val other  = Item("Other", List("tmdb://2"), "movie")

    Item.deduplicate(List(self, friend, rss, other)) shouldBe List(
      Item("Movie", List("imdb://tt1", "tmdb://1", "tvdb://9"), "movie", List("Drama"), Set("friend-1", "friend-2")),
      other
    )
  }

  it should "not merge items of different categories or without canonical ids" in {
    val movie   = Item("A", List("tvdb://1"), "movie")
    val show    = Item("A", List("tvdb://1"), "show")
    val noIds1  = Item("B", List("plex://x"), "movie")
    val noIds2  = Item("B", List("plex://x"), "movie", users = Set("u"))

    Item.deduplicate(List(movie, show, noIds1, noIds2)) shouldBe List(movie, show, noIds1, noIds2)
  }

  private def punch: String = UUID.randomUUID().toString.take(5)
}
