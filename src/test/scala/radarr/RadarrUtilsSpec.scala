package radarr

import cats.effect.IO
import http.{HttpClient, HttpError}
import cats.effect.unsafe.implicits.global
import io.circe.parser._
import io.circe.Json
import model.{Item, Outcome}
import org.http4s.{Method, Status, Uri}
import org.scalamock.scalatest.MockFactory
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import scala.io.Source

class RadarrUtilsSpec extends AnyFlatSpec with Matchers with RadarrUtils with MockFactory {

  "RadarrUtils" should "successfully fetch a list of movies and exclusions from Radarr" in {
    val movieJsonStr      = Source.fromResource("radarr.json").getLines().mkString("\n")
    val exclusionsJsonStr = Source.fromResource("exclusions.json").getLines().mkString("\n")
    val mockClient        = mock[HttpClient]
    (mockClient.httpRequest _)
      .expects(
        Method.GET,
        Uri.unsafeFromString("http://localhost:7878").withPath(Uri.Path.unsafeFromString("/api/v3/movie")),
        Some("radarr-api-key"),
        None
      )
      .returning(IO.pure(parse(movieJsonStr)))
      .once()
    (mockClient.httpRequest _)
      .expects(
        Method.GET,
        Uri.unsafeFromString("http://localhost:7878").withPath(Uri.Path.unsafeFromString("/api/v3/exclusions")),
        Some("radarr-api-key"),
        None
      )
      .returning(IO.pure(parse(exclusionsJsonStr)))
      .once()

    val eitherResult =
      fetchMovies(mockClient)("radarr-api-key", Uri.unsafeFromString("http://localhost:7878"), false).value
        .unsafeRunSync()

    eitherResult shouldBe a[Right[_, _]]
    val result = eitherResult.getOrElse(Set.empty)
    result.size shouldBe 157
    result.find(_.title == "Moonlight") shouldBe Some(
      Item("Moonlight", List("imdb://tt4975722", "tmdb://376867"), "movie", year = Some(2016))
    )
    result.find(_.title == "Oculus") shouldBe Some(
      Item("Oculus", List("imdb://tt2388715", "tmdb://157547"), "movie", year = Some(2013))
    )
    // Check that exclusions are added
    result.find(_.title == "Monty Python and the Holy Grail") shouldBe Some(
      Item("Monty Python and the Holy Grail", List("tmdb://762"), "movie")
    )
  }

  it should "not fail when the list returned is empty" in {
    val mockClient = mock[HttpClient]
    (mockClient.httpRequest _)
      .expects(
        Method.GET,
        Uri.unsafeFromString("http://localhost:7878").withPath(Uri.Path.unsafeFromString("/api/v3/movie")),
        Some("radarr-api-key"),
        None
      )
      .returning(IO.pure(parse("[]")))
      .once()
    (mockClient.httpRequest _)
      .expects(
        Method.GET,
        Uri.unsafeFromString("http://localhost:7878").withPath(Uri.Path.unsafeFromString("/api/v3/exclusions")),
        Some("radarr-api-key"),
        None
      )
      .returning(IO.pure(parse("[]")))
      .once()

    val eitherResult =
      fetchMovies(mockClient)("radarr-api-key", Uri.unsafeFromString("http://localhost:7878"), false).value
        .unsafeRunSync()

    eitherResult shouldBe Right(Set.empty)
  }

  it should "decode Radarr exclusions with a null movieTitle" in {
    val mockClient = mock[HttpClient]
    (mockClient.httpRequest _)
      .expects(Method.GET, Uri.unsafeFromString("http://localhost:7878/api/v3/movie"), Some("radarr-api-key"), None)
      .returning(IO.pure(parse("[]")))
      .once()
    (mockClient.httpRequest _)
      .expects(Method.GET, Uri.unsafeFromString("http://localhost:7878/api/v3/exclusions"), Some("radarr-api-key"), None)
      .returning(IO.pure(parse("""[{"tmdbId": 99, "movieTitle": null, "movieYear": 0, "id": 7}]""")))
      .once()

    val result =
      fetchMovies(mockClient)("radarr-api-key", Uri.unsafeFromString("http://localhost:7878"), false).value
        .unsafeRunSync()

    result shouldBe Right(Set(Item("Excluded movie tmdb 99", List("tmdb://99"), "movie")))
  }

  it should "send monitored = true when adding a movie to Radarr v5+" in {
    val expected = parse("""{
      "title": "Test Movie",
      "tmdbId": 99,
      "qualityProfileId": 3,
      "rootFolderPath": "/movies",
      "monitored": true,
      "minimumAvailability": "released",
      "tags": [],
      "addOptions": {"searchForMovie": true}
    }""").toOption
    val mockClient = mock[HttpClient]
    (mockClient.httpRequest _)
      .expects(Method.POST, Uri.unsafeFromString("http://localhost:7878/api/v3/movie"), Some("radarr-api-key"), expected)
      .returning(IO.pure(parse("{}")))
      .once()

    addToRadarr(mockClient)(config, perUserTags = false)(testMovie).unsafeRunSync() shouldBe Outcome.Done
  }

  it should "treat a 400 'already been added' response as present" in {
    val mockClient = mock[HttpClient]
    (mockClient.httpRequest _)
      .expects(Method.POST, movieUri, Some("radarr-api-key"), *)
      .returning(
        IO.pure(Left(HttpError(Status.BadRequest, Method.POST, movieUri, """[{"errorMessage": "This movie has already been added"}]""")))
      )
      .once()

    addToRadarr(mockClient)(config, perUserTags = false)(testMovie).unsafeRunSync() shouldBe Outcome.Present
  }

  it should "report other errors as failures" in {
    val mockClient = mock[HttpClient]
    (mockClient.httpRequest _)
      .expects(Method.POST, movieUri, Some("radarr-api-key"), *)
      .returning(IO.pure(Left(HttpError(Status.BadRequest, Method.POST, movieUri, "Root folder does not exist"))))
      .once()

    addToRadarr(mockClient)(config, perUserTags = false)(testMovie).unsafeRunSync() shouldBe Outcome.Failed
  }

  it should "resolve and attach per-user tags" in {
    val mockClient = mock[HttpClient]
    (mockClient.httpRequest _)
      .expects(
        Method.POST,
        Uri.unsafeFromString("http://localhost:7878/api/v3/tag"),
        Some("radarr-api-key"),
        Some(Json.obj("label" -> Json.fromString("john-doe")))
      )
      .returning(IO.pure(parse("""{"label": "john-doe", "id": 42}""")))
      .once()
    (mockClient.httpRequest _)
      .expects(where { (m: Method, u: Uri, _: Option[String], p: Option[Json]) =>
        m == Method.POST && u == movieUri && p.exists(_.hcursor.get[List[Int]]("tags") == Right(List(42)))
      })
      .returning(IO.pure(parse("{}")))
      .once()

    addToRadarr(mockClient)(config, perUserTags = true)(testMovie.copy(users = Set("John Doe")))
      .unsafeRunSync() shouldBe Outcome.Done
  }

  private val movieUri  = Uri.unsafeFromString("http://localhost:7878/api/v3/movie")
  private val testMovie = Item("Test Movie", List("tmdb://99"), "movie")

  private val config = configuration.RadarrConfiguration(
    radarrBaseUrl = Uri.unsafeFromString("http://localhost:7878"),
    radarrApiKey = "radarr-api-key",
    radarrQualityProfileId = 3,
    radarrAvailability = Some("released"),
    radarrRootFolder = "/movies",
    radarrBypassIgnored = false,
    radarrTagIds = Set.empty
  )
}
