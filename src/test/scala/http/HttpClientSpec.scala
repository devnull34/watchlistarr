package http

import cats.effect.{IO, Ref}
import cats.effect.unsafe.implicits.global
import io.circe.Json
import org.http4s.circe._
import org.http4s.client.{Client, UnexpectedStatus}
import org.http4s.dsl.io._
import org.http4s.{HttpRoutes, Method, Uri}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class HttpClientSpec extends AnyFlatSpec with Matchers {

  private def withCountingClient(test: (HttpClient, Ref[IO, Int]) => IO[Unit]): Unit =
    (for {
      calls <- Ref.of[IO, Int](0)
      routes = HttpRoutes.of[IO] {
        case GET -> Root / "fail" => calls.update(_ + 1) >> InternalServerError()
        case _                    => calls.update(_ + 1) >> Ok(Json.obj("ok" -> Json.True))
      }
      _ <- test(HttpClient.fromClient(Client.fromHttpApp(routes.orNotFound)), calls)
    } yield ()).unsafeRunSync()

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
        case Left(e: UnexpectedStatus) =>
          e.status.code shouldBe 500
          e.toString should not include "secret"
        case other => fail(s"Unexpected result $other")
      }
    }
  }
}
