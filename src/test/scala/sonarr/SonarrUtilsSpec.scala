package sonarr

import cats.effect.IO
import http.HttpClient
import cats.effect.unsafe.implicits.global
import io.circe.parser._
import model.{Item, Outcome}
import org.http4s.{Method, Uri}
import org.scalamock.scalatest.MockFactory
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import scala.io.Source

class SonarrUtilsSpec extends AnyFlatSpec with Matchers with SonarrUtils with MockFactory {

  "SonarrUtils" should "successfully fetch a list of series and exclusions from Sonarr" in {
    val seriesJsonStr     = Source.fromResource("sonarr.json").getLines().mkString("\n")
    val exclusionsJsonStr = Source.fromResource("importlistexclusion.json").getLines().mkString("\n")
    val mockClient        = mock[HttpClient]
    (mockClient.httpRequest _)
      .expects(
        Method.GET,
        Uri.unsafeFromString("http://localhost:8989").withPath(Uri.Path.unsafeFromString("/api/v3/series")),
        Some("sonarr-api-key"),
        None
      )
      .returning(IO.pure(parse(seriesJsonStr)))
      .once()
    (mockClient.httpRequest _)
      .expects(
        Method.GET,
        Uri
          .unsafeFromString("http://localhost:8989")
          .withPath(Uri.Path.unsafeFromString("/api/v3/importlistexclusion")),
        Some("sonarr-api-key"),
        None
      )
      .returning(IO.pure(parse(exclusionsJsonStr)))
      .once()

    val eitherResult =
      fetchSeries(mockClient)("sonarr-api-key", Uri.unsafeFromString("http://localhost:8989"), false).value
        .unsafeRunSync()

    eitherResult shouldBe a[Right[_, _]]
    val result = eitherResult.getOrElse(Set.empty)
    result.size shouldBe 76
    result.find(_.title == "The Secret Life of 4, 5 and 6 Year Olds") shouldBe Some(
      Item("The Secret Life of 4, 5 and 6 Year Olds", List("imdb://tt6620876", "tvdb://304746"), "show", year = Some(2015))
    )
    result.find(_.title == "Maternal") shouldBe Some(
      Item("Maternal", List("imdb://tt21636214", "tvdb://424724"), "show", year = Some(2023))
    )
    // Check that exclusions are added
    result.find(_.title == "The Test") shouldBe Some(
      Item("The Test", List("tvdb://372848"), "show")
    )
  }

  it should "not fail when the list returned is empty" in {
    val mockClient = mock[HttpClient]
    (mockClient.httpRequest _)
      .expects(
        Method.GET,
        Uri.unsafeFromString("http://localhost:8989").withPath(Uri.Path.unsafeFromString("/api/v3/series")),
        Some("sonarr-api-key"),
        None
      )
      .returning(IO.pure(parse("[]")))
      .once()
    (mockClient.httpRequest _)
      .expects(
        Method.GET,
        Uri
          .unsafeFromString("http://localhost:8989")
          .withPath(Uri.Path.unsafeFromString("/api/v3/importlistexclusion")),
        Some("sonarr-api-key"),
        None
      )
      .returning(IO.pure(parse("[]")))
      .once()

    val eitherResult =
      fetchSeries(mockClient)("sonarr-api-key", Uri.unsafeFromString("http://localhost:8989"), false).value
        .unsafeRunSync()

    eitherResult shouldBe Right(Set.empty)
  }

  it should "decode Sonarr v4 import list exclusions with a null title" in {
    val mockClient = mock[HttpClient]
    (mockClient.httpRequest _)
      .expects(Method.GET, Uri.unsafeFromString("http://localhost:8989/api/v3/series"), Some("sonarr-api-key"), None)
      .returning(IO.pure(parse("[]")))
      .once()
    (mockClient.httpRequest _)
      .expects(
        Method.GET,
        Uri.unsafeFromString("http://localhost:8989/api/v3/importlistexclusion"),
        Some("sonarr-api-key"),
        None
      )
      .returning(IO.pure(parse("""[{"tvdbId": 123, "title": null, "id": 4}]""")))
      .once()

    val result =
      fetchSeries(mockClient)("sonarr-api-key", Uri.unsafeFromString("http://localhost:8989"), false).value
        .unsafeRunSync()

    result shouldBe Right(Set(Item("Excluded series tvdb 123", List("tvdb://123"), "show")))
  }

  it should "omit languageProfileId and send seasonFolder/monitored when adding a series to Sonarr v4+" in {
    val expected = parse("""{
      "title": "Test Show",
      "tvdbId": 372848,
      "qualityProfileId": 2,
      "rootFolderPath": "/tv",
      "monitored": true,
      "seasonFolder": true,
      "seriesType": "standard",
      "tags": [5],
      "addOptions": {"monitor": "all", "searchForCutoffUnmetEpisodes": true, "searchForMissingEpisodes": true}
    }""").toOption
    val mockClient = mock[HttpClient]
    (mockClient.httpRequest _)
      .expects(Method.POST, Uri.unsafeFromString("http://localhost:8989/api/v3/series"), Some("sonarr-api-key"), expected)
      .returning(IO.pure(parse("{}")))
      .once()

    addToSonarr(mockClient)(config(None), perUserTags = false)(testShow).unsafeRunSync() shouldBe Outcome.Done
  }

  it should "include languageProfileId when adding a series to Sonarr v3" in {
    val mockClient = mock[HttpClient]
    (mockClient.httpRequest _)
      .expects(
        where { (method: Method, uri: Uri, key: Option[String], payload: Option[io.circe.Json]) =>
          method == Method.POST && uri == Uri.unsafeFromString("http://localhost:8989/api/v3/series") &&
          key.contains("sonarr-api-key") &&
          payload.exists(_.hcursor.get[Int]("languageProfileId") == Right(1))
        }
      )
      .returning(IO.pure(parse("{}")))
      .once()

    addToSonarr(mockClient)(config(Some(1)), perUserTags = false)(testShow).unsafeRunSync() shouldBe Outcome.Done
  }

  it should "route anime to the anime root folder and quality profile with seriesType anime" in {
    val mockClient = mock[HttpClient]
    (mockClient.httpRequest _)
      .expects(where { (m: Method, u: Uri, _: Option[String], p: Option[io.circe.Json]) =>
        m == Method.POST && u == Uri.unsafeFromString("http://localhost:8989/api/v3/series") && p.exists { j =>
          val c = j.hcursor
          c.get[String]("seriesType") == Right("anime") && c.get[String]("rootFolderPath") == Right("/anime") &&
          c.get[Int]("qualityProfileId") == Right(9)
        }
      })
      .returning(IO.pure(parse("{}")))
      .once()

    val animeConfig = config(None).copy(sonarrAnimeRootFolder = Some("/anime"), sonarrAnimeQualityProfileId = Some(9))
    addToSonarr(mockClient)(animeConfig, perUserTags = false)(testShow.copy(genres = List("Animation", "Anime")))
      .unsafeRunSync() shouldBe Outcome.Done
  }

  it should "fall back to the default root folder and quality profile for anime when none are configured" in {
    val mockClient = mock[HttpClient]
    (mockClient.httpRequest _)
      .expects(where { (_: Method, _: Uri, _: Option[String], p: Option[io.circe.Json]) =>
        p.exists { j =>
          val c = j.hcursor
          c.get[String]("seriesType") == Right("anime") && c.get[String]("rootFolderPath") == Right("/tv") &&
          c.get[Int]("qualityProfileId") == Right(2)
        }
      })
      .returning(IO.pure(parse("{}")))
      .once()

    addToSonarr(mockClient)(config(None), perUserTags = false)(testShow.copy(genres = List("anime")))
      .unsafeRunSync() shouldBe Outcome.Done
  }

  private val testShow = Item("Test Show", List("tvdb://372848"), "show")

  private def config(languageProfileId: Option[Int]) = configuration.SonarrConfiguration(
    sonarrBaseUrl = Uri.unsafeFromString("http://localhost:8989"),
    sonarrApiKey = "sonarr-api-key",
    sonarrQualityProfileId = 2,
    sonarrRootFolder = "/tv",
    sonarrBypassIgnored = false,
    sonarrSeasonMonitoring = "all",
    sonarrLanguageProfileId = languageProfileId,
    sonarrTagIds = Set(5)
  )
}
