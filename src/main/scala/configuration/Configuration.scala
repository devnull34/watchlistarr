package configuration

import model.Item
import org.http4s.Uri

import scala.concurrent.duration.FiniteDuration

/** At least one Sonarr or Radarr instance is configured, unless the Web UI is enabled: then the app also starts with
  * an empty configuration so the user can finish the setup in the browser (see [[syncReady]]).
  *
  * @param sonarrInstances
  *   every configured Sonarr instance (legacy `sonarr:` block first, then `sonarrInstances:`)
  * @param radarrInstances
  *   every configured Radarr instance (legacy `radarr:` block first, then `radarrInstances:`)
  * @param mediaServers
  *   Jellyfin/Emby servers whose user favorites are synced
  */
case class Configuration(
    refreshInterval: FiniteDuration,
    fullSyncInterval: FiniteDuration,
    sonarrInstances: List[SonarrConfiguration],
    radarrInstances: List[RadarrConfiguration],
    plexConfiguration: PlexConfiguration,
    metricsEnabled: Boolean = true,
    metricsPort: Int = 9090,
    runOnce: Boolean = false,
    notifications: NotificationConfiguration = NotificationConfiguration(),
    mediaServers: List[MediaServerConfig] = Nil,
    webui: WebUiConfiguration = WebUiConfiguration(),
    logLevel: Option[String] = None,
    logFormat: Option[String] = None
) {

  /** Whether there is anything to sync to: at least one Sonarr or Radarr instance. */
  def syncReady: Boolean = sonarrInstances.nonEmpty || radarrInstances.nonEmpty

  /** The first (primary) Sonarr instance, for single-instance call sites. */
  def sonarrConfiguration: Option[SonarrConfiguration] = sonarrInstances.headOption

  /** The first (primary) Radarr instance, for single-instance call sites. */
  def radarrConfiguration: Option[RadarrConfiguration] = radarrInstances.headOption

  def sonarr: Option[SonarrConfiguration] = sonarrConfiguration

  def radarr: Option[RadarrConfiguration] = radarrConfiguration
}

/** Decides which items a Sonarr/Radarr instance receives.
  *
  * Within one dimension any value may match (OR, case-insensitive); all non-empty dimensions must match (AND).
  *
  * @param genres
  *   item genres (e.g. `anime`, `kids`)
  * @param sources
  *   where the item came from: `plex`, `jellyfin` or `emby`
  * @param users
  *   users who requested the item (Plex friends, Jellyfin/Emby users)
  * @param isDefault
  *   whether the instance receives items that no filtered instance claimed
  */
case class InstanceRouting(
    genres: List[String] = Nil,
    sources: List[String] = Nil,
    users: List[String] = Nil,
    isDefault: Boolean = true
) {
  def hasFilters: Boolean = genres.nonEmpty || sources.nonEmpty || users.nonEmpty

  /** True if the item satisfies every configured filter. Always false without filters. */
  def matches(item: Item): Boolean = {
    def anyOf(filter: List[String], values: Iterable[String]): Boolean =
      filter.isEmpty || filter.exists(f => values.exists(_.equalsIgnoreCase(f)))

    hasFilters && anyOf(genres, item.genres) && anyOf(sources, List(item.source)) && anyOf(users, item.users)
  }
}

object InstanceRouting {

  /** Selects the instances an item is sent to:
    *   1. instances whose explicit filters match the item;
    *   1. otherwise default instances without filters;
    *   1. otherwise any default instance (filtered instances keep `isDefault = true` unless disabled);
    *   1. otherwise, when no instance uses filters at all, every instance.
    */
  def select[A](instances: List[A], item: Item)(routing: A => InstanceRouting): List[A] = {
    lazy val matching   = instances.filter(i => routing(i).matches(item))
    lazy val unfiltered = instances.filter(i => routing(i).isDefault && !routing(i).hasFilters)
    lazy val defaults   = instances.filter(i => routing(i).isDefault)

    if (matching.nonEmpty) matching
    else if (unfiltered.nonEmpty) unfiltered
    else if (defaults.nonEmpty) defaults
    else if (instances.forall(i => !routing(i).hasFilters)) instances
    else Nil
  }
}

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
    sonarrAnimeQualityProfileId: Option[Int] = None,
    name: String = "default",
    routing: InstanceRouting = InstanceRouting()
)

case class RadarrConfiguration(
    radarrBaseUrl: Uri,
    radarrApiKey: String,
    radarrQualityProfileId: Int,
    radarrAvailability: Option[String],
    radarrRootFolder: String,
    radarrBypassIgnored: Boolean,
    radarrTagIds: Set[Int],
    radarrSkipUnreleased: Boolean = false,
    name: String = "default",
    routing: InstanceRouting = InstanceRouting()
)

/** Outbound notifications. Every configured channel receives every enabled event. */
case class NotificationConfiguration(
    enabled: Boolean = false,
    discordWebhookUrl: Option[String] = None,
    slackWebhookUrl: Option[String] = None,
    webhookUrl: Option[String] = None,
    ntfyUrl: Option[String] = None,
    ntfyTopic: Option[String] = None,
    gotifyUrl: Option[String] = None,
    gotifyToken: Option[String] = None,
    onMovieAdded: Boolean = true,
    onSeriesAdded: Boolean = true,
    onError: Boolean = true,
    onTokenExpired: Boolean = true,
    ntfyToken: Option[String] = None,
    ntfyUsername: Option[String] = None,
    ntfyPassword: Option[String] = None,
    telegram: Option[TelegramConfiguration] = None,
    pushover: Option[PushoverConfiguration] = None,
    pushbullet: Option[PushbulletConfiguration] = None,
    email: Option[EmailConfiguration] = None
) {

  /** Every configured secret value, masked out of delivery error messages. */
  def secrets: List[String] =
    (List(discordWebhookUrl, slackWebhookUrl, webhookUrl, ntfyUrl, ntfyToken, ntfyPassword, gotifyUrl, gotifyToken).flatten ++
      telegram.toList.flatMap(t => List(t.botToken, t.chatId)) ++
      pushover.toList.flatMap(p => List(p.appToken, p.userKey)) ++
      pushbullet.toList.map(_.accessToken) ++
      email.toList.flatMap(_.password.toList)).filter(_.length >= 4)
}

/** Telegram Bot API (`sendMessage`). */
case class TelegramConfiguration(botToken: String, chatId: String, disableNotification: Boolean = false)

/** Pushover (`/1/messages.json`). `priority` ranges from -2 to 2. */
case class PushoverConfiguration(
    appToken: String,
    userKey: String,
    priority: Option[Int] = None,
    sound: Option[String] = None,
    device: Option[String] = None
)

/** Pushbullet note pushes, to all devices, one device (`deviceIden`) or a channel (`channelTag`). */
case class PushbulletConfiguration(accessToken: String, channelTag: Option[String] = None, deviceIden: Option[String] = None)

/** SMTP email.
  *
  * @param tls
  *   implicit TLS (SMTPS, usually port 465)
  * @param starttls
  *   upgrade a plain connection with STARTTLS (usually port 587); required once enabled
  */
case class EmailConfiguration(
    host: String,
    port: Int = 587,
    tls: Boolean = false,
    starttls: Boolean = true,
    username: Option[String] = None,
    password: Option[String] = None,
    from: String,
    to: List[String]
)

/** A Jellyfin or Emby server.
  *
  * @param serverType
  *   `jellyfin` or `emby`, also used as the item source for routing
  * @param users
  *   user names whose favorites are synced (case-insensitive), empty = all users
  */
case class MediaServerConfig(
    name: String,
    serverType: String,
    baseUrl: Uri,
    apiKey: String,
    users: List[String] = Nil,
    enabled: Boolean = true
) {
  def includesUser(userName: String): Boolean = users.isEmpty || users.exists(_.equalsIgnoreCase(userName))
}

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

/** Built-in HTTP/HTTPS server settings. `/metrics` and `/healthz` are always served on the HTTP port; the Web UI and its
  * `/api` routes only when `enabled`.
  *
  * @param tlsKeystorePath
  *   PKCS12 keystore for HTTPS. When unset, a self-signed keystore is generated (`config/watchlistarr.p12`); a configured
  *   path that does not exist is an error
  * @param tlsHostnames
  *   extra DNS names / IP addresses for the generated self-signed certificate
  */
case class WebUiConfiguration(
    enabled: Boolean = false,
    httpEnabled: Boolean = true,
    httpPort: Int = 9090,
    httpsEnabled: Boolean = false,
    httpsPort: Int = 9443,
    tlsKeystorePath: Option[String] = None,
    tlsKeystorePassword: Option[String] = None,
    tlsHostnames: List[String] = Nil
)
