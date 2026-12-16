package plex

import cats.effect.IO
import http.{HttpClient, HttpError}
import io.circe.parser._
import model.{GraphQLQuery, Item}
import org.http4s.{Method, Status, Uri}
import org.scalamock.scalatest.MockFactory
import cats.effect.unsafe.implicits.global
import configuration.PlexConfiguration
import org.scalatest.BeforeAndAfterEach
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import io.circe.generic.extras.auto._
import io.circe.Json
import io.circe.syntax.EncoderOps

import scala.io.Source

class PlexUtilsSpec extends AnyFlatSpec with Matchers with PlexUtils with MockFactory with BeforeAndAfterEach {

  override def beforeEach(): Unit = clearMetadataCache()

  private val theTest = Item(
    "The Test",
    List("imdb://tt11347692", "tmdb://95837", "tvdb://372848"),
    "show",
    genres = List("Documentary", "Sport", "Drama"),
    year = Some(2020)
  )

  "PlexUtils" should "successfully fetch a watchlist from RSS feeds" in {
    val mockClient = mock[HttpClient]
    (mockClient.httpRequest _)
      .expects(
        Method.GET,
        *,
        None,
        None
      )
      .returning(IO.pure(parse(Source.fromResource("watchlist.json").getLines().mkString("\n"))))
      .once()

    val result = fetchWatchlistFromRss(mockClient)(Uri.unsafeFromString("http://localhost:9090")).unsafeRunSync()

    result.size shouldBe 7
  }

  it should "not fail when the list returned is empty" in {
    val mockClient = mock[HttpClient]
    (mockClient.httpRequest _)
      .expects(
        Method.GET,
        *,
        None,
        None
      )
      .returning(IO.pure(parse("{}")))
      .once()

    val result = fetchWatchlistFromRss(mockClient)(Uri.unsafeFromString("http://localhost:9090")).unsafeRunSync()

    result.size shouldBe 0
  }

  it should "successfully ping the Plex server" in {
    val mockClient = mock[HttpClient]
    val config     = createConfiguration(Set("test-token"))
    (mockClient.httpRequest _)
      .expects(
        Method.GET,
        Uri.unsafeFromString(
          "https://plex.tv/api/v2/ping?X-Plex-Token=test-token&X-Plex-Client-Identifier=watchlistarr"
        ),
        None,
        None
      )
      .returning(IO.pure(parse("{}")))
      .once()

    val result: Unit = ping(mockClient)(config).unsafeRunSync()

    result shouldBe ()
  }

  it should "successfully fetch the watchlist using the plex token" in {
    val mockClient = mock[HttpClient]
    val config     = createConfiguration(Set("test-token"))
    (mockClient.httpRequest _)
      .expects(
        Method.GET,
        Uri.unsafeFromString(
          "https://discover.provider.plex.tv/library/sections/watchlist/all?X-Plex-Token=test-token&X-Plex-Container-Start=0&X-Plex-Container-Size=100"
        ),
        None,
        None
      )
      .returning(IO.pure(parse(Source.fromResource("self-watchlist-from-token.json").getLines().mkString("\n"))))
      .once()
    (mockClient.httpRequest _)
      .expects(
        Method.GET,
        Uri.unsafeFromString(
          "https://discover.provider.plex.tv/library/metadata/5df46a38237002001dce338d?X-Plex-Token=test-token"
        ),
        None,
        None
      )
      .returning(IO.pure(parse(Source.fromResource("single-item-plex-metadata.json").getLines().mkString("\n"))))
      .once()
    (mockClient.httpRequest _)
      .expects(
        Method.GET,
        Uri.unsafeFromString(
          "https://discover.provider.plex.tv/library/metadata/617d3ab142705b2183b1b20b?X-Plex-Token=test-token"
        ),
        None,
        None
      )
      .returning(IO.pure(parse(Source.fromResource("single-item-plex-metadata.json").getLines().mkString("\n"))))
      .once()

    val result = getSelfWatchlist(config, mockClient).unsafeRunSync()

    result.size shouldBe 2
    result.find(_.title == "The Test") shouldBe Some(theTest)
  }

  it should "successfully fetch an empty watchlist using the plex token" in {
    val mockClient = mock[HttpClient]
    val config     = createConfiguration(Set("test-token"))
    (mockClient.httpRequest _)
      .expects(
        Method.GET,
        Uri.unsafeFromString(
          "https://discover.provider.plex.tv/library/sections/watchlist/all?X-Plex-Token=test-token&X-Plex-Container-Start=0&X-Plex-Container-Size=100"
        ),
        None,
        None
      )
      .returning(IO.pure(parse(Source.fromResource("empty-watchlist-from-token.json").getLines().mkString("\n"))))
      .once()

    getSelfWatchlist(config, mockClient).unsafeRunSync() shouldBe Set.empty
  }

  it should "fetch the healthy part of a watchlist using the plex token" in {
    val mockClient = mock[HttpClient]
    val config     = createConfiguration(Set("test-token"))
    (mockClient.httpRequest _)
      .expects(
        Method.GET,
        Uri.unsafeFromString(
          "https://discover.provider.plex.tv/library/sections/watchlist/all?X-Plex-Token=test-token&X-Plex-Container-Start=0&X-Plex-Container-Size=100"
        ),
        None,
        None
      )
      .returning(IO.pure(parse(Source.fromResource("self-watchlist-from-token.json").getLines().mkString("\n"))))
      .once()
    (mockClient.httpRequest _)
      .expects(
        Method.GET,
        Uri.unsafeFromString(
          "https://discover.provider.plex.tv/library/metadata/5df46a38237002001dce338d?X-Plex-Token=test-token"
        ),
        None,
        None
      )
      .returning(IO.pure(parse(Source.fromResource("single-item-plex-metadata.json").getLines().mkString("\n"))))
      .once()
    (mockClient.httpRequest _)
      .expects(
        Method.GET,
        Uri.unsafeFromString(
          "https://discover.provider.plex.tv/library/metadata/617d3ab142705b2183b1b20b?X-Plex-Token=test-token"
        ),
        None,
        None
      )
      .returning(IO.pure(Left(new Exception("404"))))
      .once()

    getSelfWatchlist(config, mockClient).unsafeRunSync() shouldBe Set(theTest)
  }

  it should "successfully fetch friends from Plex" in {
    val mockClient = mock[HttpClient]
    val config     = createConfiguration(Set("test-token"))
    val query = GraphQLQuery("""query GetAllFriends {
        |        allFriendsV2 {
        |          user {
        |            id
        |            username
        |          }
        |        }
        |      }""".stripMargin)
    (mockClient.httpRequest _)
      .expects(
        Method.POST,
        Uri.unsafeFromString("https://community.plex.tv/api"),
        Some("test-token"),
        Some(query.asJson)
      )
      .returning(IO.pure(parse(Source.fromResource("plex-get-all-friends.json").getLines().mkString("\n"))))
      .once()

    getFriends(config, mockClient).unsafeRunSync() shouldBe Set(
      (User("ecdb6as0230e2115", "friend-1"), "test-token"),
      (User("a31281fd8s413643", "friend-2"), "test-token")
    )
  }

  it should "successfully fetch a watchlist from a friend on Plex" in {
    val mockClient = mock[HttpClient]
    val config     = createConfiguration(Set("test-token"))
    (mockClient.httpRequest _)
      .expects(
        Method.POST,
        Uri.unsafeFromString("https://community.plex.tv/api"),
        Some("test-token"),
        *
      )
      .returning(IO.pure(parse(Source.fromResource("plex-get-watchlist-from-friend.json").getLines().mkString("\n"))))
      .once()

    val eitherResult = getWatchlistIdsForUser(mockClient, "test-token")(
      User("ecdb6as0230e2115", "friend-1")
    ).value.unsafeRunSync()

    eitherResult shouldBe a[Right[_, _]]
    val result = eitherResult.getOrElse(Set.empty[TokenWatchlistItem])
    result.size shouldBe 2
    result.head shouldBe TokenWatchlistItem(
      "The Twilight Saga: Breaking Dawn - Part 2",
      "5d77688b9ab54400214e789b",
      "movie",
      "/library/metadata/5d77688b9ab54400214e789b"
    )
  }

  it should "successfully fetch multiple watchlist pages from a friend on Plex" in {
    val mockClient = mock[HttpClient]
    val config     = createConfiguration(Set("test-token"))
    (mockClient.httpRequest _)
      .expects(
        Method.POST,
        Uri.unsafeFromString("https://community.plex.tv/api"),
        Some("test-token"),
        *
      )
      .returning(
        IO.pure(parse(Source.fromResource("plex-get-watchlist-from-friend-page-1.json").getLines().mkString("\n")))
      )
      .repeat(13)
    (mockClient.httpRequest _)
      .expects(
        Method.POST,
        Uri.unsafeFromString("https://community.plex.tv/api"),
        Some("test-token"),
        *
      )
      .returning(IO.pure(parse(Source.fromResource("plex-get-watchlist-from-friend.json").getLines().mkString("\n"))))
      .once()

    val eitherResult = getWatchlistIdsForUser(mockClient, "test-token")(
      User("ecdb6as0230e2115", "friend-1")
    ).value.unsafeRunSync()

    eitherResult shouldBe a[Right[_, _]]
    val result = eitherResult.getOrElse(Set.empty[TokenWatchlistItem])
    result.size shouldBe 2
    result.head shouldBe TokenWatchlistItem(
      "The Twilight Saga: Breaking Dawn - Part 2",
      "5d77688b9ab54400214e789b",
      "movie",
      "/library/metadata/5d77688b9ab54400214e789b"
    )
  }

  it should "skip an expired token (401) and still return the watchlist of the other tokens" in {
    val mockClient = mock[HttpClient]
    val config     = createConfiguration(Set("expired-token", "test-token"))
    (mockClient.httpRequest _)
      .expects(Method.GET, selfWatchlistUrl("expired-token"), None, None)
      .returning(IO.pure(Left(HttpError(Status.Unauthorized, Method.GET, Uri.unsafeFromString("https://plex.tv"), ""))))
      .once()
    (mockClient.httpRequest _)
      .expects(Method.GET, selfWatchlistUrl("test-token"), None, None)
      .returning(IO.pure(parse(Source.fromResource("self-watchlist-from-token.json").getLines().mkString("\n"))))
      .once()
    (mockClient.httpRequest _)
      .expects(Method.GET, metadataUrl("5df46a38237002001dce338d"), None, None)
      .returning(IO.pure(parse(Source.fromResource("single-item-plex-metadata.json").getLines().mkString("\n"))))
      .once()
    (mockClient.httpRequest _)
      .expects(Method.GET, metadataUrl("617d3ab142705b2183b1b20b"), None, None)
      .returning(IO.pure(Left(new Exception("404"))))
      .once()

    getSelfWatchlist(config, mockClient).unsafeRunSync() shouldBe Set(theTest)
  }

  it should "cache Plex metadata lookups across syncs" in {
    val mockClient = mock[HttpClient]
    val config     = createConfiguration(Set("test-token"))
    (mockClient.httpRequest _)
      .expects(Method.GET, selfWatchlistUrl("test-token"), None, None)
      .returning(IO.pure(parse(Source.fromResource("self-watchlist-from-token.json").getLines().mkString("\n"))))
      .twice()
    (mockClient.httpRequest _)
      .expects(Method.GET, metadataUrl("5df46a38237002001dce338d"), None, None)
      .returning(IO.pure(parse(Source.fromResource("single-item-plex-metadata.json").getLines().mkString("\n"))))
      .once()
    (mockClient.httpRequest _)
      .expects(Method.GET, metadataUrl("617d3ab142705b2183b1b20b"), None, None)
      .returning(IO.pure(parse(Source.fromResource("single-item-plex-metadata2.json").getLines().mkString("\n"))))
      .once()

    val first  = getSelfWatchlist(config, mockClient).unsafeRunSync()
    val second = getSelfWatchlist(config, mockClient).unsafeRunSync()
    first.size shouldBe 2
    second shouldBe first
  }

  it should "skip a token whose friends request fails" in {
    val mockClient = mock[HttpClient]
    val config     = createConfiguration(Set("bad-token", "test-token"))
    (mockClient.httpRequest _)
      .expects(Method.POST, communityUrl, Some("bad-token"), *)
      .returning(IO.pure(Left(HttpError(Status.Unauthorized, Method.POST, communityUrl, ""))))
      .once()
    (mockClient.httpRequest _)
      .expects(Method.POST, communityUrl, Some("test-token"), *)
      .returning(IO.pure(parse(Source.fromResource("plex-get-all-friends.json").getLines().mkString("\n"))))
      .once()

    getFriends(config, mockClient).unsafeRunSync().map(_._1.username) shouldBe Set("friend-1", "friend-2")
  }

  it should "apply the friends include/exclude lists" in {
    val mockClient = mock[HttpClient]
    (mockClient.httpRequest _)
      .expects(Method.POST, communityUrl, Some("test-token"), *)
      .returning(IO.pure(parse(Source.fromResource("plex-get-all-friends.json").getLines().mkString("\n"))))
      .twice()

    val base = createConfiguration(Set("test-token"))
    getFriends(base.copy(friendsInclude = Set("FRIEND-1")), mockClient).unsafeRunSync().map(_._1.username) shouldBe
      Set("friend-1")
    getFriends(base.copy(friendsExclude = Set("friend-1")), mockClient).unsafeRunSync().map(_._1.username) shouldBe
      Set("friend-2")
  }

  it should "isolate a failing friend and tag the other friend's items with their username" in {
    val mockClient = mock[HttpClient]
    val config     = createConfiguration(Set("test-token"))
    def isQuery(name: String, uuid: Option[String] = None) =
      where { (m: Method, u: Uri, _: Option[String], p: Option[Json]) =>
        m == Method.POST && u == communityUrl && p.exists(j => j.noSpaces.contains(name) && uuid.forall(j.noSpaces.contains))
      }
    (mockClient.httpRequest _)
      .expects(isQuery("GetAllFriends"))
      .returning(IO.pure(parse(Source.fromResource("plex-get-all-friends.json").getLines().mkString("\n"))))
      .once()
    (mockClient.httpRequest _)
      .expects(isQuery("GetWatchlistHub", Some("ecdb6as0230e2115")))
      .returning(IO.pure(parse(Source.fromResource("plex-get-watchlist-from-friend.json").getLines().mkString("\n"))))
      .once()
    (mockClient.httpRequest _)
      .expects(isQuery("GetWatchlistHub", Some("a31281fd8s413643")))
      .returning(IO.pure(parse("""{"data": {"user": null}, "errors": [{"message": "private"}]}""")))
      .once()
    (mockClient.httpRequest _)
      .expects(Method.GET, *, None, None)
      .returning(IO.pure(parse(Source.fromResource("single-item-plex-metadata2.json").getLines().mkString("\n"))))
      .twice()

    val result = getOthersWatchlist(config, mockClient).unsafeRunSync()
    result.size shouldBe 2
    result.map(_.users) shouldBe Set(Set("friend-1"))
    result.flatMap(_.getTmdbId) shouldBe Set(1151534L)
  }

  private val communityUrl = Uri.unsafeFromString("https://community.plex.tv/api")

  private def selfWatchlistUrl(token: String) = Uri.unsafeFromString(
    s"https://discover.provider.plex.tv/library/sections/watchlist/all?X-Plex-Token=$token&X-Plex-Container-Start=0&X-Plex-Container-Size=100"
  )

  private def metadataUrl(id: String) =
    Uri.unsafeFromString(s"https://discover.provider.plex.tv/library/metadata/$id?X-Plex-Token=test-token")

  private def createConfiguration(plexTokens: Set[String]): PlexConfiguration = PlexConfiguration(
    plexWatchlistUrls = Set(Uri.unsafeFromString("https://localhost:9090")),
    plexTokens = plexTokens,
    skipFriendSync = false
  )
}
