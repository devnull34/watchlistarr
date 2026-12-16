package configuration

import org.http4s.Uri

import scala.concurrent.duration.FiniteDuration

/** At least one of `sonarrConfiguration` / `radarrConfiguration` is always defined. */
case class Configuration(
    refreshInterval: FiniteDuration,
    fullSyncInterval: FiniteDuration,
    sonarrConfiguration: Option[SonarrConfiguration],
    radarrConfiguration: Option[RadarrConfiguration],
    plexConfiguration: PlexConfiguration,
    metricsEnabled: Boolean = true,
    metricsPort: Int = 9090,
    runOnce: Boolean = false
)

case class SonarrConfiguration(
    sonarrBaseUrl: Uri,
    sonarrApiKey: String,
    sonarrQualityProfileId: Int,
    sonarrRootFolder: String,
    sonarrBypassIgnored: Boolean,
    sonarrSeasonMonitoring: String,
    sonarrLanguageProfileId: Option[Int],
    sonarrTagIds: Set[Int],
    sonarrAnimeRootFolder: Option[String] = None,
    sonarrAnimeQualityProfileId: Option[Int] = None
)

case class RadarrConfiguration(
    radarrBaseUrl: Uri,
    radarrApiKey: String,
    radarrQualityProfileId: Int,
    radarrAvailability: Option[String],
    radarrRootFolder: String,
    radarrBypassIgnored: Boolean,
    radarrTagIds: Set[Int],
    radarrSkipUnreleased: Boolean = false
)

/** @param friendsInclude
  *   if non-empty, only these Plex friends (usernames, case-insensitive) are synced
  * @param friendsExclude
  *   Plex friends (usernames, case-insensitive) that are never synced
  * @param perUserTags
  *   tag items in Sonarr/Radarr with the username of the friend who watchlisted them
  */
case class PlexConfiguration(
    plexWatchlistUrls: Set[Uri],
    plexTokens: Set[String],
    skipFriendSync: Boolean,
    friendsInclude: Set[String] = Set.empty,
    friendsExclude: Set[String] = Set.empty,
    perUserTags: Boolean = false
) {
  def isFriendAllowed(username: String): Boolean =
    (friendsInclude.isEmpty || friendsInclude.exists(_.equalsIgnoreCase(username))) &&
      !friendsExclude.exists(_.equalsIgnoreCase(username))
}
