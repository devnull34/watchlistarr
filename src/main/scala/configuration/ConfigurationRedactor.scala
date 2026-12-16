package configuration

import http.HttpClient

object ConfigurationRedactor {
  def redactToString(config: Configuration): String = {
    val sonarr = config.sonarrConfiguration.fold("  SonarrConfiguration: not configured (shows will be skipped)\n") { s =>
      s"""  SonarrConfiguration:
         |    sonarrBaseUrl: ${s.sonarrBaseUrl}
         |    sonarrApiKey: REDACTED
         |    sonarrQualityProfileId: ${s.sonarrQualityProfileId}
         |    sonarrRootFolder: ${s.sonarrRootFolder}
         |    sonarrBypassIgnored: ${s.sonarrBypassIgnored}
         |    sonarrSeasonMonitoring: ${s.sonarrSeasonMonitoring}
         |    sonarrLanguageProfileId: ${s.sonarrLanguageProfileId.fold("not used (Sonarr v4+)")(_.toString)}
         |    sonarrTagIds: ${s.sonarrTagIds.mkString(",")}
         |    sonarrAnimeRootFolder: ${s.sonarrAnimeRootFolder.getOrElse("same as sonarrRootFolder")}
         |    sonarrAnimeQualityProfileId: ${s.sonarrAnimeQualityProfileId.fold("same as sonarrQualityProfileId")(_.toString)}
         |""".stripMargin
    }
    val radarr = config.radarrConfiguration.fold("  RadarrConfiguration: not configured (movies will be skipped)\n") { r =>
      s"""  RadarrConfiguration:
         |    radarrBaseUrl: ${r.radarrBaseUrl}
         |    radarrApiKey: REDACTED
         |    radarrQualityProfileId: ${r.radarrQualityProfileId}
         |    radarrRootFolder: ${r.radarrRootFolder}
         |    radarrBypassIgnored: ${r.radarrBypassIgnored}
         |    radarrAvailability: ${r.radarrAvailability.getOrElse("not set")}
         |    radarrSkipUnreleased: ${r.radarrSkipUnreleased}
         |    radarrTagIds: ${r.radarrTagIds.mkString(",")}
         |""".stripMargin
    }
    val plex = config.plexConfiguration

    s"""
       |Configuration:
       |  refreshInterval: ${config.refreshInterval.toSeconds} seconds
       |  fullSyncInterval: ${config.fullSyncInterval.toMinutes} minutes
       |
       |$sonarr
       |$radarr
       |  PlexConfiguration:
       |    plexWatchlistUrls: ${plex.plexWatchlistUrls.map(HttpClient.redact).mkString(", ")}
       |    plexTokens: ${plex.plexTokens.map(_ => "REDACTED").mkString(", ")}
       |    skipFriendSync: ${plex.skipFriendSync}
       |    friendsInclude: ${if (plex.friendsInclude.isEmpty) "all" else plex.friendsInclude.mkString(", ")}
       |    friendsExclude: ${plex.friendsExclude.mkString(", ")}
       |    perUserTags: ${plex.perUserTags}
       |""".stripMargin
  }
}
