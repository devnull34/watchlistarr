import cats.effect.{IO, Ref}
import cats.effect.unsafe.implicits.global
import configuration.{Configuration, PlexConfiguration, RadarrConfiguration, SonarrConfiguration}
import http.{HttpClient, HttpError}
import io.circe.Json
import io.circe.parser._
import model.Item
import org.http4s.{Method, Status, Uri}
import org.scalamock.scalatest.MockFactory
import org.scalatest.BeforeAndAfterEach
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import scala.concurrent.duration.DurationInt
import scala.io.Source

class PlexTokenSyncSpec extends AnyFlatSpec with Matchers with MockFactory with BeforeAndAfterEach {

  override def beforeEach(): Unit = PlexTokenSync.clearMetadataCache()

  private val radarrMovies = Uri.unsafeFromString("https://localhost:7878/api/v3/movie")
  private val radarrTags   = Uri.unsafeFromString("https://localhost:7878/api/v3/tag")
  private val rssUrl       = Uri.unsafeFromString("https://rss.plex.tv/feed")

  "PlexTokenSync.runFull" should "deduplicate self + friends watchlists and add each movie only once" in {
    val client = mock[HttpClient]
    defaultPlexMock(client)
    defaultRadarrLibraryMock(client)
    defaultSonarrLibraryMock(client)
    (client.httpRequest _)
      .expects(where { (method: Method, uri: Uri, key: Option[String], payload: Option[Json]) =>
        method == Method.POST && uri == radarrMovies && key.contains("radarr-api-key") &&
        payload.exists(p => p.hcursor.get[Long]("tmdbId") == Right(1151534L) && p.hcursor.get[List[Int]]("tags") == Right(List(2)))
      })
      .returning(IO.pure(parse("{}")))
      .once()

    PlexTokenSync.runFull(createConfiguration(), client).unsafeRunSync() shouldBe true
  }

  it should "tag movies with the usernames of the friends who watchlisted them when perUserTags is enabled" in {
    val client = mock[HttpClient]
    defaultPlexMock(client)
    defaultRadarrLibraryMock(client)
    defaultSonarrLibraryMock(client)
    (client.httpRequest _)
      .expects(where { (m: Method, u: Uri, _: Option[String], _: Option[Json]) => m == Method.POST && u == radarrTags })
      .onCall { (_: Method, _: Uri, _: Option[String], payload: Option[Json]) =>
        val label = payload.flatMap(_.hcursor.get[String]("label").toOption)
        IO.pure(Right(Json.obj("id" -> Json.fromInt(if (label.contains("friend-1")) 10 else 11))))
      }
      .twice()
    (client.httpRequest _)
      .expects(where { (method: Method, uri: Uri, _: Option[String], payload: Option[Json]) =>
        method == Method.POST && uri == radarrMovies &&
        payload.exists(_.hcursor.get[List[Int]]("tags") == Right(List(2, 10, 11)))
      })
      .returning(IO.pure(parse("{}")))
      .once()

    val config = createConfiguration()
    PlexTokenSync
      .runFull(config.copy(plexConfiguration = config.plexConfiguration.copy(perUserTags = true)), client)
      .unsafeRunSync() shouldBe true
  }

  it should "skip shows without touching Sonarr when only Radarr is configured" in {
    val client = mock[HttpClient]
    defaultPlexMock(client)
    defaultRadarrLibraryMock(client)
    (client.httpRequest _)
      .expects(where { (m: Method, u: Uri, _: Option[String], _: Option[Json]) => m == Method.POST && u == radarrMovies })
      .returning(IO.pure(parse("{}")))
      .once()

    PlexTokenSync.runFull(createConfiguration().copy(sonarrConfiguration = None), client).unsafeRunSync() shouldBe true
  }

  it should "treat a Radarr 'already been added' response as present" in {
    val client = mock[HttpClient]
    defaultPlexMock(client)
    defaultRadarrLibraryMock(client)
    defaultSonarrLibraryMock(client)
    (client.httpRequest _)
      .expects(where { (m: Method, u: Uri, _: Option[String], _: Option[Json]) => m == Method.POST && u == radarrMovies })
      .returning(
        IO.pure(
          Left(HttpError(Status.BadRequest, Method.POST, radarrMovies, """[{"errorMessage":"This movie has already been added"}]"""))
        )
      )
      .once()

    PlexTokenSync.runFull(createConfiguration(), client).unsafeRunSync() shouldBe true
  }

  "PlexTokenSync.runRss" should "skip downloading the libraries when the RSS feed is empty" in {
    val client = mock[HttpClient]
    rssMock(client, """{"items": []}""")

    val previous = Ref.unsafe[IO, Set[Item]](Set.empty)
    PlexTokenSync.runRss(createConfiguration(), client, previous).unsafeRunSync() shouldBe true
  }

  it should "add new RSS items once, then skip the libraries while the feed is unchanged" in {
    val client = mock[HttpClient]
    rssMock(client, """{"items": [{"title": "Movie A", "guids": ["imdb://tt1", "tmdb://101"], "category": "movie"}]}""")
      .twice()
    (client.httpRequest _)
      .expects(Method.GET, radarrMovies, Some("radarr-api-key"), None)
      .returning(IO.pure(parse("[]")))
      .once()
    (client.httpRequest _)
      .expects(Method.GET, Uri.unsafeFromString("https://localhost:7878/api/v3/exclusions"), Some("radarr-api-key"), None)
      .returning(IO.pure(parse("[]")))
      .once()
    (client.httpRequest _)
      .expects(where { (m: Method, u: Uri, _: Option[String], p: Option[Json]) =>
        m == Method.POST && u == radarrMovies && p.exists(_.hcursor.get[Long]("tmdbId") == Right(101L))
      })
      .returning(IO.pure(parse("{}")))
      .once()

    val previous = Ref.unsafe[IO, Set[Item]](Set.empty)
    val config   = createConfiguration()
    PlexTokenSync.runRss(config, client, previous).unsafeRunSync() shouldBe true
    PlexTokenSync.runRss(config, client, previous).unsafeRunSync() shouldBe true
    previous.get.unsafeRunSync().map(_.title) shouldBe Set("Movie A")
  }

  private def createConfiguration(): Configuration = Configuration(
    refreshInterval = 10.seconds,
    fullSyncInterval = 19.minutes,
    Some(
      SonarrConfiguration(
        sonarrBaseUrl = Uri.unsafeFromString("https://localhost:8989"),
        sonarrApiKey = "sonarr-api-key",
        sonarrQualityProfileId = 0,
        sonarrRootFolder = "/root/",
        sonarrBypassIgnored = false,
        sonarrSeasonMonitoring = "all",
        sonarrLanguageProfileId = None,
        sonarrTagIds = Set(1)
      )
    ),
    Some(
      RadarrConfiguration(
        radarrBaseUrl = Uri.unsafeFromString("https://localhost:7878"),
        radarrApiKey = "radarr-api-key",
        radarrQualityProfileId = 1,
        radarrAvailability = None,
        radarrRootFolder = "/root/",
        radarrBypassIgnored = false,
        radarrTagIds = Set(2)
      )
    ),
    PlexConfiguration(plexWatchlistUrls = Set(rssUrl), plexTokens = Set("plex-token"), skipFriendSync = false)
  )

  private def resource(name: String) = parse(Source.fromResource(name).getLines().mkString("\n"))

  private def rssMock(client: HttpClient, body: String) =
    (client.httpRequest _)
      .expects(Method.GET, rssUrl.withQueryParam("format", "json"), None, None)
      .returning(IO.pure(parse(body)))

  private def metadataMock(client: HttpClient, id: String, file: String): Unit =
    (client.httpRequest _)
      .expects(
        Method.GET,
        Uri.unsafeFromString(s"https://discover.provider.plex.tv/library/metadata/$id?X-Plex-Token=plex-token"),
        None,
        None
      )
      .returning(IO.pure(resource(file)))
      .once()

  private def defaultPlexMock(client: HttpClient): Unit = {
    (client.httpRequest _)
      .expects(
        Method.GET,
        Uri.unsafeFromString(
          "https://discover.provider.plex.tv/library/sections/watchlist/all?X-Plex-Token=plex-token&X-Plex-Container-Start=0&X-Plex-Container-Size=100"
        ),
        None,
        None
      )
      .returning(IO.pure(resource("self-watchlist-from-token.json")))
      .once()
    metadataMock(client, "5df46a38237002001dce338d", "single-item-plex-metadata.json")
    metadataMock(client, "617d3ab142705b2183b1b20b", "single-item-plex-metadata2.json")
    // Friends: both friends watchlisted the same two movies; metadata is fetched once thanks to the cache
    (client.httpRequest _)
      .expects(where { (m: Method, u: Uri, k: Option[String], p: Option[Json]) =>
        m == Method.POST && u == Uri.unsafeFromString("https://community.plex.tv/api") && k.contains("plex-token") &&
        p.exists(_.noSpaces.contains("GetAllFriends"))
      })
      .returning(IO.pure(resource("plex-get-all-friends.json")))
      .once()
    (client.httpRequest _)
      .expects(where { (m: Method, u: Uri, k: Option[String], p: Option[Json]) =>
        m == Method.POST && u == Uri.unsafeFromString("https://community.plex.tv/api") && k.contains("plex-token") &&
        p.exists(_.noSpaces.contains("GetWatchlistHub"))
      })
      .returning(IO.pure(resource("plex-get-watchlist-from-friend.json")))
      .twice()
    metadataMock(client, "5d77688b9ab54400214e789b", "single-item-plex-metadata2.json")
    metadataMock(client, "5d77688b594b2b001e68f2f0", "single-item-plex-metadata2.json")
    (client.httpRequest _)
      .expects(Method.GET, rssUrl.withQueryParam("format", "json"), None, None)
      .returning(IO.pure(parse("""{"items": []}""")))
      .once()
    ()
  }

  private def defaultRadarrLibraryMock(client: HttpClient): Unit = {
    (client.httpRequest _)
      .expects(Method.GET, radarrMovies, Some("radarr-api-key"), None)
      .returning(IO.pure(resource("radarr.json")))
      .once()
    (client.httpRequest _)
      .expects(Method.GET, Uri.unsafeFromString("https://localhost:7878/api/v3/exclusions"), Some("radarr-api-key"), None)
      .returning(IO.pure(resource("exclusions.json")))
      .once()
    ()
  }

  private def defaultSonarrLibraryMock(client: HttpClient): Unit = {
    (client.httpRequest _)
      .expects(Method.GET, Uri.unsafeFromString("https://localhost:8989/api/v3/series"), Some("sonarr-api-key"), None)
      .returning(IO.pure(resource("sonarr.json")))
      .once()
    (client.httpRequest _)
      .expects(
        Method.GET,
        Uri.unsafeFromString("https://localhost:8989/api/v3/importlistexclusion"),
        Some("sonarr-api-key"),
        None
      )
      .returning(IO.pure(resource("importlistexclusion.json")))
      .once()
    ()
  }
}
