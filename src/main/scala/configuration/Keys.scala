package configuration

private[configuration] object Keys {
  val intervalSeconds = "interval.seconds"

  val sonarrBaseUrl             = "sonarr.baseUrl"
  val sonarrApiKey              = "sonarr.apikey"
  val sonarrQualityProfile      = "sonarr.qualityProfile"
  val sonarrRootFolder          = "sonarr.rootFolder"
  val sonarrBypassIgnored       = "sonarr.bypassIgnored"
  val sonarrSeasonMonitoring    = "sonarr.seasonMonitoring"
  val sonarrTags                = "sonarr.tags"
  val sonarrAnimeRootFolder     = "sonarr.animeRootFolder"
  val sonarrAnimeQualityProfile = "sonarr.animeQualityProfile"

  val radarrBaseUrl        = "radarr.baseUrl"
  val radarrApiKey         = "radarr.apikey"
  val radarrQualityProfile = "radarr.qualityProfile"
  val radarrAvailability   = "radarr.availability"
  val radarrRootFolder     = "radarr.rootFolder"
  val radarrBypassIgnored  = "radarr.bypassIgnored"
  val radarrTags           = "radarr.tags"
  val radarrSkipUnreleased = "radarr.skipUnreleased"
  val metricsEnabled       = "metrics.enabled"
  val metricsPort          = "metrics.port"
  val runOnce              = "run.once"

  val plexWatchlist1   = "plex.watchlist1"
  val plexWatchlist2   = "plex.watchlist2"
  val plexToken        = "plex.token"
  val skipFriendSync   = "plex.skipfriendsync"
  val friendsInclude   = "plex.friends.include"
  val friendsExclude   = "plex.friends.exclude"
  val perUserTags      = "plex.perUserTags"
  val fullSyncInterval = "plex.fullSyncInterval"

  /** Legacy single-instance prefixes (`sonarr.baseUrl`, ...) and list prefixes (`sonarrInstances.0.baseUrl`, ...). */
  val sonarrPrefix          = "sonarr"
  val radarrPrefix          = "radarr"
  val sonarrInstancesPrefix = "sonarrInstances"
  val radarrInstancesPrefix = "radarrInstances"
  val jellyfinPrefix        = "jellyfin"
  val embyPrefix            = "emby"
  val jellyfinInstances     = "jellyfinInstances"
  val embyInstances         = "embyInstances"

  /** Keys relative to an instance prefix. */
  object Instance {
    val baseUrl             = "baseUrl"
    val apiKey              = "apikey"
    val name                = "name"
    val qualityProfile      = "qualityProfile"
    val rootFolder          = "rootFolder"
    val bypassIgnored       = "bypassIgnored"
    val seasonMonitoring    = "seasonMonitoring"
    val tags                = "tags"
    val animeRootFolder     = "animeRootFolder"
    val animeQualityProfile = "animeQualityProfile"
    val availability        = "availability"
    val skipUnreleased      = "skipUnreleased"
    val routingGenres       = "routing.genres"
    val routingSources      = "routing.sources"
    val routingUsers        = "routing.users"
    val routingDefault      = "routing.default"
    val users               = "users"
    val enabled             = "enabled"
  }

  /** Upper bound when scanning `<list>.<index>.*` keys. */
  val MaxInstances = 32

  val notificationsEnabled        = "notifications.enabled"
  val notificationsDiscord        = "notifications.discordWebhookUrl"
  val notificationsSlack          = "notifications.slackWebhookUrl"
  val notificationsWebhook        = "notifications.webhookUrl"
  val notificationsNtfyUrl        = "notifications.ntfyUrl"
  val notificationsNtfyTopic      = "notifications.ntfyTopic"
  val notificationsGotifyUrl      = "notifications.gotifyUrl"
  val notificationsGotifyToken    = "notifications.gotifyToken"
  val notificationsOnMovieAdded   = "notifications.onMovieAdded"
  val notificationsOnSeriesAdded  = "notifications.onSeriesAdded"
  val notificationsOnError        = "notifications.onError"
  val notificationsOnTokenExpired = "notifications.onTokenExpired"

  val webuiEnabled             = "webui.enabled"
  val webuiHttpEnabled         = "webui.httpEnabled"
  val webuiHttpPort            = "webui.httpPort"
  val webuiHttpsEnabled        = "webui.httpsEnabled"
  val webuiHttpsPort           = "webui.httpsPort"
  val webuiTlsKeystorePath     = "webui.tlsKeystorePath"
  val webuiTlsKeystorePassword = "webui.tlsKeystorePassword"

  val logLevel  = "log.level"
  val logFormat = "log.format"
}
