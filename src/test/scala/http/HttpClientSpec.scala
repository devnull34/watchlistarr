package http

import cats.effect.{IO, Ref}
import cats.effect.unsafe.implicits.global
import io.circe.Json
import org.http4s.circe._
import org.http4s.client.Client
import org.http4s.dsl.io._
import org.http4s.headers.Location
import org.http4s.{HttpRoutes, Method, Request, Uri}
import org.typelevel.ci.CIString
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class HttpClientSpec extends AnyFlatSpec with Matchers {

  private def withCountingClient(test: (HttpClient, Ref[IO, Int]) => IO[Unit]): Unit =
    (for {
      calls <- Ref.of[IO, Int](0)
      routes = HttpRoutes.of[IO] {
        case GET -> Root / "fail"       => calls.update(_ + 1) >> InternalServerError()
        case POST -> Root / "validate"  => calls.update(_ + 1) >> BadRequest("This movie has already been added")
        case req @ GET -> Root / "echo" => calls.update(_ + 1) >> Ok(echoHeaders(req))
        case GET -> Root / "redirect-other" =>
          calls.update(_ + 1) >> TemporaryRedirect(Location(Uri.unsafeFromString("http://other.example/echo")))
        case GET -> Root / "redirect-same" =>
          calls.update(_ + 1) >> TemporaryRedirect(Location(Uri.unsafeFromString("http://localhost:8989/echo")))
        case _ => calls.update(_ + 1) >> Ok(Json.obj("ok" -> Json.True))
      }
      _ <- test(HttpClient.fromClient(Client.fromHttpApp(routes.orNotFound)), calls)
    } yield ()).unsafeRunSync()

  private def echoHeaders(req: Request[IO]): Json = {
    def header(name: String) = req.headers.get(CIString(name)).map(_.head.value).fold(Json.Null)(Json.fromString)
    Json.obj("apiKey" -> header("X-Api-Key"), "plexToken" -> header("X-Plex-Token"))
  }

  private def echo(apiKey: Option[String], plexToken: Option[String]): Either[Throwable, Json] = Right(
    Json.obj(
      "apiKey"    -> apiKey.fold(Json.Null)(Json.fromString),
      "plexToken" -> plexToken.fold(Json.Null)(Json.fromString)
    )
  )

  private val url = Uri.unsafeFromString("http://localhost/items?X-Plex-Token=secret")

  "HttpClient" should "serve repeated GETs from the short-lived cache" in withCountingClient { (client, calls) =>
    for {
      first  <- client.httpRequest(Method.GET, url)
      second <- client.httpRequest(Method.GET, url)
      n      <- calls.get
    } yield {
      first shouldBe Right(Json.obj("ok" -> Json.True))
      second shouldBe first
      n shouldBe 1
    }
  }

  it should "never cache POST requests" in withCountingClient { (client, calls) =>
    val body = Some(Json.obj("a" -> Json.fromInt(1)))
    for {
      _ <- client.httpRequest(Method.POST, url, None, body)
      _ <- client.httpRequest(Method.POST, url, None, body)
      n <- calls.get
    } yield n shouldBe 2
  }

  it should "not cache failures and must redact the Plex token from errors" in withCountingClient { (client, calls) =>
    val failing = Uri.unsafeFromString("http://localhost/fail?X-Plex-Token=secret")
    for {
      first  <- client.httpRequest(Method.GET, failing)
      second <- client.httpRequest(Method.GET, failing)
      n      <- calls.get
    } yield {
      n shouldBe 2
      second shouldBe a[Left[_, _]]
      first match {
        case Left(e: HttpError) =>
          e.status.code shouldBe 500
          e.toString should not include "secret"
        case other => fail(s"Unexpected result $other")
      }
    }
  }

  it should "keep the body of error responses" in withCountingClient { (client, _) =>
    client
      .httpRequest(Method.POST, Uri.unsafeFromString("http://localhost:7878/validate"), Some("k"), Some(Json.obj()))
      .map {
        case Left(HttpError(status, _, _, body)) =>
          status.code shouldBe 400
          body should include("already been added")
        case other => fail(s"Unexpected result $other")
      }
  }

  it should "send the key as X-Api-Key to *arr hosts and as X-Plex-Token to Plex hosts only" in withCountingClient {
    (client, _) =>
      for {
        arr  <- client.httpRequest(Method.GET, Uri.unsafeFromString("http://localhost:8989/echo"), Some("k"))
        plex <- client.httpRequest(Method.GET, Uri.unsafeFromString("https://community.plex.tv/echo"), Some("t"))
      } yield {
        arr shouldBe echo(apiKey = Some("k"), plexToken = None)
        plex shouldBe echo(apiKey = None, plexToken = Some("t"))
      }
  }

  it should "drop the API key when a redirect leaves the original host" in withCountingClient { (client, _) =>
    for {
      other <- client.httpRequest(Method.GET, Uri.unsafeFromString("http://localhost:8989/redirect-other"), Some("k"))
      same  <- client.httpRequest(Method.GET, Uri.unsafeFromString("http://localhost:8989/redirect-same"), Some("k"))
    } yield {
      other shouldBe echo(apiKey = None, plexToken = None)
      same shouldBe echo(apiKey = Some("k"), plexToken = None)
    }
  }

  "HttpClient.redact" should "remove Plex tokens and private RSS feed ids" in {
    HttpClient.redact(Uri.unsafeFromString("https://discover.provider.plex.tv/rss?X-Plex-Token=secret&a=b")).toString shouldBe
      "https://discover.provider.plex.tv/rss?a=b"
    HttpClient.redact(Uri.unsafeFromString("https://rss.plex.tv/0123-secret-feed?format=json")).toString shouldBe
      "https://rss.plex.tv/REDACTED?format=json"
  }

  it should "remove user info (basic-auth credentials) from URLs" in {
    HttpClient.redact(Uri.unsafeFromString("http://admin:hunter2@sonarr.local:8989/api/v3/series")).toString shouldBe
      "http://sonarr.local:8989/api/v3/series"
  }

  "HttpClient.RedirectSensitiveHeaders" should "cover every credential header sent by watchlistarr" in {
    HttpClient.RedirectSensitiveHeaders.map(_.toString.toLowerCase) shouldBe
      Set("x-api-key", "x-plex-token", "x-emby-token", "x-gotify-key", "access-token")
  }
}
