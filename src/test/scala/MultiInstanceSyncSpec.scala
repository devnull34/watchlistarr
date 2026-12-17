import cats.effect.{IO, Ref}
import cats.effect.unsafe.implicits.global
import configuration._
import http.HttpClient
import io.circe.Json
import model.Item
import notifications.Notifier
import org.http4s.{Method, Uri}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import scala.concurrent.duration._

class MultiInstanceSyncSpec extends AnyFlatSpec with Matchers {

  private def radarr(name: String, host: String, routing: InstanceRouting) = RadarrConfiguration(
    radarrBaseUrl = Uri.unsafeFromString(s"http://$host:7878"),
    radarrApiKey = s"$name-key",
    radarrQualityProfileId = 1,
    radarrAvailability = None,
    radarrRootFolder = "/movies",
    radarrBypassIgnored = true,
    radarrTagIds = Set.empty,
    name = name,
    routing = routing
  )

  private val jellyfin =
    MediaServerConfig("jellyfin", "jellyfin", Uri.unsafeFromString("http://jellyfin:8096"), "jf-key")

  private val config = Configuration(
    10.seconds,
    19.minutes,
    Nil,
    List(
      radarr("main", "radarr", InstanceRouting()),
      radarr("kids", "radarr-kids", InstanceRouting(genres = List("kids"), isDefault = false))
    ),
    PlexConfiguration(Set.empty, Set.empty, skipFriendSync = true),
    mediaServers = List(jellyfin)
  )

  private val favorites: PlexTokenSync.FavoritesFetcher = server =>
    IO.pure(
      List(
        Item("Family Film", List("tmdb://1"), "movie", genres = List("Kids"), users = Set("alice"), source = server.serverType),
        Item("Thriller", List("tmdb://2"), "movie", users = Set("bob"), source = server.serverType),
        Item("Already There", List("tmdb://3"), "movie", source = server.serverType),
        Item("Some Show", List("tvdb://9"), "show", source = server.serverType)
      )
    )

  /** Records POSTs per host; each library contains "Already There". */
  private final class RecordingClient(posts: Ref[IO, List[(String, Long)]]) extends HttpClient {
    def httpRequest(method: Method, url: Uri, apiKey: Option[String], payload: Option[Json]): IO[Either[Throwable, Json]] =
      (method, url.path.segments.lastOption.map(_.toString)) match {
        case (Method.GET, Some("movie")) =>
          IO.pure(Right(Json.arr(Json.obj("title" -> Json.fromString("Already There"), "tmdbId" -> Json.fromLong(3), "imdbId" -> Json.Null))))
        case (Method.POST, Some("movie")) =>
          val tmdb = payload.flatMap(_.hcursor.get[Long]("tmdbId").toOption).getOrElse(-1L)
          posts.update(_ :+ (url.host.map(_.value).getOrElse("") -> tmdb)).as(Right(Json.obj()))
        case other => IO.pure(Left(new RuntimeException(s"unexpected $other")))
      }
  }

  private final class RecordingNotifier(added: Ref[IO, List[(String, String)]]) extends Notifier {
    val enabled: Boolean = false
    def notifyItemAdded(item: Item, instanceName: String): IO[Unit] = added.update(_ :+ (item.title -> instanceName))
    def notifyError(context: String, detail: String): IO[Unit]      = IO.unit
    def notifyTokenExpired(serverType: String, detail: String): IO[Unit] = IO.unit
  }

  "PlexTokenSync.runFull" should "route Jellyfin favorites to the matching Radarr instance and notify per add" in {
    val run = for {
      posts <- Ref.of[IO, List[(String, Long)]](Nil)
      added <- Ref.of[IO, List[(String, String)]](Nil)
      ok    <- PlexTokenSync.runFull(config, new RecordingClient(posts), None, new RecordingNotifier(added), favorites)
      p     <- posts.get
      a     <- added.get
    } yield (ok, p, a)

    val (ok, posts, added) = run.unsafeRunSync()
    ok shouldBe true
    posts should contain theSameElementsAs List("radarr-kids" -> 1L, "radarr" -> 2L)
    added should contain theSameElementsAs List("Family Film" -> "kids", "Thriller" -> "main")
  }

  it should "send every item to the single legacy instance" in {
    val single = config.copy(radarrInstances = List(radarr("default", "radarr", InstanceRouting())))
    val posts = (for {
      posts <- Ref.of[IO, List[(String, Long)]](Nil)
      _     <- PlexTokenSync.runFull(single, new RecordingClient(posts), favorites = favorites)
      p     <- posts.get
    } yield p).unsafeRunSync()

    posts should contain theSameElementsAs List("radarr" -> 1L, "radarr" -> 2L)
  }

  it should "name the legacy 'default' instance by its host in notifications, never as 'default'" in {
    val single = config.copy(radarrInstances = List(radarr("default", "radarr-legacy", InstanceRouting())))
    val added = (for {
      posts <- Ref.of[IO, List[(String, Long)]](Nil)
      added <- Ref.of[IO, List[(String, String)]](Nil)
      _     <- PlexTokenSync.runFull(single, new RecordingClient(posts), None, new RecordingNotifier(added), favorites)
      a     <- added.get
    } yield a).unsafeRunSync()

    added.map(_._2).distinct shouldBe List("radarr-legacy:7878")
    added.map(_._2) should not contain "default"
  }
}
