package http

import cats.data.EitherT
import cats.effect.IO
import cats.syntax.all._
import io.circe.{Decoder, Json}
import model.Outcome
import org.http4s.{Method, Uri}
import org.slf4j.LoggerFactory

/** Shared HTTP/JSON helpers for the Sonarr/Radarr v3 APIs. */
object ArrClient {

  private val logger = LoggerFactory.getLogger(getClass)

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

  /** Resolves tag labels to tag ids. `POST /api/v3/tag` returns the existing tag when the label already exists, so this
    * both looks up and creates tags. Failures are logged and the tag is skipped.
    */
  def ensureTags(client: HttpClient)(baseUrl: Uri, apiKey: String, labels: Set[String]): IO[Set[Int]] =
    labels.toList
      .traverse { label =>
        post(client)(baseUrl, apiKey, "tag")(Json.obj("label" -> Json.fromString(label))).value.map {
          case Right(json) => json.hcursor.get[Int]("id").toOption
          case Left(err) =>
            logger.warn(s"Unable to resolve tag '$label': $err")
            None
        }
      }
      .map(_.flatten.toSet)

  /** *arr tag labels only allow lowercase letters, digits and dashes. */
  def tagLabel(name: String): String =
    name.toLowerCase.replaceAll("[^a-z0-9-]+", "-").replaceAll("-{2,}", "-").stripPrefix("-").stripSuffix("-")

  /** Maps the result of an add request to an [[model.Outcome]]. A 400 "already been added" validation error (another sync or
    * user added it first) is treated as present rather than as a failure.
    */
  def addOutcome(app: String, description: String)(result: Either[Throwable, Json]): Outcome = result match {
    case Right(_) =>
      logger.info(s"Sent $description to $app")
      Outcome.Done
    case Left(err) if isAlreadyAdded(err) =>
      logger.debug(s"$app already has $description")
      Outcome.Present
    case Left(err) =>
      logger.warn(s"$app rejected $description: $err")
      Outcome.Failed
  }

  private def isAlreadyAdded(err: Throwable): Boolean = err match {
    case HttpError(status, _, _, body) => status.code == 400 && body.toLowerCase.contains("already been added")
    case _                             => false
  }
}
