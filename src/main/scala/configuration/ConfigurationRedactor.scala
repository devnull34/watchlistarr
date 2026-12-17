package configuration

import http.HttpClient

/** Renders the configuration for logging with every secret (API keys, tokens, passwords, webhook URLs, RSS feed ids,
  * user info in base URLs) redacted.
  */
object ConfigurationRedactor {

  private val Redacted = "REDACTED"

  def redactToString(config: Configuration): String = {
    val plex = config.plexConfiguration

    s"""
       |Configuration:
       |  refreshInterval: ${config.refreshInterval.toSeconds} seconds
       |  fullSyncInterval: ${config.fullSyncInterval.toMinutes} minutes
       |
       |${sonarrSection(config.sonarrInstances)}
       |${radarrSection(config.radarrInstances)}
       |  PlexConfiguration:
       |    plexWatchlistUrls: ${plex.plexWatchlistUrls.map(HttpClient.redact).mkString(", ")}
       |    plexTokens: ${plex.plexTokens.map(_ => Redacted).mkString(", ")}
       |    skipFriendSync: ${plex.skipFriendSync}
       |    friendsInclude: ${if (plex.friendsInclude.isEmpty) "all" else plex.friendsInclude.mkString(", ")}
       |    friendsExclude: ${plex.friendsExclude.mkString(", ")}
       |    perUserTags: ${plex.perUserTags}
       |
       |${mediaServerSection(config.mediaServers)}
       |${notificationSection(config.notifications)}
       |${webUiSection(config.webui)}""".stripMargin
  }

  private def webUiSection(w: WebUiConfiguration): String =
    s"""  WebUiConfiguration:
       |    enabled: ${w.enabled}
       |    http: ${if (w.httpEnabled) s"port ${w.httpPort}" else "disabled"}
       |    https: ${if (w.httpsEnabled) s"port ${w.httpsPort}" else "disabled"}
       |    tlsKeystorePath: ${w.tlsKeystorePath.getOrElse("auto-generated")}
       |    tlsKeystorePassword: ${w.tlsKeystorePassword.fold("not set")(_ => Redacted)}
       |    tlsHostnames: ${if (w.tlsHostnames.isEmpty) "none" else w.tlsHostnames.mkString(", ")}
       |""".stripMargin

  private def sonarrSection(instances: List[SonarrConfiguration]): String =
    if (instances.isEmpty) "  SonarrConfiguration: not configured (shows will be skipped)\n"
    else
      instances.map { s =>
        s"""  SonarrConfiguration (${s.name}):
           |    sonarrBaseUrl: ${HttpClient.redact(s.sonarrBaseUrl)}
           |    sonarrApiKey: $Redacted
           |    sonarrQualityProfileId: ${s.sonarrQualityProfileId}
           |    sonarrRootFolder: ${s.sonarrRootFolder}
           |    sonarrBypassIgnored: ${s.sonarrBypassIgnored}
           |    sonarrSeasonMonitoring: ${s.sonarrSeasonMonitoring}
           |    sonarrLanguageProfileId: ${s.sonarrLanguageProfileId.fold("not used (Sonarr v4+)")(_.toString)}
           |    sonarrTagIds: ${s.sonarrTagIds.mkString(",")}
           |    sonarrAnimeRootFolder: ${s.sonarrAnimeRootFolder.getOrElse("same as sonarrRootFolder")}
           |    sonarrAnimeQualityProfileId: ${s.sonarrAnimeQualityProfileId.fold("same as sonarrQualityProfileId")(_.toString)}
           |    routing: ${routing(s.routing)}
           |""".stripMargin
      }.mkString("\n")

  private def radarrSection(instances: List[RadarrConfiguration]): String =
    if (instances.isEmpty) "  RadarrConfiguration: not configured (movies will be skipped)\n"
    else
      instances.map { r =>
        s"""  RadarrConfiguration (${r.name}):
           |    radarrBaseUrl: ${HttpClient.redact(r.radarrBaseUrl)}
           |    radarrApiKey: $Redacted
           |    radarrQualityProfileId: ${r.radarrQualityProfileId}
           |    radarrRootFolder: ${r.radarrRootFolder}
           |    radarrBypassIgnored: ${r.radarrBypassIgnored}
           |    radarrAvailability: ${r.radarrAvailability.getOrElse("not set")}
           |    radarrSkipUnreleased: ${r.radarrSkipUnreleased}
           |    radarrTagIds: ${r.radarrTagIds.mkString(",")}
           |    routing: ${routing(r.routing)}
           |""".stripMargin
      }.mkString("\n")

  private def routing(r: InstanceRouting): String =
    if (!r.hasFilters) s"default=${r.isDefault}"
    else
      List("genres" -> r.genres, "sources" -> r.sources, "users" -> r.users)
        .collect { case (label, values) if values.nonEmpty => s"$label=${values.mkString("|")}" }
        .mkString("", ", ", s", default=${r.isDefault}")

  private def mediaServerSection(servers: List[MediaServerConfig]): String =
    if (servers.isEmpty) "  MediaServers: none (Jellyfin/Emby favorites sync disabled)\n"
    else
      servers.map { m =>
        s"""  MediaServer (${m.name}):
           |    type: ${m.serverType}
           |    baseUrl: ${HttpClient.redact(m.baseUrl)}
           |    apiKey: $Redacted
           |    users: ${if (m.users.isEmpty) "all" else m.users.mkString(", ")}
           |    enabled: ${m.enabled}
           |""".stripMargin
      }.mkString("\n")

  private def notificationSection(n: NotificationConfiguration): String = {
    def secret(value: Option[String]): String = value.fold("not set")(_ => Redacted)
    s"""  NotificationConfiguration:
       |    enabled: ${n.enabled}
       |    discordWebhookUrl: ${secret(n.discordWebhookUrl)}
       |    slackWebhookUrl: ${secret(n.slackWebhookUrl)}
       |    webhookUrl: ${secret(n.webhookUrl)}
       |    ntfyUrl: ${secret(n.ntfyUrl)}
       |    ntfyTopic: ${secret(n.ntfyTopic)}
       |    gotifyUrl: ${secret(n.gotifyUrl)}
       |    gotifyToken: ${secret(n.gotifyToken)}
       |    ntfyAuth: ${if (n.ntfyToken.isDefined) "token" else if (n.ntfyUsername.isDefined) "basic" else "none"}
       |    telegram: ${n.telegram.fold("not set")(_ => "configured")}
       |    pushover: ${n.pushover.fold("not set")(_ => "configured")}
       |    pushbullet: ${n.pushbullet.fold("not set")(_ => "configured")}
       |    email: ${n.email.fold("not set")(e => s"${e.host}:${e.port} (${if (e.tls) "tls" else if (e.starttls) "starttls" else "plain"}), ${e.to.size} recipient(s)")}
       |    events: movieAdded=${n.onMovieAdded}, seriesAdded=${n.onSeriesAdded}, error=${n.onError}, tokenExpired=${n.onTokenExpired}
       |""".stripMargin
  }
}
