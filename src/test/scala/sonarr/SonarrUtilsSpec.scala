package sonarr

import cats.effect.IO
import http.HttpClient
import cats.effect.unsafe.implicits.global
import io.circe.parser._
import model.Item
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
      Item(
        "The Secret Life of 4, 5 and 6 Year Olds",
        List("tt6620876", "tvdb://304746", "sonarr://76"),
        "show",
        Some(true)
      )
    )
    result.find(_.title == "Maternal") shouldBe Some(
      Item("Maternal", List("tt21636214", "tvdb://424724", "sonarr://70"), "show", Some(true))
    )
    // Check that exclusions are added
    result.find(_.title == "The Test") shouldBe Some(
      Item("The Test", List("tvdb://372848", "sonarr://1"), "show", None)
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

    result shouldBe Right(Set(Item("Excluded series tvdb 123", List("tvdb://123", "sonarr://4"), "show", None)))
  }

  it should "omit languageProfileId and send seasonFolder/monitored when adding a series to Sonarr v4+" in {
    val expected = parse("""{
      "title": "Test Show",
      "tvdbId": 372848,
      "qualityProfileId": 2,
      "rootFolderPath": "/tv",
      "monitored": true,
      "seasonFolder": true,
      "tags": [5],
      "addOptions": {"monitor": "all", "searchForCutoffUnmetEpisodes": true, "searchForMissingEpisodes": true}
    }""").toOption
    val mockClient = mock[HttpClient]
    (mockClient.httpRequest _)
      .expects(Method.POST, Uri.unsafeFromString("http://localhost:8989/api/v3/series"), Some("sonarr-api-key"), expected)
      .returning(IO.pure(parse("{}")))
      .once()

    addToSonarr(mockClient)(config(None))(testShow).unsafeRunSync() shouldBe true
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

    addToSonarr(mockClient)(config(Some(1)))(testShow).unsafeRunSync() shouldBe true
  }

  it should "delete a series using the Sonarr v3/v4 query parameters" in {
    val mockClient = mock[HttpClient]
    (mockClient.httpRequest _)
      .expects(
        Method.DELETE,
        Uri.unsafeFromString("http://localhost:8989/api/v3/series/76?deleteFiles=true&addImportListExclusion=false"),
        Some("sonarr-api-key"),
        None
      )
      .returning(IO.pure(Right(io.circe.Json.Null)))
      .once()

    deleteFromSonarr(mockClient, config(None), deleteFiles = true)(
      Item("Test Show", List("sonarr://76"), "show", Some(true))
    ).value.unsafeRunSync() shouldBe Right(())
  }

  private val testShow = Item("Test Show", List("tvdb://372848"), "show", None)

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
