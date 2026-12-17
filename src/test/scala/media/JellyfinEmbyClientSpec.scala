package media

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import configuration.MediaServerConfig
import io.circe.Json
import io.circe.parser.parse
import model.Item
import org.http4s.circe._
import org.http4s.client.Client
import org.http4s.dsl.io._
import org.http4s.{HttpApp, HttpRoutes, Uri}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.typelevel.ci.CIString

class JellyfinEmbyClientSpec extends AnyFlatSpec with Matchers {

  private def json(s: String): Json = parse(s).fold(e => fail(e.toString), identity)

  private val users = json("""[{"Name": "alice", "Id": "u1"}, {"Name": "Bob", "Id": "u2"}, {"Name": "carol", "Id": "u3"}]""")

  private val aliceItems = json("""{"Items": [
    {"Name": "Dune", "Type": "Movie", "ProductionYear": 2021, "Genres": ["Science Fiction"],
     "ProviderIds": {"Tmdb": "438631", "Imdb": "tt1160419"}},
    {"Name": "Bluey", "Type": "Series", "ProductionYear": 2018, "Genres": ["Kids", "Animation"],
     "ProviderIds": {"Tvdb": "353546", "Tmdb": "82728", "Imdb": null}},
    {"Name": "An Episode", "Type": "Episode", "ProviderIds": {}}
  ], "TotalRecordCount": 3}""")

  private val Filters = new QueryParamDecoderMatcher[String]("Filters") {}
  private val Types   = new QueryParamDecoderMatcher[String]("IncludeItemTypes") {}

  private def client(apiKey: String = "key"): Client[IO] = Client.fromHttpApp(HttpApp[IO] { req =>
    if (!req.headers.get(CIString("X-Emby-Token")).exists(_.head.value == apiKey)) Forbidden()
    else
      HttpRoutes
        .of[IO] {
          case GET -> Root / "Users" => Ok(users)
          case GET -> Root / "Users" / "u1" / "Items" :? Filters("IsFavorite") +& Types("Movie,Series") => Ok(aliceItems)
          case GET -> Root / "Users" / "u2" / "Items" :? Filters("IsFavorite") +& Types("Movie,Series") =>
            Ok(json("""{"Items": [{"Name": "Heat", "Type": "Movie", "ProviderIds": {"Tmdb": "949"}}]}"""))
          case GET -> Root / "Users" / "u3" / "Items" => InternalServerError()
        }
        .orNotFound
        .run(req)
  })

  private val server = MediaServerConfig("jf", "jellyfin", Uri.unsafeFromString("http://jf.local:8096"), "key")

  "JellyfinEmbyClient.fetchUsers" should "list users with the X-Emby-Token header" in {
    new JellyfinEmbyClient(client()).fetchUsers(server.baseUrl, "key").unsafeRunSync() shouldBe List(
      MediaServerUser("u1", "alice"),
      MediaServerUser("u2", "Bob"),
      MediaServerUser("u3", "carol")
    )
  }

  it should "fail on a rejected API key" in {
    an[Exception] should be thrownBy new JellyfinEmbyClient(client()).fetchUsers(server.baseUrl, "wrong").unsafeRunSync()
  }

  "JellyfinEmbyClient.fetchFavorites" should "convert favorites of the selected users into items" in {
    val items = new JellyfinEmbyClient(client()).fetchFavorites(server.copy(users = List("ALICE"))).unsafeRunSync()

    items shouldBe List(
      Item("Dune", List("imdb://tt1160419", "tmdb://438631"), "movie", List("Science Fiction"), Set("alice"), Some(2021), "jellyfin"),
      Item("Bluey", List("tmdb://82728", "tvdb://353546"), "show", List("Kids", "Animation"), Set("alice"), Some(2018), "jellyfin")
    )
    items.head.getTmdbId shouldBe Some(438631L)
    items(1).getTvdbId shouldBe Some(353546L)
  }

  it should "sync every user when none are configured and skip users that fail" in {
    val items = new JellyfinEmbyClient(client()).fetchFavorites(server.copy(serverType = "emby")).unsafeRunSync()
    items.map(i => i.title -> i.user) shouldBe List("Dune" -> Some("alice"), "Bluey" -> Some("alice"), "Heat" -> Some("Bob"))
    items.map(_.source).distinct shouldBe List("emby")
  }
}
