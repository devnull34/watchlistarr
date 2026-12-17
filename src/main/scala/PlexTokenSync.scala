import cats.data.EitherT
import cats.effect.{IO, Ref}
import cats.syntax.all._
import com.github.blemale.scaffeine.{Cache, Scaffeine}
import configuration.{Configuration, InstanceRouting, MediaServerConfig}
import http.HttpClient
import model.{Item, LibraryIndex, Outcome}
import monitoring.Metrics
import notifications.Notifier
import org.slf4j.LoggerFactory
import plex.PlexUtils
import radarr.RadarrUtils
import sonarr.SonarrUtils

import java.util.concurrent.atomic.AtomicReference
import scala.concurrent.duration._

object PlexTokenSync extends PlexUtils with SonarrUtils with RadarrUtils {

  private val logger = LoggerFactory.getLogger(getClass)

  /** Loads the favorites of one Jellyfin/Emby server, e.g. `JellyfinEmbyClient.fetchFavorites`. */
  type FavoritesFetcher = MediaServerConfig => IO[List[Item]]

  val NoFavorites: FavoritesFetcher = _ => IO.pure(Nil)

  /** How long a Plex token check is reused by the full sync and by the RSS sync. */
  private val TokenCheckMaxAgeFull = 2.minutes
  private val TokenCheckMaxAgeRss  = 10.minutes

  /** One Sonarr or Radarr instance as seen by the sync: how to read its library (lazily, only when items are routed to
    * it), how to complete an item that lacks the ID the app needs, and how to add an item to it.
    *
    * @param cacheKey
    *   identifies the instance in the library index cache (app, URL and a hash of the API key)
    */
  private final case class ArrTarget(
      app: String,
      metricTarget: String,
      name: String,
      displayName: String,
      cacheKey: String,
      routing: InstanceRouting,
      library: () => EitherT[IO, Throwable, Set[Item]],
      missingId: Item => Boolean,
      resolve: Item => IO[Item],
      add: Item => IO[Outcome]
  ) {
    def label: String = s"$app ($displayName)"
  }

  /** Compact library index per instance. The full sync always refreshes it; the frequent RSS sync reuses it (and keeps
    * it current with its own adds), so a changed RSS feed no longer downloads and parses whole libraries.
    */
  private val libraryCache: Cache[String, LibraryIndex] =
    Scaffeine().expireAfterWrite(6.hours).maximumSize(64).build[String, LibraryIndex]()

  /** Plex items resolved by the last full sync (with genres, requesting users and year), by `(category, canonical id)`.
    * Used to enrich RSS items, which carry neither genres nor users.
    */
  private val enrichment = new AtomicReference[Map[(String, String), Item]](Map.empty)

  /** Last Plex token check: (hash of the tokens, result, epoch millis). */
  private val tokenCheck = new AtomicReference[Option[(Int, Boolean, Long)]](None)

  /** Clears every cache (metadata, library indexes, RSS enrichment, token checks). Mostly for tests. */
  def clearCaches(): Unit = {
    clearMetadataCache()
    libraryCache.invalidateAll()
    enrichment.set(Map.empty)
    tokenCheck.set(None)
  }

  /** Full sync: own watchlists (per token), friends' watchlists, RSS feeds and Jellyfin/Emby favorites. Returns true if
    * the cycle completed. When every Plex token is rejected, Jellyfin/Emby favorites are still synced but the cycle is
    * reported as failed.
    */
  def runFull(
      config: Configuration,
      client: HttpClient,
      metrics: Option[Metrics] = None,
      notifier: Notifier = Notifier.noop,
      favorites: FavoritesFetcher = NoFavorites
  ): IO[Boolean] = {
    val plex = config.plexConfiguration

    def execute: IO[Boolean] = {
      val cycle = for {
        self <- EitherT.liftF[IO, Throwable, Set[Item]](getSelfWatchlist(plex, client))
        friends <- EitherT.liftF[IO, Throwable, Set[Item]](
          if (plex.skipFriendSync) IO.pure(Set.empty[Item]) else getOthersWatchlist(plex, client)
        )
        _       <- EitherT.liftF[IO, Throwable, Unit](IO(rememberResolved(self ++ friends)))
        rss     <- EitherT.liftF[IO, Throwable, Set[Item]](fetchRssWatchlists(client)(plex).map(_.map(enrich)))
        media   <- EitherT.liftF[IO, Throwable, Set[Item]](fetchMediaServerFavorites(config, favorites, notifier))
        summary <- sync(config, client, metrics, notifier, cachedLibraries = false)(self ++ friends ++ rss ++ media)
      } yield s"self=${self.size}, friends=${friends.size}, rss=${rss.size}, media=${media.size}, $summary"

      timed("Plex full sync", notifier)(cycle).flatTap(ok => metrics.traverse_(_.recordCycle("full", ok)))
    }

    for {
      valid <- validateTokens(config, client, metrics, notifier, TokenCheckMaxAgeFull)
      ok <-
        if (!valid)
          IO(logger.error("Skipping Plex full sync because all configured Plex tokens failed authentication")) >>
            metrics.traverse_(_.incError("plex")) >>
            syncMediaServersOnly(config, client, metrics, notifier, favorites) >>
            metrics.traverse_(_.recordCycle("full", success = false)).as(false)
        else execute
    } yield ok
  }

  /** RSS sync. Skips the cycle when the RSS items are empty or unchanged since the last completed RSS sync, tracked in
    * `previous`. Items are enriched with the genres/users/year resolved by the last full sync, so genre/user routing,
    * anime handling and per-user tags work for RSS adds too. Items that are unknown so far and whose routing depends on
    * that metadata are held back for the full sync (`onDeferred` is called to request it) instead of being sent to a
    * fallback instance. Returns true unless the cycle was aborted.
    */
  def runRss(
      config: Configuration,
      client: HttpClient,
      previous: Ref[IO, Set[Item]],
      metrics: Option[Metrics] = None,
      notifier: Notifier = Notifier.noop,
      onDeferred: IO[Unit] = IO.unit
  ): IO[Boolean] =
    for {
      // Expired tokens are reported by the full sync only, so the frequent RSS polls never spam notifications
      valid <- validateTokens(config, client, metrics, Notifier.noop, TokenCheckMaxAgeRss)
      completed <-
        if (!valid)
          IO(logger.error("Skipping Plex RSS sync because all configured Plex tokens failed authentication")) >>
            metrics.traverse_(_.incError("plex")) >>
            metrics.traverse_(_.recordCycle("rss", success = false)).as(false)
        else
          for {
            rss  <- fetchRssWatchlists(client)(config.plexConfiguration)
            last <- previous.get
            ok <-
              if (rss.isEmpty || rss == last)
                IO(logger.debug(s"Plex RSS sync skipped: ${if (rss.isEmpty) "no items" else "no changes"}")).as(true)
              else {
                val (ready, held) = rss.toList.map(enrich).partition(i => !needsFullSync(config, i))
                val heldNote      = if (held.isEmpty) "" else s", deferred to full sync=${held.size}"
                IO.whenA(held.nonEmpty)(
                  IO(
                    logger.info(
                      s"Holding ${held.size} new RSS item(s) until the full sync resolves their genres/users: " +
                        held.map(_.title).sorted.mkString(", ")
                    )
                  ) >> onDeferred
                ) >>
                  timed("Plex RSS sync", notifier)(
                    sync(config, client, metrics, notifier, cachedLibraries = true)(ready.toSet).map(s => s"rss=${rss.size}$heldNote, $s")
                  ).flatTap(res => previous.set(rss).whenA(res))
                    .flatTap(res => metrics.traverse_(_.recordCycle("rss", res)))
              }
          } yield ok
    } yield completed

  /** Records the metadata of resolved Plex watchlist items for RSS enrichment. */
  private def rememberResolved(items: Set[Item]): Unit = {
    val entries = Item.deduplicate(items).iterator.flatMap(i => i.canonicalIds.iterator.map(id => (i.category, id) -> i))
    enrichment.set(entries.toMap)
  }

  private val TitleWithYear = """^(.*\S)\s+\((\d{4})\)$""".r

  /** Adds genres, users and year known from the last full sync. RSS titles carry the year (`Dune (2021)`): it is split
    * off so title + year duplicate detection works.
    */
  private[this] def enrich(item: Item): Item = {
    val split = (item.title, item.year) match {
      case (TitleWithYear(title, year), None) => item.copy(title = title, year = year.toIntOption)
      case _                                  => item
    }
    val known = enrichment.get()
    split.canonicalIds.iterator.flatMap(id => known.get((split.category, id))).nextOption() match {
      case Some(k) =>
        split.copy(
          title = k.title,
          guids = (split.guids ++ k.guids).distinct,
          genres = (split.genres ++ k.genres).distinct,
          users = split.users ++ k.users,
          year = k.year.orElse(split.year)
        )
      case None => split
    }
  }

  /** Whether the item lacks metadata that routing or the add request depends on: genre/user filters on an instance of
    * its category, Sonarr anime settings (anime is detected by genre) or per-user tags for friends.
    */
  private def needsFullSync(config: Configuration, item: Item): Boolean = {
    val known = item.genres.nonEmpty || item.users.nonEmpty
    lazy val routings = item.category match {
      case "movie" => config.radarrInstances.map(_.routing)
      case "show"  => config.sonarrInstances.map(_.routing)
      case _       => Nil
    }
    lazy val filters = routings.exists(r => r.genres.nonEmpty || r.users.nonEmpty)
    lazy val anime = item.category == "show" &&
      config.sonarrInstances.exists(s => s.sonarrAnimeRootFolder.isDefined || s.sonarrAnimeQualityProfileId.isDefined)
    lazy val perUser = config.plexConfiguration.perUserTags && !config.plexConfiguration.skipFriendSync
    !known && (filters || anime || perUser)
  }

  /** Pre-checks the Plex tokens (only when metrics or notifications are wired) and records the result. The result is
    * reused for `maxAge` while the tokens are unchanged. An expired-token notification is sent when the tokens turn
    * invalid (or every check when there are no metrics to remember the state).
    */
  private def validateTokens(
      config: Configuration,
      client: HttpClient,
      metrics: Option[Metrics],
      notifier: Notifier,
      maxAge: FiniteDuration
  ): IO[Boolean] =
    if (metrics.isEmpty && !notifier.enabled) IO.pure(true)
    else {
      val tokens = config.plexConfiguration
      val key    = tokens.plexTokens.hashCode
      val check = IO.realTime.flatMap { now =>
        tokenCheck.get() match {
          case Some((k, result, at)) if k == key && now.toMillis - at < maxAge.toMillis => IO.pure(result)
          case _ => checkTokens(client)(tokens).flatTap(valid => IO(tokenCheck.set(Some((key, valid, now.toMillis)))))
        }
      }
      for {
        wasValid <- metrics.traverse(_.snapshot.map(_.plexTokenValid)).map(_.getOrElse(true))
        valid    <- check
        _        <- metrics.traverse_(_.setPlexTokenValid(valid))
        _ <- notifier
          .notifyTokenExpired("plex", "All configured Plex tokens were rejected. Refresh PLEX_TOKEN in your configuration.")
          .whenA(!valid && wasValid)
      } yield valid
    }

  /** Runs a cycle with timing logs, sending an error notification when it is aborted. */
  private def timed(name: String, notifier: Notifier)(cycle: EitherT[IO, Throwable, String]): IO[Boolean] =
    SyncLogging.timed(name, err => notifier.notifyError(name, err.getMessage))(cycle)

  /** Favorites of every enabled Jellyfin/Emby server. A failing server is logged, reported and skipped. */
  private def fetchMediaServerFavorites(
      config: Configuration,
      favorites: FavoritesFetcher,
      notifier: Notifier
  ): IO[Set[Item]] =
    config.mediaServers.filter(_.enabled).flatTraverse { server =>
      favorites(server)
        .flatTap(items => IO(logger.info(s"Fetched ${items.size} favorite(s) from ${server.serverType} '${server.name}'")))
        .handleErrorWith { err =>
          IO(logger.warn(s"Unable to fetch favorites from ${server.serverType} '${server.name}': $err")) >>
            notifier.notifyError(s"${server.serverType} '${server.name}'", s"Unable to fetch favorites: ${err.getMessage}").as(Nil)
        }
    }.map(_.toSet)

  /** Keeps Jellyfin/Emby favorites flowing while the Plex tokens are broken. */
  private def syncMediaServersOnly(
      config: Configuration,
      client: HttpClient,
      metrics: Option[Metrics],
      notifier: Notifier,
      favorites: FavoritesFetcher
  ): IO[Unit] =
    IO.whenA(config.mediaServers.exists(_.enabled)) {
      fetchMediaServerFavorites(config, favorites, notifier).flatMap { media =>
        timed("Jellyfin/Emby sync", notifier)(
          sync(config, client, metrics, notifier, cachedLibraries = false)(media).map(s => s"media=${media.size}, $s")
        ).void
      }
    }

  /** `default` (the legacy single instance) is shown as the host (and port) of its URL, so messages name a real
    * instance. User info in the URL is never shown.
    */
  private def displayName(name: String, baseUrl: org.http4s.Uri): String =
    if (name != "default") name
    else baseUrl.host.map(h => h.renderString + baseUrl.port.fold("")(p => s":$p")).getOrElse(name)

  private def cacheKey(app: String, baseUrl: org.http4s.Uri, apiKey: String): String =
    s"$app|$baseUrl|${apiKey.hashCode}"

  /** Deduplicates the watchlist, routes every item to its Sonarr/Radarr instance(s), reads only the libraries that are
    * needed (from the index cache when `cachedLibraries`), and adds what is missing.
    */
  private def sync(
      config: Configuration,
      client: HttpClient,
      metrics: Option[Metrics],
      notifier: Notifier,
      cachedLibraries: Boolean
  )(
      watchlist: Set[Item]
  ): EitherT[IO, Throwable, String] = {
    val items       = Item.deduplicate(watchlist)
    val perUserTags = config.plexConfiguration.perUserTags

    val radarrTargets = config.radarrInstances.map { r =>
      ArrTarget(
        "Radarr",
        "radarr",
        r.name,
        displayName(r.name, r.radarrBaseUrl),
        cacheKey("radarr", r.radarrBaseUrl, r.radarrApiKey),
        r.routing,
        () => fetchMovies(client)(r.radarrApiKey, r.radarrBaseUrl, r.radarrBypassIgnored),
        _.getTmdbId.isEmpty,
        IO.pure,
        addToRadarr(client)(r, perUserTags)
      )
    }
    val sonarrTargets = config.sonarrInstances.map { s =>
      ArrTarget(
        "Sonarr",
        "sonarr",
        s.name,
        displayName(s.name, s.sonarrBaseUrl),
        cacheKey("sonarr", s.sonarrBaseUrl, s.sonarrApiKey),
        s.routing,
        () => fetchSeries(client)(s.sonarrApiKey, s.sonarrBaseUrl, s.sonarrBypassIgnored),
        _.getTvdbId.isEmpty,
        withTvdbId(client)(s),
        addToSonarr(client)(s, perUserTags)
      )
    }
    val others = items.filterNot(i => i.category == "movie" || i.category == "show")
    val run    = syncCategory(metrics, notifier, cachedLibraries) _

    for {
      movies  <- run("Radarr", radarrTargets, items.filter(_.category == "movie"))
      series  <- run("Sonarr", sonarrTargets, items.filter(_.category == "show"))
      unknown <- EitherT.liftF[IO, Throwable, List[Outcome]](others.traverse(unrecognized(metrics)))
    } yield s"watchlist=${items.size}, radarr=${movies._1}, sonarr=${series._1}, " +
      Outcome.summary("added", movies._2 ++ series._2 ++ unknown)
  }

  /** Library index of one instance: cached (RSS) or downloaded and cached (full sync). */
  private def libraryIndex(target: ArrTarget, cached: Boolean): EitherT[IO, Throwable, LibraryIndex] =
    EitherT.liftF[IO, Throwable, Option[LibraryIndex]](IO(if (cached) libraryCache.getIfPresent(target.cacheKey) else None)).flatMap {
      case Some(index) => EitherT.pure[IO, Throwable](index)
      case None =>
        target.library().semiflatMap { items =>
          IO {
            val index = LibraryIndex(items)
            libraryCache.put(target.cacheKey, index)
            index
          }
        }
    }

  /** Syncs the items of one category to the instances they are routed to. Returns the total library size and the
    * outcomes. An instance whose library can't be read is skipped without blocking the others; the cycle is then
    * reported as aborted (with that error) once every other instance was processed.
    */
  private def syncCategory(metrics: Option[Metrics], notifier: Notifier, cachedLibraries: Boolean)(
      app: String,
      targets: List[ArrTarget],
      items: List[Item]
  ): EitherT[IO, Throwable, (Int, List[Outcome])] = {
    val lift = EitherT.liftF[IO, Throwable, List[Outcome]] _

    if (items.isEmpty) EitherT.pure((0, Nil))
    else if (targets.isEmpty) lift(items.traverse(skip(metrics)(_, s"$app is not configured", "unconfigured"))).map(0 -> _)
    else {
      val routes     = items.map(item => item -> InstanceRouting.select(targets, item)(_.routing))
      val unrouted   = routes.collect { case (item, Nil) => item }
      val perTarget  = targets.map(t => t -> routes.collect { case (item, ts) if ts.exists(_ eq t) => item }).filter(_._2.nonEmpty)
      val skipReason = s"no $app instance matches its routing rules"

      val processed: IO[(List[Outcome], List[(Int, List[Outcome])], List[Throwable])] = for {
        skipped <- unrouted.traverse(skip(metrics)(_, skipReason, "unrouted"))
        results <- perTarget.traverse { case (target, routed) =>
          libraryIndex(target, cachedLibraries).value.flatMap {
            case Right(library) => addMissing(metrics, notifier)(target, library, routed).map(r => Right(library.size -> r))
            case Left(err) =>
              IO(logger.warn(s"Unable to read the ${target.label} library, skipping ${routed.size} item(s) for it: $err"))
                .as(Left(err))
          }
        }
      } yield (skipped, results.collect { case Right(r) => r }, results.collect { case Left(e) => e })

      EitherT(processed.map { case (skipped, ok, errors) =>
        errors.headOption.toLeft((ok.map(_._1).sum, skipped ++ ok.flatMap(_._2)))
      })
    }
  }

  /** Sequential on purpose (be gentle with Sonarr/Radarr). Items added during this cycle are folded into the library
    * index (which is cached for the next RSS cycle), so a title reached through several watchlists is never POSTed
    * twice to the same instance. Every lookup is a hash lookup.
    */
  private def addMissing(metrics: Option[Metrics], notifier: Notifier)(
      target: ArrTarget,
      existing: LibraryIndex,
      watchlist: List[Item]
  ): IO[List[Outcome]] =
    watchlist
      .foldLeftM((existing, List.empty[Outcome])) { case ((known, outcomes), item) =>
        def present(i: Item): Option[IO[Outcome]] =
          if (known.contains(i)) {
            logger.debug(s"${i.category} \"${i.title}\" already exists in ${target.label}")
            Some(IO.pure(Outcome.Present))
          } else if (known.containsDuplicate(i)) {
            logger.info(
              s"${i.category} \"${i.title}\" (${i.year.getOrElse("unknown")}) matched existing ${target.label} item by title+year, skipping duplicate add"
            )
            Some(metrics.traverse_(_.incSkipped("duplicate")).as(Outcome.Present))
          } else None

        val outcome: IO[(Item, Outcome)] = present(item) match {
          case Some(o) => o.map(item -> _)
          case None if target.missingId(item) =>
            target.resolve(item).flatMap { resolved =>
              present(resolved).fold(add(metrics, notifier)(target, resolved))(identity).map(resolved -> _)
            }
          case None => add(metrics, notifier)(target, item).map(item -> _)
        }

        outcome.map { case (i, o) =>
          val nowKnown = if (o == Outcome.Done || o == Outcome.Present) known + i else known
          (nowKnown, o :: outcomes)
        }
      }
      .flatMap { case (index, outcomes) =>
        IO(if (index.size != existing.size) libraryCache.put(target.cacheKey, index)).as(outcomes.reverse)
      }

  private def add(metrics: Option[Metrics], notifier: Notifier)(target: ArrTarget, item: Item): IO[Outcome] = {
    val idName = if (target.metricTarget == "sonarr") "tvdb" else "tmdb"
    val result =
      if (target.missingId(item)) skip(metrics)(item, s"no $idName ID available", "missing_id")
      else target.add(item)

    result.flatTap {
      case Outcome.Done    => metrics.traverse_(_.incSynced(target.metricTarget)) >> notifier.notifyItemAdded(item, target.displayName)
      case Outcome.Failed  => metrics.traverse_(_.incError(target.metricTarget))
      case Outcome.Skipped => IO.unit
      case Outcome.Present => IO.unit
    }
  }

  private def skip(metrics: Option[Metrics])(item: Item, reason: String, metricReason: String): IO[Outcome] =
    IO(logger.debug(s"Skipping ${item.category} \"${item.title}\": $reason")) >>
      metrics.traverse_(_.incSkipped(metricReason)).as(Outcome.Skipped)

  private def unrecognized(metrics: Option[Metrics])(item: Item): IO[Outcome] =
    IO(logger.warn(s"Found ${item.category} \"${item.title}\", but I don't recognize the category")) >>
      metrics.traverse_(_.incError("unknown")).as(Outcome.Failed)
}
