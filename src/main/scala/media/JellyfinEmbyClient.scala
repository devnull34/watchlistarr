package media

import cats.effect.IO
import cats.syntax.all._
import configuration.MediaServerConfig
import io.circe.{Decoder, Json}
import model.Item
import org.http4s.circe._
import org.http4s.client.Client
import org.http4s.{Header, Method, Request, Uri}
import org.slf4j.LoggerFactory
import org.typelevel.ci.CIString

/** A Jellyfin/Emby user. */
final case class MediaServerUser(id: String, name: String)

object MediaServerUser {
  implicit val decoder: Decoder[MediaServerUser] = Decoder.forProduct2("Id", "Name")(MediaServerUser.apply)
}

/** A favorited library item as returned by `/Users/{id}/Items`. */
private[media] final case class MediaServerItem(
    name: String,
    itemType: String,
    year: Option[Int],
    providerIds: Map[String, String],
    genres: List[String]
)

private[media] object MediaServerItem {
  implicit val decoder: Decoder[MediaServerItem] = Decoder.instance { c =>
    for {
      name        <- c.get[String]("Name")
      itemType    <- c.get[String]("Type")
      year        <- c.get[Option[Int]]("ProductionYear")
      providerIds <- c.get[Option[Map[String, Option[String]]]]("ProviderIds")
      genres      <- c.get[Option[List[String]]]("Genres")
    } yield MediaServerItem(
      name,
      itemType,
      year,
      providerIds.getOrElse(Map.empty).collect { case (k, Some(v)) if v.trim.nonEmpty => k -> v.trim },
      genres.getOrElse(Nil)
    )
  }
}

/** Reads user favorites from Jellyfin and Emby (both expose the same API) and converts them into [[model.Item]]s. */
final class JellyfinEmbyClient(client: Client[IO]) {

  private val logger = LoggerFactory.getLogger(getClass)

  /** `GET /Users`: every user on the server. */
  def fetchUsers(baseUrl: Uri, apiKey: String): IO[List[MediaServerUser]] =
    getJson(baseUrl / "Users", apiKey).flatMap(json => IO.fromEither(json.as[List[MediaServerUser]]))

  /** Favorite movies and series of every selected user (`server.users`, empty = all). A failing user is logged and
    * skipped; failing to list users fails the whole call.
    */
  def fetchFavorites(server: MediaServerConfig): IO[List[Item]] =
    fetchUsers(server.baseUrl, server.apiKey).flatMap { users =>
      users.filter(u => server.includesUser(u.name)).flatTraverse { user =>
        fetchUserFavorites(server, user).handleErrorWith { err =>
          IO(logger.warn(s"Unable to fetch ${server.serverType} favorites of '${user.name}' on ${server.name}: $err"))
            .as(List.empty[Item])
        }
      }
    }

  private def fetchUserFavorites(server: MediaServerConfig, user: MediaServerUser): IO[List[Item]] = {
    val uri = (server.baseUrl / "Users" / user.id / "Items")
      .withQueryParam("Filters", "IsFavorite")
      .withQueryParam("Recursive", "true")
      .withQueryParam("IncludeItemTypes", "Movie,Series")
      .withQueryParam("Fields", "ProviderIds,ProductionYear,Genres")

    getJson(uri, server.apiKey)
      .flatMap(json => IO.fromEither(json.hcursor.getOrElse[List[MediaServerItem]]("Items")(Nil)))
      .map(_.flatMap(JellyfinEmbyClient.toItem(server.serverType, user.name)))
  }

  private def getJson(uri: Uri, apiKey: String): IO[Json] =
    client.expect[Json](
      Request[IO](Method.GET, uri).putHeaders(
        Header.Raw(CIString("Authorization"), s"""MediaBrowser Token="$apiKey""""),
        Header.Raw(CIString("X-Emby-Token"), apiKey),
        Header.Raw(CIString("Accept"), "application/json")
      )
    )
}

object JellyfinEmbyClient {

  private val Categories = Map("movie" -> "movie", "series" -> "show")

  private val ProviderPrefixes = List("Imdb" -> "imdb://", "Tmdb" -> "tmdb://", "Tvdb" -> "tvdb://")

  /** Maps a Jellyfin/Emby item to an [[Item]]; unsupported types (anything but `Movie`/`Series`) yield `None`. */
  private[media] def toItem(source: String, userName: String)(item: MediaServerItem): Option[Item] =
    Categories.get(item.itemType.toLowerCase).map { category =>
      val ids = item.providerIds.map { case (k, v) => k.toLowerCase -> v }
      Item(
        title = item.name,
        guids = ProviderPrefixes.flatMap { case (key, prefix) => ids.get(key.toLowerCase).map(prefix + _) },
        category = category,
        genres = item.genres,
        users = Set(userName),
        year = item.year,
        source = source
      )
    }
}
