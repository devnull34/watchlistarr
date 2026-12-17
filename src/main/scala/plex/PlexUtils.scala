package plex

import cats.data.EitherT
import cats.effect.IO
import cats.syntax.all._
import com.github.blemale.scaffeine.{Cache, Scaffeine}
import configuration.PlexConfiguration
import http.{HttpClient, HttpError}
import io.circe.Json
import io.circe.generic.extras
import io.circe.generic.extras.auto._
import io.circe.syntax.EncoderOps
import model.{GraphQLQuery, Item}
import org.http4s.{Method, Uri}
import org.slf4j.LoggerFactory

import scala.concurrent.duration._
import scala.util.Random

trait PlexUtils {

  private val logger = LoggerFactory.getLogger(getClass)

  implicit val customConfig: extras.Configuration =
    extras.Configuration.default.withDefaults

  /** Plex metadata key (`/library/metadata/<ratingKey>`) -> resolved item, so the periodic full sync does not re-fetch
    * the metadata of every watchlisted item each cycle. `None` = Plex has no metadata for that key. Transient errors
    * are not cached. Bounded to 5,000 entries (large friend lists) for 24h.
    */
  private val metadataCache: Cache[String, Option[Item]] =
    Scaffeine().expireAfterWrite(24.hours).maximumSize(5000).build[String, Option[Item]]()

  /** Concurrent Plex metadata requests for cache misses. */
  private val MetadataParallelism = 4

  def clearMetadataCache(): Unit = metadataCache.invalidateAll()

  protected def fetchWatchlistFromRss(client: HttpClient)(url: Uri): IO[Set[Item]] = {
    val jsonFormatUrl = url.withQueryParam("format", "json")

    client.httpRequest(Method.GET, jsonFormatUrl).map {
      case Left(HttpError(s, _, _, _)) if s.code == 500 =>
        logger.debug(s"Unable to fetch watchlist from Plex, see https://github.com/nylonee/watchlistarr/issues/161")
        Set.empty
      case Left(err) =>
        logger.warn(s"Unable to fetch watchlist from Plex: $err")
        Set.empty
      case Right(json) =>
        logger.debug("Found Json from Plex watchlist, attempting to decode")
        json.as[Watchlist].map(_.items).getOrElse {
          logger.warn("Unable to fetch watchlist from Plex - decoding failure")
          Set.empty
        }
    }
  }

  protected def fetchRssWatchlists(client: HttpClient)(config: PlexConfiguration): IO[Set[Item]] =
    config.plexWatchlistUrls.toList.traverse(fetchWatchlistFromRss(client)).map(_.flatten.toSet)

  protected def ping(client: HttpClient)(config: PlexConfiguration): IO[Unit] =
    config.plexTokens.toList.zipWithIndex.traverse_ { case (token, index) =>
      val url = Uri
        .unsafeFromString("https://plex.tv/api/v2/ping")
        .withQueryParam("X-Plex-Token", token)
        .withQueryParam("X-Plex-Client-Identifier", "watchlistarr")

      client.httpRequest(Method.GET, url).map {
        case Right(_) => logger.info(s"Pinged plex.tv to update access token expiry")
        case Left(err) => logger.warn(tokenFailure(index, "token expiry ping", err))
      }
    }

  /** Pre-checks configured Plex tokens against `plex.tv/api/v2/user`. Returns `false` if all configured tokens are
    * rejected with 401/403 (and logs an actionable error without exposing token values).
    */
  protected def checkTokens(client: HttpClient)(config: PlexConfiguration): IO[Boolean] =
    if (config.plexTokens.isEmpty) IO.pure(true)
    else
      config.plexTokens.toList.zipWithIndex
        .traverse { case (token, index) =>
          val url = Uri
            .unsafeFromString("https://plex.tv/api/v2/user")
            .withQueryParam("X-Plex-Token", token)
            .withQueryParam("X-Plex-Client-Identifier", "watchlistarr")

          client.httpRequest(Method.GET, url).map {
            case Right(_) => true
            case Left(HttpError(status, _, _, _)) if status.code == 401 || status.code == 403 =>
              logger.error(
                s"Plex token #${index + 1} is expired or revoked (HTTP ${status.code}). " +
                  "Refresh PLEX_TOKEN in your environment or config.yaml and restart or wait for hot-reload."
              )
              false
            case Left(err) =>
              logger.warn(s"Plex token pre-check failed for token #${index + 1} (transient error): $err")
              true
          }
        }
        .map(_.exists(identity))

  /** Watchlists of every configured token. A failing token (e.g. expired) is logged and skipped. */
  protected def getSelfWatchlist(config: PlexConfiguration, client: HttpClient): IO[Set[Item]] =
    config.plexTokens.toList.zipWithIndex
      .traverse { case (token, index) =>
        getSelfWatchlistPage(client, token, containerStart = 0).value.flatMap {
          case Right(items) => IO.pure(items)
          case Left(err)    => IO(logger.warn(tokenFailure(index, "watchlist", err))).as(Set.empty[Item])
        }
      }
      .map(_.flatten.toSet)

  private def getSelfWatchlistPage(
      client: HttpClient,
      token: String,
      containerStart: Int
  ): EitherT[IO, Throwable, Set[Item]] = {
    val containerSize = 100
    val url = Uri
      .unsafeFromString("https://discover.provider.plex.tv/library/sections/watchlist/all")
      .withQueryParam("X-Plex-Token", token)
      .withQueryParam("X-Plex-Container-Start", containerStart)
      .withQueryParam("X-Plex-Container-Size", containerSize)

    for {
      response       <- EitherT(client.httpRequest(Method.GET, url))
      tokenWatchlist <- EitherT.fromEither[IO](response.as[TokenWatchlist]).leftMap(err => new Throwable(err))
      result         <- EitherT.liftF(resolveItems(client, token)(tokenWatchlist.MediaContainer.Metadata))
      nextPage <-
        if (tokenWatchlist.MediaContainer.totalSize > containerStart + containerSize)
          EitherT.liftF[IO, Throwable, Unit](considerateDelay) >>
            getSelfWatchlistPage(client, token, containerStart + containerSize)
        else
          EitherT.pure[IO, Throwable](Set.empty[Item])
    } yield result ++ nextPage
  }

  /** Watchlists of all (allowed) friends, each item tagged with the friend's username. A failing friend (e.g. private
    * watchlist) is logged and skipped.
    */
  protected def getOthersWatchlist(config: PlexConfiguration, client: HttpClient): IO[Set[Item]] =
    for {
      friends <- getFriends(config, client)
      items <- friends.toList.traverse { case (friend, token) =>
        getWatchlistIdsForUser(client, token)(friend).value.flatMap {
          case Right(ids) =>
            resolveItems(client, token)(ids.toList).map(_.map(_.copy(users = Set(friend.username))))
          case Left(err) =>
            IO(
              logger.warn(
                s"Unable to fetch the watchlist of Plex friend '${friend.username}' (their watchlist visibility may " +
                  s"not be 'Friends Only' or 'Friends of Friends'), skipping: $err"
              )
            ).as(Set.empty[Item])
        }
      }
    } yield items.flatten.toSet

  /** Friends of every configured token, filtered by `plex.friends.include` / `plex.friends.exclude`. A failing token is
    * logged and skipped. A friend reachable through several tokens is only returned once.
    */
  protected def getFriends(config: PlexConfiguration, client: HttpClient): IO[Set[(User, String)]] = {
    val url = Uri.unsafeFromString("https://community.plex.tv/api")
    val query = GraphQLQuery("""query GetAllFriends {
        |        allFriendsV2 {
        |          user {
        |            id
        |            username
        |          }
        |        }
        |      }""".stripMargin)

    config.plexTokens.toList.zipWithIndex
      .traverse { case (token, index) =>
        client.httpRequest(Method.POST, url, Some(token), Some(query.asJson)).map {
          case Left(err) =>
            logger.warn(tokenFailure(index, "friends", err))
            List.empty
          case Right(json) =>
            json.as[Users] match {
              case Right(users) => users.data.allFriendsV2.map(f => (f.user, token))
              case Left(err) =>
                logger.warn(s"Unable to decode friends for Plex token #${index + 1}: $err")
                List.empty
            }
        }
      }
      .map { all =>
        val (allowed, filtered) = all.flatten.distinctBy(_._1.id).partition { case (u, _) => config.isFriendAllowed(u.username) }
        if (filtered.nonEmpty)
          logger.debug(s"Skipping Plex friends excluded by configuration: ${filtered.map(_._1.username).mkString(", ")}")
        allowed.toSet
      }
  }

  protected def getWatchlistIdsForUser(client: HttpClient, token: String)(
      user: User,
      page: Option[String] = None
  ): EitherT[IO, Throwable, Set[TokenWatchlistItem]] = {
    val url = Uri.unsafeFromString("https://community.plex.tv/api")

    val query = GraphQLQuery(
      """query GetWatchlistHub ($uuid: ID = "", $first: PaginationInt !, $after: String) {
                        user(id: $uuid) {
                          watchlist(first: $first, after: $after) {
                            nodes {
                            ...itemFields
                            }
                            pageInfo {
                              hasNextPage
                              endCursor
                            }
                          }
                        }
                      }
                        fragment itemFields on MetadataItem {
                        id
                        title
                        type
                      }""".stripMargin,
      Some(
        Json.fromFields(
          List("first" -> Json.fromInt(100)) ++ page.map(c => "after" -> Json.fromString(c)) :+
            ("uuid" -> Json.fromString(user.id))
        )
      )
    )

    for {
      responseJson <- EitherT(client.httpRequest(Method.POST, url, Some(token), Some(query.asJson)))
      watchlist    <- EitherT.fromEither[IO](responseJson.as[TokenWatchlistFriend]).leftMap(new Throwable(_))
      pageInfo = watchlist.data.user.watchlist.pageInfo
      extraContent <-
        if (pageInfo.hasNextPage && pageInfo.endCursor.nonEmpty)
          EitherT.liftF[IO, Throwable, Unit](considerateDelay) >>
            getWatchlistIdsForUser(client, token)(user, pageInfo.endCursor)
        else
          EitherT.pure[IO, Throwable](Set.empty[TokenWatchlistItem])
    } yield watchlist.data.user.watchlist.nodes.map(_.toTokenWatchlistItem).toSet ++ extraContent
  }

  // We should be considerate with the Plex servers when paginating
  private def considerateDelay: IO[Unit] = IO(Random.nextInt(11)).flatMap(s => IO.sleep(3.seconds + s.seconds))

  // We don't have all the information available in the watchlist, so we need additional (cached) calls to Plex
  // Cache hits are answered directly; misses are fetched with bounded parallelism.
  private def resolveItems(client: HttpClient, token: String)(items: List[TokenWatchlistItem]): IO[Set[Item]] =
    IO.parTraverseN(MetadataParallelism)(items.distinctBy(i => cleanKey(i.key)))(resolveItem(client, token)).map(_.flatten.toSet)

  private def resolveItem(client: HttpClient, token: String)(i: TokenWatchlistItem): IO[Option[Item]] = {
    val key = cleanKey(i.key)
    IO(metadataCache.getIfPresent(key)).flatMap {
      case Some(cached) => IO.pure(cached)
      case None =>
        fetchMetadata(client, token, key)(i).value.flatMap {
          case Right(item) => IO(metadataCache.put(key, item)).as(item)
          case Left(err) =>
            IO(logger.warn(s"Found item \"${i.title}\" on the watchlist, but cannot find it in Plex's database: $err"))
              .as(None)
        }
    }
  }

  private def fetchMetadata(client: HttpClient, token: String, key: String)(
      i: TokenWatchlistItem
  ): EitherT[IO, Throwable, Option[Item]] = {
    val url = Uri
      .unsafeFromString(s"https://discover.provider.plex.tv$key")
      .withQueryParam("X-Plex-Token", token)

    for {
      response <- EitherT(client.httpRequest(Method.GET, url))
      result   <- EitherT.fromEither[IO](response.as[TokenWatchlist]).leftMap(err => new Throwable(err))
      metadata = result.MediaContainer.Metadata
    } yield
      if (metadata.isEmpty) None
      else
        Some(
          Item(
            i.title,
            metadata.flatMap(_.Guid.map(_.id)).distinct,
            i.`type`,
            genres = metadata.flatMap(_.Genre.map(_.tag)).distinct,
            year = i.year.orElse(metadata.flatMap(_.year).headOption)
          )
        )
  }

  private def tokenFailure(index: Int, what: String, err: Throwable): String = err match {
    case HttpError(status, _, _, _) if status.code == 401 =>
      s"Plex token #${index + 1} was rejected (401 Unauthorized) while fetching $what: the token is invalid or " +
        "expired, generate a new one. Skipping this token"
    case other =>
      s"Unable to fetch $what for Plex token #${index + 1}, skipping this token: $other"
  }

  private def cleanKey(path: String): String =
    if (path.endsWith("/children")) path.dropRight(9) else path
}
