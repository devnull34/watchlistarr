import cats.effect.unsafe.implicits.global
import cats.effect.{IO, Ref}
import configuration._
import http.HttpClient
import io.circe.Json
import io.circe.parser.parse
import model.{Item, LibraryIndex}
import monitoring.{Metrics, MetricsServer}
import org.http4s.implicits._
import org.http4s.{Method, Request, Status, Uri}
import org.scalatest.BeforeAndAfterEach
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import scala.concurrent.duration._

class SyncFixesSpec extends AnyFlatSpec with Matchers with BeforeAndAfterEach {

  override def beforeEach(): Unit = PlexTokenSync.clearCaches()

  private val rssUrl = Uri.unsafeFromString("https://rss.plex.tv/fixes-feed")

  private def radarr(name: String, host: String, routing: InstanceRouting) = RadarrConfiguration(
    radarrBaseUrl = Uri.unsafeFromString(s"http://$host:7878"),
    radarrApiKey = s"$name-key",
    radarrQualityProfileId = 1,
    radarrAvailability = None,
    radarrRootFolder = "/movies",
    radarrBypassIgnored = true,
    radarrTagIds = Set.empty,
    name = name,
    routing = routing
  )

  private val config = Configuration(
    10.seconds,
    19.minutes,
    Nil,
    List(
      radarr("main", "fixes-radarr", InstanceRouting()),
      radarr("kids", "fixes-radarr-kids", InstanceRouting(genres = List("kids"), isDefault = false))
    ),
    PlexConfiguration(Set(rssUrl), Set("plex-token"), skipFriendSync = true)
  )

  private val watchlist =
    """{"MediaContainer":{"totalSize":1,"Metadata":[{"title":"Family Film","guid":"plex://movie/ff","type":"movie","key":"/library/metadata/ff"}]}}"""
  private val metadata =
    """{"MediaContainer":{"totalSize":1,"Metadata":[{"title":"Family Film","guid":"plex://movie/ff","type":"movie","key":"/library/metadata/ff","Guid":[{"id":"tmdb://1"}],"Genre":[{"tag":"Kids"}],"year":2020}]}}"""

  /** Serves a Plex watchlist with one Kids movie, a switchable RSS feed and empty Radarr libraries; records POSTs. */
  private final class FakeClient(rss: Ref[IO, String], posts: Ref[IO, List[(String, Long)]]) extends HttpClient {
    def httpRequest(method: Method, url: Uri, apiKey: Option[String], payload: Option[Json]): IO[Either[Throwable, Json]] = {
      val host = url.host.map(_.value).getOrElse("")
      val path = url.path.renderString
      (method, host) match {
        case (Method.GET, "rss.plex.tv") => rss.get.map(b => parse(b))
        case (Method.GET, "discover.provider.plex.tv") if path.contains("watchlist") => IO.pure(parse(watchlist))
        case (Method.GET, "discover.provider.plex.tv") => IO.pure(parse(metadata))
        case (Method.GET, _) if path.endsWith("/movie") => IO.pure(Right(Json.arr()))
        case (Method.POST, _) if path.endsWith("/movie") =>
          val tmdb = payload.flatMap(_.hcursor.get[Long]("tmdbId").toOption).getOrElse(-1L)
          posts.update(_ :+ (host -> tmdb)).as(Right(Json.obj()))
        case other => IO.pure(Left(new RuntimeException(s"unexpected $other $url")))
      }
    }
  }

  "PlexTokenSync.runRss" should "route RSS items with the genres resolved by the full sync and hold unknown ones" in {
    val run = for {
      rss <- Ref.of[IO, String]("""{"items": []}""")
      posts <- Ref.of[IO, List[(String, Long)]](Nil)
      deferred <- Ref.of[IO, Int](0)
      previous <- Ref.of[IO, Set[Item]](Set.empty)
      client = new FakeClient(rss, posts)
      full <- PlexTokenSync.runFull(config, client)
      afterFull <- posts.getAndSet(Nil)
      _ <- rss.set(
        """{"items": [
          | {"title": "Family Film (2020)", "guids": ["tmdb://1"], "category": "movie"},
          | {"title": "Unknown Film (2021)", "guids": ["tmdb://2"], "category": "movie"}
          |]}""".stripMargin
      )
      ok <- PlexTokenSync.runRss(config, client, previous, onDeferred = deferred.update(_ + 1))
      afterRss <- posts.get
      held <- deferred.get
      seen <- previous.get
    } yield (full, afterFull, ok, afterRss, held, seen)

    val (full, afterFull, ok, afterRss, held, seen) = run.unsafeRunSync()
    full shouldBe true
    afterFull shouldBe List("fixes-radarr-kids" -> 1L)
    ok shouldBe true
    // Family Film is known from the full sync (genre Kids): already in the kids library, never sent to "main".
    // Unknown Film has no genres yet while a genre filter exists: held for the full sync instead of going to "main".
    afterRss shouldBe Nil
    held shouldBe 1
    seen.map(_.guids) shouldBe Set(List("tmdb://1"), List("tmdb://2"))
  }

  it should "send RSS items straight away when no routing depends on genres or users" in {
    val simple = config.copy(radarrInstances = List(radarr("main", "fixes-radarr", InstanceRouting())))
    val run = for {
      rss <- Ref.of[IO, String]("""{"items": [{"title": "Unknown Film (2021)", "guids": ["tmdb://2"], "category": "movie"}]}""")
      posts <- Ref.of[IO, List[(String, Long)]](Nil)
      deferred <- Ref.of[IO, Int](0)
      previous <- Ref.of[IO, Set[Item]](Set.empty)
      ok <- PlexTokenSync.runRss(simple, new FakeClient(rss, posts), previous, onDeferred = deferred.update(_ + 1))
      p <- posts.get
      d <- deferred.get
    } yield (ok, p, d)

    run.unsafeRunSync() shouldBe ((true, List("fixes-radarr" -> 2L), 0))
  }

  "Item.deduplicate" should "merge items sharing an ID in linear time and keep sources apart" in {
    val many = (1 to 20000).map(i => Item(s"Movie $i", List(s"tmdb://${i % 5000}"), "movie", users = Set(s"u$i")))
    val merged = Item.deduplicate(many)
    merged should have size 5000
    merged.map(_.users.size).sum shouldBe 20000

    val a = Item("A", List("tmdb://1"), "movie", users = Set("x"))
    val b = Item("A", List("imdb://tt1", "tmdb://1"), "movie", genres = List("Drama"), users = Set("y"))
    val c = Item("A", List("tmdb://1"), "movie", source = "jellyfin")
    Item.deduplicate(List(a, b, c)) shouldBe List(
      Item("A", List("tmdb://1", "imdb://tt1"), "movie", genres = List("Drama"), users = Set("x", "y")),
      c
    )
  }

  "LibraryIndex" should "match by ID or by normalized title + year, like the linear scans it replaces" in {
    val library = List(
      Item("The Matrix", List("imdb://tt0133093", "tmdb://603"), "movie", year = Some(1999)),
      Item("Dune: Part Two", List("tmdb://693134"), "movie", year = Some(2024))
    )
    val index = LibraryIndex(library)
    val byId = Item("Matrix", List("tmdb://603"), "movie")
    val byTitle = Item("Dune - Part Two", List("tmdb://1"), "movie", year = Some(2024))
    val other = Item("Dune - Part Two", List("tmdb://1"), "movie", year = Some(2021))
    val show = Item("The Matrix", List("tmdb://603"), "show")

    List(byId, byTitle, other, show).foreach { item =>
      index.contains(item) shouldBe library.exists(_.matches(item))
      index.containsDuplicate(item) shouldBe library.exists(_.matchesDuplicate(item))
    }
    index.containsDuplicate(byTitle) shouldBe true
    index.containsDuplicate(other) shouldBe false
    index.size shouldBe 2

    val added = index + Item("New", List("tmdb://42"), "movie", year = Some(2020))
    added.contains(Item("x", List("tmdb://42"), "movie")) shouldBe true
    added.size shouldBe 3
    index.contains(Item("x", List("tmdb://42"), "movie")) shouldBe false
  }

  "MetricsServer /healthz" should "stay 200 but degraded when Plex tokens are rejected, and 503 when sync is stale" in {
    val metrics = Metrics.create.unsafeRunSync()
    metrics.setPlexTokenValid(false).unsafeRunSync()

    def get(path: String, stale: Option[FiniteDuration], metricsOn: Boolean = true) =
      MetricsServer
        .dynamicRoutes(metrics, "test", IO.pure((true, false)), IO.pure(metricsOn), IO.pure(stale))
        .orNotFound
        .run(Request[IO](Method.GET, Uri.unsafeFromString(path)))
        .unsafeRunSync()

    val degraded = get("/healthz", Some(1.hour))
    degraded.status shouldBe Status.Ok
    val body = degraded.as[String].unsafeRunSync()
    body should include("\"status\":\"degraded\"")
    body should include("\"plexTokenValid\":false")

    val stale = get("/healthz", Some(-1.second))
    stale.status shouldBe Status.ServiceUnavailable
    stale.as[String].unsafeRunSync() should include("\"status\":\"stale\"")

    get("/metrics", None).status shouldBe Status.Ok
    get("/metrics", None, metricsOn = false).status shouldBe Status.NotFound
  }
}