import cats.effect.IO
import cats.effect.unsafe.implicits.global
import configuration.{Configuration, PlexConfiguration, RadarrConfiguration}
import http.{HttpClient, HttpError}
import io.circe.parser.parse
import model.{Item, Outcome}
import monitoring.{Metrics, MetricsServer}
import org.http4s.{Method, Request, Status, Uri}
import org.scalamock.scalatest.MockFactory
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import radarr.RadarrUtils
import scala.concurrent.duration._

class NewFeaturesSpec extends AnyFlatSpec with Matchers with MockFactory with RadarrUtils {

  "Item.matchesDuplicate" should "match same category by normalized title and year even with different guids, and not match different years or missing year" in {
    val i1 = Item("Spider-Man: No Way Home", List("tmdb://1"), "movie", year = Some(2021))
    val i2 = Item("Spiderman No Way Home", List("tmdb://2"), "movie", year = Some(2021))
    i1.matchesDuplicate(i2) shouldBe true

    val i3 = Item("Spider-Man: No Way Home", List("tmdb://3"), "movie", year = Some(2022))
    i1.matchesDuplicate(i3) shouldBe false

    val i4 = Item("Spider-Man: No Way Home", List("tmdb://4"), "movie", year = None)
    i1.matchesDuplicate(i4) shouldBe false
  }

  "Metrics and MetricsServer.routes" should "expose Prometheus /metrics and JSON /healthz with 200 when healthy and 200 degraded when token invalid" in {
    val metrics = Metrics.create.unsafeRunSync()
    metrics.incSynced("radarr").unsafeRunSync()
    metrics.incSkipped("duplicate").unsafeRunSync()
    metrics.incError("sonarr").unsafeRunSync()
    metrics.recordCycle("full", success = true).unsafeRunSync()

    val routes = MetricsServer.routes(metrics, "0.2.7", sonarrEnabled = true, radarrEnabled = true).orNotFound

    val respMetrics = routes.run(Request[IO](Method.GET, Uri.unsafeFromString("/metrics"))).unsafeRunSync()
    respMetrics.status shouldBe Status.Ok
    val bodyMetrics = respMetrics.as[String].unsafeRunSync()
    bodyMetrics should include ("watchlistarr_items_synced_total")
    bodyMetrics should include ("watchlistarr_plex_token_valid 1")

    val respHealth = routes.run(Request[IO](Method.GET, Uri.unsafeFromString("/healthz"))).unsafeRunSync()
    respHealth.status shouldBe Status.Ok

    metrics.setPlexTokenValid(false).unsafeRunSync()
    val respHealthBad = routes.run(Request[IO](Method.GET, Uri.unsafeFromString("/healthz"))).unsafeRunSync()
    respHealthBad.status shouldBe Status.Ok
    respHealthBad.as[String].unsafeRunSync() should (include("\"status\":\"degraded\"") and include("\"plexTokenValid\":false"))
  }

  "RadarrUtils with radarrSkipUnreleased" should "skip movies whose status is below minimumAvailability" in {
    val mockClient = mock[HttpClient]
    (mockClient.httpRequest _)
      .expects(
        Method.GET,
        Uri.unsafeFromString("http://localhost:7878/api/v3/movie/lookup/tmdb?tmdbId=12345"),
        Some("radarr-api-key"),
        None
      )
      .returning(
        IO.pure(parse("""{"title":"Upcoming Movie","tmdbId":12345,"year":2027,"status":"announced"}"""))
      )
      .once()

    val radarrConfig = RadarrConfiguration(
      Uri.unsafeFromString("http://localhost:7878"),
      "radarr-api-key",
      1,
      Some("released"),
      "/movies",
      false,
      Set.empty,
      radarrSkipUnreleased = true
    )

    val result = addToRadarr(mockClient)(radarrConfig, perUserTags = false)(
      Item("Upcoming Movie", List("tmdb://12345"), "movie", year = Some(2027))
    ).unsafeRunSync()

    result shouldBe Outcome.Skipped
  }

  "PlexTokenSync.runFull" should "abort and mark plexTokenValid = false when plex.tv returns 401" in {
    val metrics = Metrics.create.unsafeRunSync()
    val mockClient = mock[HttpClient]

    (mockClient.httpRequest _)
      .expects(
        Method.GET,
        Uri.unsafeFromString("https://plex.tv/api/v2/user?X-Plex-Token=bad-token&X-Plex-Client-Identifier=watchlistarr"),
        None,
        None
      )
      .returning(
        IO.pure(
          Left(HttpError(Status.Unauthorized, Method.GET, Uri.unsafeFromString("https://plex.tv/api/v2/user"), "Unauthorized"))
        )
      )
      .once()

    val config = Configuration(
      120.seconds,
      19.minutes,
      Nil,
      Nil,
      PlexConfiguration(Set.empty, Set("bad-token"), skipFriendSync = true)
    )

    val result = PlexTokenSync.runFull(config, mockClient, Some(metrics)).unsafeRunSync()
    result shouldBe false

    val snapshot = metrics.snapshot.unsafeRunSync()
    snapshot.plexTokenValid shouldBe false
    snapshot.arrApiErrors.get("plex") shouldBe Some(1L)
  }
}