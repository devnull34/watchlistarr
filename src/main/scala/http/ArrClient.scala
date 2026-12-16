package http

import cats.data.EitherT
import cats.effect.IO
import io.circe.{Decoder, Json}
import org.http4s.{MalformedMessageBodyFailure, Method, Uri}

/** Shared HTTP/JSON helpers for the Sonarr/Radarr v3 APIs. */
object ArrClient {

  def apiUri(baseUrl: Uri, endpoint: String): Uri = baseUrl / "api" / "v3" / endpoint

  def get[T: Decoder](client: HttpClient, app: String)(
      baseUrl: Uri,
      apiKey: String,
      endpoint: String
  ): EitherT[IO, Throwable, T] =
    EitherT(client.httpRequest(Method.GET, apiUri(baseUrl, endpoint), Some(apiKey)))
      .subflatMap(_.as[T].left.map(err => new Throwable(s"Unable to decode '$endpoint' response from $app: $err")))

  def post(client: HttpClient)(baseUrl: Uri, apiKey: String, endpoint: String)(
      payload: Json
  ): EitherT[IO, Throwable, Json] =
    EitherT(client.httpRequest(Method.POST, apiUri(baseUrl, endpoint), Some(apiKey), Some(payload)))

  /** `excludeParam` is the app-specific query flag controlling import-list exclusions (kept `false`). */
  def delete(client: HttpClient)(
      baseUrl: Uri,
      apiKey: String,
      endpoint: String,
      id: Long,
      deleteFiles: Boolean,
      excludeParam: String
  ): EitherT[IO, Throwable, Unit] = {
    val url = (apiUri(baseUrl, endpoint) / id)
      .withQueryParam("deleteFiles", deleteFiles)
      .withQueryParam(excludeParam, false)

    // *arr apps answer DELETE with an empty body, which is not valid JSON but still a success
    EitherT(client.httpRequest(Method.DELETE, url, Some(apiKey)))
      .recover { case _: MalformedMessageBodyFailure => Json.Null }
      .map(_ => ())
  }
}
