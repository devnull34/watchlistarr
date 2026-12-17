package configuration

import cats.effect.IO
import cats.syntax.all._
import http.{ArrClient, HttpClient, HttpError}
import io.circe.generic.auto._
import io.circe.Json
import org.http4s.{Method, Uri}
import org.slf4j.LoggerFactory
import plex.RssFeedGenerated

import scala.concurrent.duration._
import scala.util.Try

object ConfigurationUtils {

  private val logger = LoggerFactory.getLogger(getClass)

  private val possibleLocalHosts: List[String] = List(
    "http://localhost",
    "http://127.0.0.1",
    "http://host.docker.internal"
  )

  /** Backoff used while Sonarr/Radarr are still starting up (e.g. all containers started together): ~3 minutes total. */
  val DefaultStartupRetryDelays: List[FiniteDuration] = List(5.seconds, 10.seconds, 20.seconds, 30.seconds, 60.seconds, 60.seconds)

  val DefaultFullSyncInterval: FiniteDuration = 19.minutes

  def create(
      configReader: ConfigurationReader,
      client: HttpClient,
      startupRetryDelays: List[FiniteDuration] = DefaultStartupRetryDelays
  ): IO[Configuration] = {
    val opt                        = optReader(configReader)
    def bool(key: String): Boolean = opt(key).flatMap(_.toBooleanOption).getOrElse(false)

    val sonarrTargets = instanceTargets(opt)(Keys.sonarrPrefix, Keys.sonarrInstancesPrefix)
    val radarrTargets = instanceTargets(opt)(Keys.radarrPrefix, Keys.radarrInstancesPrefix)
    val webui         = parseWebUi(configReader)
    val noTargets     = sonarrTargets.isEmpty && radarrTargets.isEmpty

    val config = for {
      _ <- IO.raiseError(
        new IllegalArgumentException(
          "Neither a Sonarr nor a Radarr API key is configured, at least one of them is required"
        )
      ).whenA(noTargets && !webui.enabled)
      _ <- IO(
        logger.warn("Neither a Sonarr nor a Radarr API key is configured yet, finish the setup in the Web UI. Sync is paused.")
      ).whenA(noTargets && webui.enabled)
      sonarr <- sonarrTargets.traverse(getSonarrConfig(configReader, client, startupRetryDelays))
      _      <- IO(logger.info("No Sonarr API key configured, shows will not be synced")).whenA(sonarr.isEmpty)
      radarr <- radarrTargets.traverse(getRadarrConfig(configReader, client, startupRetryDelays))
      _      <- IO(logger.info("No Radarr API key configured, movies will not be synced")).whenA(radarr.isEmpty)
      refreshInterval = opt(Keys.intervalSeconds).flatMap(_.toIntOption).getOrElse(120).seconds
      plexTokens      = parseList(opt(Keys.plexToken))
      _ <- IO(logger.warn("Missing plex token")).whenA(plexTokens.isEmpty)
      skipFriendSync = bool(Keys.skipFriendSync)
      plexWatchlistUrls <- getPlexWatchlistUrls(client)(configReader, plexTokens, skipFriendSync)
    } yield Configuration(
      refreshInterval,
      parseFullSyncInterval(opt(Keys.fullSyncInterval)),
      sonarr,
      radarr,
      PlexConfiguration(
        plexWatchlistUrls,
        plexTokens,
        skipFriendSync,
        friendsInclude = parseList(opt(Keys.friendsInclude)),
        friendsExclude = parseList(opt(Keys.friendsExclude)),
        perUserTags = bool(Keys.perUserTags)
      ),
      metricsEnabled = opt(Keys.metricsEnabled).flatMap(_.toBooleanOption).getOrElse(true),
      metricsPort = opt(Keys.metricsPort).flatMap(_.toIntOption).getOrElse(9090),
      runOnce = bool(Keys.runOnce),
      notifications = parseNotifications(configReader),
      mediaServers = parseMediaServers(configReader),
      webui = webui,
      logLevel = opt(Keys.logLevel),
      logFormat = opt(Keys.logFormat)
    )

    config.flatTap(c => IO(logger.info(ConfigurationRedactor.redactToString(c))))
  }

  /** Configuration built without any network call: no Sonarr/Radarr instances (so sync stays paused) and no RSS feeds.
    * Used to bring the Web UI up immediately while the real configuration is probed in the background, or when it fails.
    */
  def bootstrap(configReader: ConfigurationReader): Configuration = {
    val opt = optReader(configReader)
    Configuration(
      refreshInterval = opt(Keys.intervalSeconds).flatMap(_.toIntOption).getOrElse(120).seconds,
      fullSyncInterval = parseFullSyncInterval(opt(Keys.fullSyncInterval)),
      sonarrInstances = Nil,
      radarrInstances = Nil,
      plexConfiguration = PlexConfiguration(
        Set.empty,
        parseList(opt(Keys.plexToken)),
        opt(Keys.skipFriendSync).flatMap(_.toBooleanOption).getOrElse(false),
        friendsInclude = parseList(opt(Keys.friendsInclude)),
        friendsExclude = parseList(opt(Keys.friendsExclude)),
        perUserTags = opt(Keys.perUserTags).flatMap(_.toBooleanOption).getOrElse(false)
      ),
      metricsEnabled = opt(Keys.metricsEnabled).flatMap(_.toBooleanOption).getOrElse(true),
      metricsPort = opt(Keys.metricsPort).flatMap(_.toIntOption).getOrElse(9090),
      runOnce = opt(Keys.runOnce).flatMap(_.toBooleanOption).getOrElse(false),
      notifications = parseNotifications(configReader),
      mediaServers = parseMediaServers(configReader),
      webui = parseWebUi(configReader),
      logLevel = opt(Keys.logLevel),
      logFormat = opt(Keys.logFormat)
    )
  }

  /** `webui.*` settings. The HTTP port falls back to `metrics.port` (METRICS_PORT), then 9090. */
  def parseWebUi(configReader: ConfigurationReader): WebUiConfiguration = {
    val opt                                 = optReader(configReader)
    def flag(key: String, default: Boolean) = opt(key).flatMap(_.toBooleanOption).getOrElse(default)
    def port(key: String): Option[Int]      = opt(key).flatMap(_.toIntOption).filter(p => p > 0 && p < 65536)
    WebUiConfiguration(
      enabled = flag(Keys.webuiEnabled, default = false),
      httpEnabled = flag(Keys.webuiHttpEnabled, default = true),
      httpPort = port(Keys.webuiHttpPort).orElse(port(Keys.metricsPort)).getOrElse(9090),
      httpsEnabled = flag(Keys.webuiHttpsEnabled, default = false),
      httpsPort = port(Keys.webuiHttpsPort).getOrElse(9443),
      tlsKeystorePath = opt(Keys.webuiTlsKeystorePath),
      tlsKeystorePassword = opt(Keys.webuiTlsKeystorePassword)
    )
  }

  /** Trimmed, non-empty config value lookup. */
  private def optReader(configReader: ConfigurationReader): String => Option[String] =
    key => configReader.getConfigOption(key).map(_.trim).filter(_.nonEmpty)

  /** An instance to probe: its config key prefix (`sonarr`, `sonarrInstances.0`, ...) and its display name. */
  private[configuration] final case class InstanceTarget(prefix: String, name: String) {
    def key(suffix: String): String = s"$prefix.$suffix"
  }

  /** Configured instances that have an API key: the legacy single block (`sonarr:`, named `default` unless a `name` is
    * given) first, then each `sonarrInstances` list entry in order (named `sonarr-<n>` by default). Duplicate names are
    * suffixed so every instance stays addressable.
    */
  private[configuration] def instanceTargets(opt: String => Option[String])(
      legacyPrefix: String,
      listPrefix: String
  ): List[InstanceTarget] = {
    val legacy = List(legacyPrefix).filter(p => opt(s"$p.${Keys.Instance.apiKey}").isDefined).map { p =>
      InstanceTarget(p, opt(s"$p.${Keys.Instance.name}").getOrElse("default"))
    }
    val listed = (0 until Keys.MaxInstances).toList.flatMap { i =>
      val p = s"$listPrefix.$i"
      opt(s"$p.${Keys.Instance.apiKey}").map(_ => InstanceTarget(p, opt(s"$p.${Keys.Instance.name}").getOrElse(s"$legacyPrefix-${i + 1}")))
    }
    uniqueNames(legacy ++ listed)
  }

  private def uniqueNames(targets: List[InstanceTarget]): List[InstanceTarget] =
    targets.zipWithIndex.map { case (t, i) =>
      if (targets.take(i).exists(_.name.equalsIgnoreCase(t.name))) {
        logger.warn(s"Duplicate instance name '${t.name}', renaming to '${t.name}-${i + 1}'")
        t.copy(name = s"${t.name}-${i + 1}")
      } else t
    }

  private def parseRouting(opt: String => Option[String], target: InstanceTarget): InstanceRouting =
    InstanceRouting(
      genres = parseList(opt(target.key(Keys.Instance.routingGenres))).toList.sorted,
      sources = parseList(opt(target.key(Keys.Instance.routingSources))).toList.sorted,
      users = parseList(opt(target.key(Keys.Instance.routingUsers))).toList.sorted,
      isDefault = opt(target.key(Keys.Instance.routingDefault)).flatMap(_.toBooleanOption).getOrElse(true)
    )

  /** `notifications.*` settings. Channels with a blank URL are treated as not configured. */
  private[configuration] def parseNotifications(configReader: ConfigurationReader): NotificationConfiguration = {
    val opt                                     = optReader(configReader)
    def flag(key: String, default: Boolean)     = opt(key).flatMap(_.toBooleanOption).getOrElse(default)
    NotificationConfiguration(
      enabled = flag(Keys.notificationsEnabled, default = false),
      discordWebhookUrl = opt(Keys.notificationsDiscord),
      slackWebhookUrl = opt(Keys.notificationsSlack),
      webhookUrl = opt(Keys.notificationsWebhook),
      ntfyUrl = opt(Keys.notificationsNtfyUrl),
      ntfyTopic = opt(Keys.notificationsNtfyTopic),
      gotifyUrl = opt(Keys.notificationsGotifyUrl),
      gotifyToken = opt(Keys.notificationsGotifyToken),
      onMovieAdded = flag(Keys.notificationsOnMovieAdded, default = true),
      onSeriesAdded = flag(Keys.notificationsOnSeriesAdded, default = true),
      onError = flag(Keys.notificationsOnError, default = true),
      onTokenExpired = flag(Keys.notificationsOnTokenExpired, default = true)
    )
  }

  /** Jellyfin and Emby servers from the legacy `jellyfin:` / `emby:` blocks and the `jellyfinInstances` /
    * `embyInstances` lists. Entries without both a base URL and an API key are ignored.
    */
  private[configuration] def parseMediaServers(configReader: ConfigurationReader): List[MediaServerConfig] = {
    val opt = optReader(configReader)
    List(
      "jellyfin" -> (Keys.jellyfinPrefix, Keys.jellyfinInstances),
      "emby"     -> (Keys.embyPrefix, Keys.embyInstances)
    ).flatMap { case (serverType, (legacy, list)) =>
      instanceTargets(opt)(legacy, list).flatMap(parseMediaServer(opt, serverType))
    }
  }

  private def parseMediaServer(opt: String => Option[String], serverType: String)(
      target: InstanceTarget
  ): Option[MediaServerConfig] =
    for {
      apiKey <- opt(target.key(Keys.Instance.apiKey))
      raw    <- opt(target.key(Keys.Instance.baseUrl)).orElse {
        logger.warn(s"$serverType instance '${target.name}' has an API key but no baseUrl, ignoring it")
        None
      }
      url <- normalizeBaseUrl(raw).orElse {
        logger.warn(s"$serverType instance '${target.name}' has an invalid baseUrl, ignoring it")
        None
      }
    } yield MediaServerConfig(
      name = if (target.name == "default") serverType else target.name,
      serverType = serverType,
      baseUrl = url,
      apiKey = apiKey,
      users = parseList(opt(target.key(Keys.Instance.users))).toList.sorted,
      enabled = opt(target.key(Keys.Instance.enabled)).flatMap(_.toBooleanOption).getOrElse(true)
    )

  /** Adds `http://` when no scheme is given and drops a trailing slash. */
  private def normalizeBaseUrl(raw: String): Option[Uri] = {
    val lower      = raw.toLowerCase
    val withScheme = if (lower.startsWith("http://") || lower.startsWith("https://")) raw else s"http://$raw"
    Uri.fromString(withScheme.stripSuffix("/")).toOption
  }

  /** Comma-separated (or YAML list) value, trimmed, empty entries dropped. */
  private def parseList(raw: Option[String]): Set[String] =
    raw.toList.flatMap(_.split(',')).map(_.trim).filter(_.nonEmpty).toSet

  /** Plain number = minutes, otherwise a Scala duration such as `1 hour` or `45min`. Minimum 1 minute. */
  private[configuration] def parseFullSyncInterval(raw: Option[String]): FiniteDuration =
    raw.map { value =>
      value.toLongOption
        .map(_.minutes)
        .orElse(Try(Duration(value)).toOption.collect { case d: FiniteDuration => d }) match {
        case Some(d) if d >= 1.minute => d
        case Some(d) =>
          logger.warn(s"Full sync interval $d is too short, using 1 minute")
          1.minute
        case None =>
          logger.warn(s"Unable to parse full sync interval '$value', using $DefaultFullSyncInterval")
          DefaultFullSyncInterval
      }
    }.getOrElse(DefaultFullSyncInterval)

  /** Configured URL first (with `http://` added only when no scheme is given), then common local defaults. */
  private[configuration] def candidateUrls(configured: Option[String], port: Int): List[Uri] = {
    val fromConfig = configured.map(_.trim).filter(_.nonEmpty).map { raw =>
      normalizeBaseUrl(raw).getOrElse(throwError(s"Invalid base URL: $raw"))
    }
    (fromConfig.toList ++ possibleLocalHosts.map(h => Uri.unsafeFromString(s"$h:$port"))).distinct
  }

  /** Probes the candidate URLs' `/health` endpoint, retrying with backoff while none of them answers (the *arr app may
    * still be starting). Any HTTP response, including 401 for a wrong API key, counts as reachable so configuration
    * errors are reported immediately. Falls back to the first candidate once retries are exhausted.
    */
  private def findCorrectUrl(client: HttpClient, app: String)(
      urls: List[Uri],
      apiKey: String,
      retryDelays: List[FiniteDuration]
  ): IO[Uri] = {
    def firstReachable(remaining: List[Uri]): IO[Option[Uri]] = remaining match {
      case Nil => IO.pure(None)
      case url :: tail =>
        toArr(client)(url, apiKey, "health").flatMap {
          case Right(_) | Left(HttpError(_, _, _, _)) => IO.pure(Some(url))
          case Left(_)                                => firstReachable(tail)
        }
    }

    firstReachable(urls).flatMap {
      case Some(url) => IO.pure(url)
      case None =>
        retryDelays match {
          case delay :: rest =>
            IO(logger.warn(s"$app is not reachable yet (tried ${urls.mkString(", ")}), retrying in $delay")) >>
              IO.sleep(delay) >> findCorrectUrl(client, app)(urls, apiKey, rest)
          case Nil =>
            IO(logger.warn(s"$app is not reachable, giving up probing and using ${urls.head}")).as(urls.head)
        }
    }
  }

  /** Probes one Sonarr instance and resolves its quality profiles, root folders, language profile and tags. */
  private def getSonarrConfig(configReader: ConfigurationReader, client: HttpClient, retryDelays: List[FiniteDuration])(
      target: InstanceTarget
  ): IO[SonarrConfiguration] = {
    val all    = optReader(configReader)
    val opt    = (suffix: String) => all(target.key(suffix))
    val app    = appLabel("Sonarr", target)
    val apiKey = opt(Keys.Instance.apiKey).getOrElse("")
    val urls   = candidateUrls(opt(Keys.Instance.baseUrl), 8989)

    for {
      url         <- findCorrectUrl(client, app)(urls, apiKey, retryDelays)
      rootFolders <- fetchList[RootFolder](client, app)(url, apiKey, "rootFolder")
      _           <- IO(logger.info(s"Successfully connected to $app at $url"))
      profiles    <- fetchList[QualityProfile](client, app)(url, apiKey, "qualityprofile")
      languageProfileId <- getSonarrLanguageProfileId(client)(url, apiKey)
      tagIds <- ArrClient.ensureTags(client)(url, apiKey, parseList(opt(Keys.Instance.tags)).map(_.toLowerCase))
    } yield SonarrConfiguration(
      url,
      apiKey,
      getQualityProfileId(profiles, opt(Keys.Instance.qualityProfile), app),
      selectRootFolder(rootFolders, opt(Keys.Instance.rootFolder)),
      opt(Keys.Instance.bypassIgnored).exists(_.toBooleanOption.contains(true)),
      opt(Keys.Instance.seasonMonitoring).getOrElse("all"),
      languageProfileId,
      tagIds,
      sonarrAnimeRootFolder = opt(Keys.Instance.animeRootFolder).map(path => selectRootFolder(rootFolders, Some(path))),
      sonarrAnimeQualityProfileId =
        opt(Keys.Instance.animeQualityProfile).map(name => getQualityProfileId(profiles, Some(name), s"$app (anime)")),
      name = target.name,
      routing = parseRouting(all, target)
    )
  }

  /** `Sonarr` for the legacy default instance, `Sonarr (4k)` for named instances. */
  private def appLabel(app: String, target: InstanceTarget): String =
    if (target.name == "default") app else s"$app (${target.name})"

  /** Sonarr v3 requires a `languageProfileId` when adding a series. Sonarr v4+ removed language profiles (languages
    * moved into custom formats), so `/api/v3/languageprofile` is deprecated: it returns 404, an empty list, or a
    * placeholder. None of these are fatal: when no profile can be found, `languageProfileId` is omitted from the payload.
    */
  private def getSonarrLanguageProfileId(client: HttpClient)(url: Uri, apiKey: String): IO[Option[Int]] =
    toArr(client)(url, apiKey, "languageprofile").map {
      case Right(res) =>
        res.as[List[LanguageProfile]].toOption.flatMap(_.headOption).map(_.id) match {
          case some @ Some(id) =>
            logger.debug(s"Using Sonarr language profile id $id (Sonarr v3 compatibility)")
            some
          case None =>
            logger.info("No Sonarr language profiles found (expected on Sonarr v4+), languageProfileId will be omitted")
            None
        }
      case Left(err) =>
        logger.info("Sonarr language profile endpoint unavailable (expected on Sonarr v4+), languageProfileId will be omitted")
        logger.debug(s"Sonarr languageprofile lookup error: $err")
        None
    }

  /** Probes one Radarr instance and resolves its quality profiles, root folders and tags. */
  private def getRadarrConfig(configReader: ConfigurationReader, client: HttpClient, retryDelays: List[FiniteDuration])(
      target: InstanceTarget
  ): IO[RadarrConfiguration] = {
    val all    = optReader(configReader)
    val opt    = (suffix: String) => all(target.key(suffix))
    val app    = appLabel("Radarr", target)
    val apiKey = opt(Keys.Instance.apiKey).getOrElse("")
    val urls   = candidateUrls(opt(Keys.Instance.baseUrl), 7878)

    for {
      url         <- findCorrectUrl(client, app)(urls, apiKey, retryDelays)
      rootFolders <- fetchList[RootFolder](client, app)(url, apiKey, "rootFolder")
      _           <- IO(logger.info(s"Successfully connected to $app at $url"))
      profiles    <- fetchList[QualityProfile](client, app)(url, apiKey, "qualityprofile")
      tagIds      <- ArrClient.ensureTags(client)(url, apiKey, parseList(opt(Keys.Instance.tags)).map(_.toLowerCase))
    } yield RadarrConfiguration(
      url,
      apiKey,
      getQualityProfileId(profiles, opt(Keys.Instance.qualityProfile), app),
      opt(Keys.Instance.availability),
      selectRootFolder(rootFolders, opt(Keys.Instance.rootFolder)),
      opt(Keys.Instance.bypassIgnored).exists(_.toBooleanOption.contains(true)),
      tagIds,
      radarrSkipUnreleased = opt(Keys.Instance.skipUnreleased).exists(_.toBooleanOption.contains(true)),
      name = target.name,
      routing = parseRouting(all, target)
    )
  }

  private def fetchList[T: io.circe.Decoder](client: HttpClient, app: String)(
      url: Uri,
      apiKey: String,
      endpoint: String
  ): IO[List[T]] =
    toArr(client)(url, apiKey, endpoint).map {
      case Right(res) => res.as[List[T]].getOrElse(List.empty)
      case Left(err)  => throwError(s"Unable to connect to $app at $url, with error $err")
    }

  /** A configured profile name must always match (case-insensitive), even when only one profile exists. Without a
    * configured name the first profile is used.
    */
  private def getQualityProfileId(allProfiles: List[QualityProfile], requested: Option[String], app: String): Int =
    (allProfiles, requested) match {
      case (Nil, _) =>
        throwError(s"Could not find any quality profiles defined, check your $app settings")
      case (_, Some(profileName)) =>
        allProfiles
          .find(_.name.equalsIgnoreCase(profileName))
          .map(_.id)
          .getOrElse(
            throwError(
              s"Unable to find $app quality profile '$profileName'. Possible values are ${allProfiles.map(_.name).mkString(", ")}"
            )
          )
      case (first :: _, None) =>
        logger.debug(s"No $app quality profile configured, using the first one: ${first.name}")
        first.id
    }

  private def selectRootFolder(allRootFolders: List[RootFolder], maybeEnvVariable: Option[String]): String =
    (allRootFolders, maybeEnvVariable) match {
      case (Nil, _) =>
        throwError("Could not find any root folders, check your Sonarr/Radarr settings")
      case (_, Some(path)) =>
        allRootFolders
          .filter(_.accessible)
          .find(r => normalizePath(r.path) == normalizePath(path))
          .map(_.path)
          .getOrElse(
            throwError(
              s"Unable to find root folder $path. Possible values are ${allRootFolders.filter(_.accessible).map(_.path)}"
            )
          )
      case (_, None) =>
        allRootFolders
          .find(_.accessible)
          .map(_.path)
          .getOrElse(
            throwError("Found root folders, but they are not accessible by Sonarr/Radarr")
          )
    }

  private def normalizePath(path: String): String =
    (if (path.endsWith("/") && path.length > 1) path.dropRight(1) else path)
      .replace("//", "/")

  private def getPlexWatchlistUrls(
      client: HttpClient
  )(configReader: ConfigurationReader, tokens: Set[String], skipFriendSync: Boolean): IO[Set[Uri]] = {
    val watchlistsFromConfigDeprecated =
      List(Keys.plexWatchlist1, Keys.plexWatchlist2).flatMap(configReader.getConfigOption).map(_.trim).filter(_.nonEmpty)

    val watchlistsFromToken = tokens.toList.flatTraverse { token =>
      for {
        self    <- getRssFromPlexToken(client)(token, "watchlist")
        friends <- if (skipFriendSync) IO.pure(None) else getRssFromPlexToken(client)(token, "friendsWatchlist")
      } yield List(self, friends).flatten
    }

    watchlistsFromToken.map { fromToken =>
      (watchlistsFromConfigDeprecated ++ fromToken).distinct match {
        case Nil =>
          logger.warn("Missing RSS URL. Are you an active Plex Pass user?")
          logger.warn("Real-time RSS sync disabled, relying on the periodic full sync")
          Set.empty
        case urls =>
          logger.info(s"Using ${urls.size} Plex RSS feed(s) for real-time sync")
          urls.map(toPlexUri).toSet
      }
    }
  }

  private def toPlexUri(url: String): Uri = {
    val supportedHosts = List("rss.plex.tv").map(Uri.Host.unsafeFromString)

    val rawUri = Uri.fromString(url).getOrElse(throwError("A configured Plex watchlist is not a valid uri"))

    val host = rawUri.host.getOrElse(throwError(s"Plex watchlist host not found in ${HttpClient.redact(rawUri)}"))

    if (!supportedHosts.contains(host))
      throwError(s"Unsupported Uri host on watchlist: $host. Accepted hosts: $supportedHosts")

    rawUri
  }

  private def throwError(message: String): Nothing = {
    logger.error(message)
    throw new IllegalArgumentException(message)
  }

  private def toArr(client: HttpClient)(baseUrl: Uri, apiKey: String, endpoint: String): IO[Either[Throwable, Json]] =
    IO.defer(client.httpRequest(Method.GET, ArrClient.apiUri(baseUrl, endpoint), Some(apiKey)))

  private def getRssFromPlexToken(client: HttpClient)(token: String, rssType: String): IO[Option[String]] = {
    val url = Uri
      .unsafeFromString("https://discover.provider.plex.tv/rss")
      .withQueryParam("X-Plex-Token", token)
      .withQueryParam("X-Plex-Client-Identifier", "watchlistarr")

    val body = Json.obj(("feedType", Json.fromString(rssType)))

    client.httpRequest(Method.POST, url, None, Some(body)).map {
      case Left(err) =>
        logger.warn(s"Unable to generate an RSS feed ($rssType): $err")
        None
      case Right(json) =>
        json.as[RssFeedGenerated].map(_.RSSInfo.headOption.map(_.url)) match {
          case Left(err) =>
            logger.warn(s"Unable to decode RSS generation response ($rssType): $err")
            None
          case Right(url) =>
            // The feed URL is a secret, never log it
            url.foreach(_ => logger.info(s"Generated Plex RSS feed ($rssType)"))
            url
        }
    }
  }
}
