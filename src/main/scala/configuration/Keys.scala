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
}
