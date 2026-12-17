package configuration

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import http.HttpClient
import io.circe.Json
import org.http4s.client.UnexpectedStatus
import org.http4s.{Method, Status, Uri}
import org.scalamock.scalatest.MockFactory
import org.scalatest.OptionValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import io.circe.parser._

import java.net.ConnectException
import scala.concurrent.duration._
import scala.io.Source

class ConfigurationUtilsSpec extends AnyFlatSpec with Matchers with MockFactory with OptionValues {

  /** Keys with an explicit expectation in [[createMockConfigReader]]. */
  private val ExplicitKeys = Set(
    Keys.intervalSeconds, Keys.sonarrBaseUrl, Keys.sonarrApiKey, Keys.sonarrQualityProfile, Keys.sonarrRootFolder,
    Keys.sonarrBypassIgnored, Keys.radarrBaseUrl, Keys.radarrApiKey, Keys.radarrQualityProfile, Keys.radarrRootFolder,
    Keys.radarrBypassIgnored, Keys.plexWatchlist1, Keys.plexWatchlist2, Keys.sonarrSeasonMonitoring, Keys.plexToken,
    Keys.skipFriendSync, Keys.sonarrTags, Keys.radarrTags, Keys.radarrAvailability, Keys.sonarrAnimeRootFolder,
    Keys.sonarrAnimeQualityProfile, Keys.friendsInclude, Keys.friendsExclude, Keys.perUserTags, Keys.fullSyncInterval,
    Keys.radarrSkipUnreleased, Keys.metricsEnabled, Keys.metricsPort, Keys.runOnce
  )

  "ConfigurationUtils.create" should "start with all required values provided" in {

    val mockConfigReader = createMockConfigReader()
    val mockHttpClient   = createMockHttpClient()

    val config = ConfigurationUtils.create(mockConfigReader, mockHttpClient).unsafeRunSync()
    noException should be thrownBy config
    config.radarrConfiguration.value.radarrApiKey shouldBe "radarr-api-key"
    config.sonarrConfiguration.value.sonarrApiKey shouldBe "sonarr-api-key"
    config.sonarrConfiguration.value.sonarrLanguageProfileId shouldBe Some(3)
  }

  it should "not fail on Sonarr v4+ when the languageprofile endpoint returns 404" in {

    val mockConfigReader = createMockConfigReader()
    val notFound = UnexpectedStatus(
      Status.NotFound,
      Method.GET,
      Uri.unsafeFromString("http://localhost:8989/api/v3/languageprofile")
    )
    val mockHttpClient = createMockHttpClient(languageProfileResponse = Left(notFound))

    val config = ConfigurationUtils.create(mockConfigReader, mockHttpClient).unsafeRunSync()
    config.sonarrConfiguration.value.sonarrLanguageProfileId shouldBe None
    config.sonarrConfiguration.value.sonarrRootFolder shouldBe "/data2"
  }

  it should "not fail on Sonarr v4+ when the languageprofile endpoint returns an empty list" in {

    val mockConfigReader = createMockConfigReader()
    val mockHttpClient   = createMockHttpClient(languageProfileResponse = Right(Json.arr()))

    val config = ConfigurationUtils.create(mockConfigReader, mockHttpClient).unsafeRunSync()
    config.sonarrConfiguration.value.sonarrLanguageProfileId shouldBe None
  }

  it should "not fail when the languageprofile endpoint returns an unexpected body" in {

    val mockConfigReader = createMockConfigReader()
    val mockHttpClient =
      createMockHttpClient(languageProfileResponse = Right(Json.obj("message" -> Json.fromString("NotFound"))))

    val config = ConfigurationUtils.create(mockConfigReader, mockHttpClient).unsafeRunSync()
    config.sonarrConfiguration.value.sonarrLanguageProfileId shouldBe None
  }

  it should "run movies-only when the sonarr API key is missing" in {

    val config =
      ConfigurationUtils.create(createMockConfigReader(sonarrApiKey = None), createMockHttpClient()).unsafeRunSync()
    config.sonarrConfiguration shouldBe None
    config.radarrConfiguration.value.radarrApiKey shouldBe "radarr-api-key"
  }

  it should "run shows-only when the radarr API key is missing" in {

    val config =
      ConfigurationUtils.create(createMockConfigReader(radarrApiKey = None), createMockHttpClient()).unsafeRunSync()
    config.radarrConfiguration shouldBe None
    config.sonarrConfiguration.value.sonarrApiKey shouldBe "sonarr-api-key"
  }

  it should "fail if neither sonarr nor radarr is configured" in {

    val mockConfigReader = createMockConfigReader(sonarrApiKey = None, radarrApiKey = Some("  "))
    val mockHttpClient   = mock[HttpClient]

    an[IllegalArgumentException] should be thrownBy ConfigurationUtils
      .create(mockConfigReader, mockHttpClient)
      .unsafeRunSync()
  }

  it should "retry the startup probe while Sonarr is still starting" in {

    var probes = 0
    val sonarrHealth = IO {
      probes += 1
      if (probes == 1) Left(new ConnectException("Connection refused")) else Right(Json.Null)
    }
    val mockHttpClient = createMockHttpClient(sonarrHealthResponse = sonarrHealth, unreachableFallback = true)

    val config = ConfigurationUtils
      .create(createMockConfigReader(), mockHttpClient, startupRetryDelays = List(1.milli, 1.milli))
      .unsafeRunSync()
    probes shouldBe 2
    config.sonarrConfiguration.value.sonarrBaseUrl shouldBe Uri.unsafeFromString("http://localhost:8989")
  }

  it should "fail clearly when a configured quality profile does not exist, even if only one profile is defined" in {

    val single = Right(Json.arr(Json.obj("name" -> Json.fromString("Any"), "id" -> Json.fromInt(1))))
    val mockHttpClient = createMockHttpClient(qualityProfileResponse = single)

    an[IllegalArgumentException] should be thrownBy ConfigurationUtils
      .create(createMockConfigReader(qualityProfile = Some("HD-1080p")), mockHttpClient)
      .unsafeRunSync()

    val config = ConfigurationUtils.create(createMockConfigReader(), mockHttpClient).unsafeRunSync()
    config.sonarrConfiguration.value.sonarrQualityProfileId shouldBe 1
  }

  it should "fail when a configured quality profile does not match any of several profiles" in {

    an[IllegalArgumentException] should be thrownBy ConfigurationUtils
      .create(createMockConfigReader(qualityProfile = Some("does-not-exist")), createMockHttpClient())
      .unsafeRunSync()
  }

  it should "resolve the anime root folder and quality profile" in {

    val mockConfigReader =
      createMockConfigReader(animeRootFolder = Some("/data3/"), animeQualityProfile = Some("hd - 720P/1080P"))
    val config = ConfigurationUtils.create(mockConfigReader, createMockHttpClient()).unsafeRunSync()
    config.sonarrConfiguration.value.sonarrAnimeRootFolder shouldBe Some("/data3")
    config.sonarrConfiguration.value.sonarrAnimeQualityProfileId shouldBe Some(7)
  }

  it should "parse plex tokens, friend filters, per-user tags and the full sync interval" in {

    val mockConfigReader = createMockConfigReader(
      plexToken = Some(" test-token , ,"),
      friendsInclude = Some("friend-1, Friend-2"),
      friendsExclude = Some("friend-3"),
      perUserTags = Some("true"),
      fullSyncInterval = Some("45")
    )
    val config = ConfigurationUtils.create(mockConfigReader, createMockHttpClient()).unsafeRunSync()
    config.plexConfiguration.plexTokens shouldBe Set("test-token")
    config.plexConfiguration.friendsInclude shouldBe Set("friend-1", "Friend-2")
    config.plexConfiguration.friendsExclude shouldBe Set("friend-3")
    config.plexConfiguration.perUserTags shouldBe true
    config.fullSyncInterval shouldBe 45.minutes
    config.plexConfiguration.isFriendAllowed("FRIEND-2") shouldBe true
    config.plexConfiguration.isFriendAllowed("friend-3") shouldBe false
    config.plexConfiguration.isFriendAllowed("friend-4") shouldBe false
  }

  "ConfigurationUtils.parseFullSyncInterval" should "accept minutes or durations and fall back to 19 minutes" in {
    ConfigurationUtils.parseFullSyncInterval(None) shouldBe 19.minutes
    ConfigurationUtils.parseFullSyncInterval(Some("30")) shouldBe 30.minutes
    ConfigurationUtils.parseFullSyncInterval(Some("1 hour")) shouldBe 1.hour
    ConfigurationUtils.parseFullSyncInterval(Some("10s")) shouldBe 1.minute
    ConfigurationUtils.parseFullSyncInterval(Some("soon")) shouldBe 19.minutes
  }

  "ConfigurationUtils.candidateUrls" should "only add http:// when the configured URL has no scheme" in {
    ConfigurationUtils.candidateUrls(Some("https://sonarr.example.com/"), 8989).head shouldBe
      Uri.unsafeFromString("https://sonarr.example.com")
    ConfigurationUtils.candidateUrls(Some("http://sonarr:8989"), 8989).head shouldBe
      Uri.unsafeFromString("http://sonarr:8989")
    ConfigurationUtils.candidateUrls(Some("sonarr:8989/sonarr"), 8989).head shouldBe
      Uri.unsafeFromString("http://sonarr:8989/sonarr")
    ConfigurationUtils.candidateUrls(None, 8989).map(_.toString) shouldBe
      List("http://localhost:8989", "http://127.0.0.1:8989", "http://host.docker.internal:8989")
  }

  it should "fetch the first accessible root folder of sonarr if none is provided" in {

    val mockConfigReader = createMockConfigReader()
    val mockHttpClient   = createMockHttpClient()

    val config = ConfigurationUtils.create(mockConfigReader, mockHttpClient).unsafeRunSync()
    noException should be thrownBy config
    config.sonarrConfiguration.value.sonarrRootFolder shouldBe "/data2"
  }

  it should "find the root folder provided in sonarr config" in {

    val mockConfigReader = createMockConfigReader(sonarrRootFolder = Some("/data3"))
    val mockHttpClient   = createMockHttpClient()

    val config = ConfigurationUtils.create(mockConfigReader, mockHttpClient).unsafeRunSync()
    noException should be thrownBy config
    config.sonarrConfiguration.value.sonarrRootFolder shouldBe "/data3"
  }

  it should "find the root folder with a trailing slash provided in sonarr config" in {

    val mockConfigReader = createMockConfigReader(sonarrRootFolder = Some("/data3/"))
    val mockHttpClient   = createMockHttpClient()

    val config = ConfigurationUtils.create(mockConfigReader, mockHttpClient).unsafeRunSync()
    noException should be thrownBy config
    config.sonarrConfiguration.value.sonarrRootFolder shouldBe "/data3"
  }

  it should "find the root folder with an escaped slash provided in sonarr config" in {

    val mockConfigReader = createMockConfigReader(sonarrRootFolder = Some("//data3"))
    val mockHttpClient   = createMockHttpClient()

    val config = ConfigurationUtils.create(mockConfigReader, mockHttpClient).unsafeRunSync()
    noException should be thrownBy config
    config.sonarrConfiguration.value.sonarrRootFolder shouldBe "/data3"
  }

  it should "throw an error if the sonarr root folder provided can't be found" in {

    val mockConfigReader = createMockConfigReader(sonarrRootFolder = Some("/unknown"))
    val mockHttpClient   = createMockHttpClient()

    an[IllegalArgumentException] should be thrownBy ConfigurationUtils
      .create(mockConfigReader, mockHttpClient)
      .unsafeRunSync()
  }

  it should "fetch the first accessible root folder of radarr if none is provided" in {

    val mockConfigReader = createMockConfigReader()
    val mockHttpClient   = createMockHttpClient()

    val config = ConfigurationUtils.create(mockConfigReader, mockHttpClient).unsafeRunSync()
    noException should be thrownBy config
    config.radarrConfiguration.value.radarrRootFolder shouldBe "/data2"
  }

  it should "find the root folder provided in radarr config" in {

    val mockConfigReader = createMockConfigReader(radarrRootFolder = Some("/data3"))
    val mockHttpClient   = createMockHttpClient()

    val config = ConfigurationUtils.create(mockConfigReader, mockHttpClient).unsafeRunSync()
    noException should be thrownBy config
    config.radarrConfiguration.value.radarrRootFolder shouldBe "/data3"
  }

  it should "find the root folder with a trailing slash provided in radarr config" in {

    val mockConfigReader = createMockConfigReader(radarrRootFolder = Some("/data3/"))
    val mockHttpClient   = createMockHttpClient()

    val config = ConfigurationUtils.create(mockConfigReader, mockHttpClient).unsafeRunSync()
    noException should be thrownBy config
    config.radarrConfiguration.value.radarrRootFolder shouldBe "/data3"
  }

  it should "find the root folder with an escaped slash provided in radarr config" in {

    val mockConfigReader = createMockConfigReader(radarrRootFolder = Some("//data3"))
    val mockHttpClient   = createMockHttpClient()

    val config = ConfigurationUtils.create(mockConfigReader, mockHttpClient).unsafeRunSync()
    noException should be thrownBy config
    config.radarrConfiguration.value.radarrRootFolder shouldBe "/data3"
  }

  it should "throw an error if the radarr root folder provided can't be found" in {

    val mockConfigReader = createMockConfigReader(radarrRootFolder = Some("/unknown"))
    val mockHttpClient   = createMockHttpClient()

    an[IllegalArgumentException] should be thrownBy ConfigurationUtils
      .create(mockConfigReader, mockHttpClient)
      .unsafeRunSync()
  }

  it should "work even if quality profiles are multiple words" in {

    val mockConfigReader = createMockConfigReader(qualityProfile = Some("HD - 720p/1080p"))
    val mockHttpClient   = createMockHttpClient()

    val config = ConfigurationUtils.create(mockConfigReader, mockHttpClient).unsafeRunSync()
    noException should be thrownBy config
    config.sonarrConfiguration.value.sonarrQualityProfileId shouldBe 7
    config.radarrConfiguration.value.radarrQualityProfileId shouldBe 7
  }

  it should "fetch a tag from Sonarr/Radarr" in {

    val mockConfigReader = createMockConfigReader(tags = Some("test-tag"))
    val mockHttpClient   = createMockHttpClient()

    val config = ConfigurationUtils.create(mockConfigReader, mockHttpClient).unsafeRunSync()
    noException should be thrownBy config
    config.sonarrConfiguration.value.sonarrTagIds shouldBe Set(3)
    config.radarrConfiguration.value.radarrTagIds shouldBe Set(3)
  }

  private def createMockConfigReader(
      sonarrApiKey: Option[String] = Some("sonarr-api-key"),
      sonarrRootFolder: Option[String] = None,
      radarrRootFolder: Option[String] = None,
      radarrApiKey: Option[String] = Some("radarr-api-key"),
      plexWatchlist1: Option[String] = None,
      plexWatchlist2: Option[String] = None,
      plexToken: Option[String] = Some("test-token"),
      qualityProfile: Option[String] = None,
      tags: Option[String] = None,
      animeRootFolder: Option[String] = None,
      animeQualityProfile: Option[String] = None,
      friendsInclude: Option[String] = None,
      friendsExclude: Option[String] = None,
      perUserTags: Option[String] = None,
      fullSyncInterval: Option[String] = None
  ): ConfigurationReader = {
    val unset = None

    val mockConfigReader = mock[ConfigurationReader]
    (mockConfigReader.getConfigOption _).expects(Keys.intervalSeconds).returning(unset).anyNumberOfTimes()
    (mockConfigReader.getConfigOption _).expects(Keys.sonarrBaseUrl).returning(unset).anyNumberOfTimes()
    (mockConfigReader.getConfigOption _).expects(Keys.sonarrApiKey).returning(sonarrApiKey).anyNumberOfTimes()
    (mockConfigReader.getConfigOption _).expects(Keys.sonarrQualityProfile).returning(qualityProfile).anyNumberOfTimes()
    (mockConfigReader.getConfigOption _).expects(Keys.sonarrRootFolder).returning(sonarrRootFolder).anyNumberOfTimes()
    (mockConfigReader.getConfigOption _).expects(Keys.sonarrBypassIgnored).returning(unset).anyNumberOfTimes()
    (mockConfigReader.getConfigOption _).expects(Keys.radarrBaseUrl).returning(unset).anyNumberOfTimes()
    (mockConfigReader.getConfigOption _).expects(Keys.radarrApiKey).returning(radarrApiKey).anyNumberOfTimes()
    (mockConfigReader.getConfigOption _).expects(Keys.radarrQualityProfile).returning(qualityProfile).anyNumberOfTimes()
    (mockConfigReader.getConfigOption _).expects(Keys.radarrRootFolder).returning(radarrRootFolder).anyNumberOfTimes()
    (mockConfigReader.getConfigOption _).expects(Keys.radarrBypassIgnored).returning(unset).anyNumberOfTimes()
    (mockConfigReader.getConfigOption _).expects(Keys.plexWatchlist1).returning(plexWatchlist1).anyNumberOfTimes()
    (mockConfigReader.getConfigOption _).expects(Keys.plexWatchlist2).returning(plexWatchlist2).anyNumberOfTimes()
    (mockConfigReader.getConfigOption _).expects(Keys.sonarrSeasonMonitoring).returning(unset).anyNumberOfTimes()
    (mockConfigReader.getConfigOption _).expects(Keys.plexToken).returning(plexToken).anyNumberOfTimes()
    (mockConfigReader.getConfigOption _).expects(Keys.skipFriendSync).returning(unset).anyNumberOfTimes()
    (mockConfigReader.getConfigOption _).expects(Keys.sonarrTags).returning(tags).anyNumberOfTimes()
    (mockConfigReader.getConfigOption _).expects(Keys.radarrTags).returning(tags).anyNumberOfTimes()
    (mockConfigReader.getConfigOption _).expects(Keys.radarrAvailability).returning(unset).anyNumberOfTimes()
    (mockConfigReader.getConfigOption _).expects(Keys.sonarrAnimeRootFolder).returning(animeRootFolder).anyNumberOfTimes()
    (mockConfigReader.getConfigOption _)
      .expects(Keys.sonarrAnimeQualityProfile)
      .returning(animeQualityProfile)
      .anyNumberOfTimes()
    (mockConfigReader.getConfigOption _).expects(Keys.friendsInclude).returning(friendsInclude).anyNumberOfTimes()
    (mockConfigReader.getConfigOption _).expects(Keys.friendsExclude).returning(friendsExclude).anyNumberOfTimes()
    (mockConfigReader.getConfigOption _).expects(Keys.perUserTags).returning(perUserTags).anyNumberOfTimes()
    (mockConfigReader.getConfigOption _).expects(Keys.fullSyncInterval).returning(fullSyncInterval).anyNumberOfTimes()
    (mockConfigReader.getConfigOption _).expects(Keys.radarrSkipUnreleased).returning(unset).anyNumberOfTimes()
    (mockConfigReader.getConfigOption _).expects(Keys.metricsEnabled).returning(unset).anyNumberOfTimes()
    (mockConfigReader.getConfigOption _).expects(Keys.metricsPort).returning(unset).anyNumberOfTimes()
    (mockConfigReader.getConfigOption _).expects(Keys.runOnce).returning(unset).anyNumberOfTimes()
    // Optional settings (instance lists, routing, notifications, Jellyfin/Emby) are not configured
    (mockConfigReader.getConfigOption _)
      .expects(where((key: String) => !ExplicitKeys.contains(key)))
      .returning(unset)
      .anyNumberOfTimes()
    mockConfigReader
  }

  private def createMockHttpClient(
      languageProfileResponse: Either[Throwable, Json] =
        parse(Source.fromResource("sonarr-language-profile.json").getLines().mkString("\n")),
      qualityProfileResponse: Either[Throwable, Json] =
        parse(Source.fromResource("quality-profile.json").getLines().mkString("\n")),
      sonarrHealthResponse: IO[Either[Throwable, Json]] = IO.pure(Right(Json.Null)),
      unreachableFallback: Boolean = false
  ): HttpClient = {
    val mockHttpClient = mock[HttpClient]
    (mockHttpClient.httpRequest _)
      .expects(
        Method.GET,
        Uri.unsafeFromString("http://localhost:8989").withPath(Uri.Path.unsafeFromString("/api/v3/health")),
        Some("sonarr-api-key"),
        None
      )
      .returning(sonarrHealthResponse)
      .anyNumberOfTimes()
    (mockHttpClient.httpRequest _)
      .expects(
        Method.GET,
        Uri.unsafeFromString("http://localhost:7878").withPath(Uri.Path.unsafeFromString("/api/v3/health")),
        Some("radarr-api-key"),
        None
      )
      .returning(IO.pure(Right(Json.Null)))
      .anyNumberOfTimes()
    (mockHttpClient.httpRequest _)
      .expects(
        Method.GET,
        Uri.unsafeFromString("http://localhost:8989").withPath(Uri.Path.unsafeFromString("/api/v3/qualityprofile")),
        Some("sonarr-api-key"),
        None
      )
      .returning(IO.pure(qualityProfileResponse))
      .anyNumberOfTimes()
    (mockHttpClient.httpRequest _)
      .expects(
        Method.GET,
        Uri.unsafeFromString("http://localhost:8989").withPath(Uri.Path.unsafeFromString("/api/v3/languageprofile")),
        Some("sonarr-api-key"),
        None
      )
      .returning(IO.pure(languageProfileResponse))
      .anyNumberOfTimes()
    (mockHttpClient.httpRequest _)
      .expects(
        Method.GET,
        Uri.unsafeFromString("http://localhost:7878").withPath(Uri.Path.unsafeFromString("/api/v3/qualityprofile")),
        Some("radarr-api-key"),
        None
      )
      .returning(IO.pure(qualityProfileResponse))
      .anyNumberOfTimes()
    (mockHttpClient.httpRequest _)
      .expects(
        Method.GET,
        Uri.unsafeFromString("http://localhost:8989").withPath(Uri.Path.unsafeFromString("/api/v3/rootFolder")),
        Some("sonarr-api-key"),
        None
      )
      .returning(IO.pure(parse(Source.fromResource("rootFolder.json").getLines().mkString("\n"))))
      .anyNumberOfTimes()
    (mockHttpClient.httpRequest _)
      .expects(
        Method.GET,
        Uri.unsafeFromString("http://localhost:7878").withPath(Uri.Path.unsafeFromString("/api/v3/rootFolder")),
        Some("radarr-api-key"),
        None
      )
      .returning(IO.pure(parse(Source.fromResource("rootFolder.json").getLines().mkString("\n"))))
      .anyNumberOfTimes()
    (mockHttpClient.httpRequest _)
      .expects(
        Method.POST,
        Uri.unsafeFromString(
          "https://discover.provider.plex.tv/rss?X-Plex-Token=test-token&X-Plex-Client-Identifier=watchlistarr"
        ),
        None,
        Some(parse("""{"feedType": "watchlist"}""").getOrElse(Json.Null))
      )
      .returning(IO.pure(parse(Source.fromResource("rss-feed-generated.json").getLines().mkString("\n"))))
      .anyNumberOfTimes()
    (mockHttpClient.httpRequest _)
      .expects(
        Method.POST,
        Uri.unsafeFromString(
          "https://discover.provider.plex.tv/rss?X-Plex-Token=test-token&X-Plex-Client-Identifier=watchlistarr"
        ),
        None,
        Some(parse("""{"feedType": "friendsWatchlist"}""").getOrElse(Json.Null))
      )
      .returning(IO.pure(parse(Source.fromResource("rss-feed-generated.json").getLines().mkString("\n"))))
      .anyNumberOfTimes()
    (mockHttpClient.httpRequest _)
      .expects(
        Method.POST,
        Uri.unsafeFromString("http://localhost:8989").withPath(Uri.Path.unsafeFromString("/api/v3/tag")),
        Some("sonarr-api-key"),
        *
      )
      .returning(IO.pure(parse(Source.fromResource("tag-response.json").getLines().mkString("\n"))))
      .anyNumberOfTimes()
    (mockHttpClient.httpRequest _)
      .expects(
        Method.POST,
        Uri.unsafeFromString("http://localhost:7878").withPath(Uri.Path.unsafeFromString("/api/v3/tag")),
        Some("radarr-api-key"),
        *
      )
      .returning(IO.pure(parse(Source.fromResource("tag-response.json").getLines().mkString("\n"))))
      .anyNumberOfTimes()
    if (unreachableFallback)
      (mockHttpClient.httpRequest _)
        .expects(*, *, *, *)
        .returning(IO.pure(Left(new ConnectException("Connection refused"))))
        .anyNumberOfTimes()
    mockHttpClient
  }
}
