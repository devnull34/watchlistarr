#!/bin/bash
# Maps container environment variables to -D system properties for watchlistarr.

# Container-aware JVM defaults. The sbt-native-packager launcher reads $JAVA_OPTS from the environment.
# (Previously "-Xmx100m" was appended after the app args, where the launcher treated it as an application
# argument and silently ignored it, leaving the heap unbounded relative to the container limit.)
# User-supplied JAVA_OPTS come last so they override these defaults (e.g. JAVA_OPTS="-XX:MaxRAMPercentage=50").
export JAVA_OPTS="-XX:+UseContainerSupport -XX:MaxRAMPercentage=75.0 -XX:+UseG1GC -XX:+UseStringDeduplication -XX:+ExitOnOutOfMemoryError ${JAVA_OPTS:-}"

CMD=("/app/bin/watchlistarr")

# ENV_VAR=system.property
MAPPINGS=(
  SONARR_API_KEY=sonarr.apikey
  SONARR_BASE_URL=sonarr.baseUrl
  SONARR_QUALITY_PROFILE=sonarr.qualityProfile
  SONARR_ROOT_FOLDER=sonarr.rootFolder
  SONARR_BYPASS_IGNORED=sonarr.bypassIgnored
  SONARR_SEASON_MONITORING=sonarr.seasonMonitoring
  SONARR_TAGS=sonarr.tags
  SONARR_ANIME_ROOT_FOLDER=sonarr.animeRootFolder
  SONARR_ANIME_QUALITY_PROFILE=sonarr.animeQualityProfile
  RADARR_API_KEY=radarr.apikey
  RADARR_BASE_URL=radarr.baseUrl
  RADARR_QUALITY_PROFILE=radarr.qualityProfile
  RADARR_ROOT_FOLDER=radarr.rootFolder
  RADARR_AVAILABILITY=radarr.availability
  RADARR_BYPASS_IGNORED=radarr.bypassIgnored
  RADARR_TAGS=radarr.tags
  PLEX_WATCHLIST_URL_1=plex.watchlist1
  PLEX_WATCHLIST_URL_2=plex.watchlist2
  PLEX_TOKEN=plex.token
  SKIP_FRIEND_SYNC=plex.skipfriendsync
  PLEX_FRIENDS_INCLUDE=plex.friends.include
  PLEX_FRIENDS_EXCLUDE=plex.friends.exclude
  PLEX_PER_USER_TAGS=plex.perUserTags
  PLEX_FULL_SYNC_INTERVAL=plex.fullSyncInterval
  REFRESH_INTERVAL_SECONDS=interval.seconds
  HEALTHCHECK_FILE=healthcheck.file
  LOG_LEVEL=log.level
  RADARR_SKIP_UNRELEASED=radarr.skipUnreleased
  METRICS_ENABLED=metrics.enabled
  METRICS_PORT=metrics.port
  RUN_ONCE=run.once
  LOG_FORMAT=log.format
  NOTIFICATIONS_ENABLED=notifications.enabled
  DISCORD_WEBHOOK_URL=notifications.discordWebhookUrl
  SLACK_WEBHOOK_URL=notifications.slackWebhookUrl
  WEBHOOK_URL=notifications.webhookUrl
  NTFY_URL=notifications.ntfyUrl
  NTFY_TOPIC=notifications.ntfyTopic
  GOTIFY_URL=notifications.gotifyUrl
  GOTIFY_TOKEN=notifications.gotifyToken
  NOTIFY_ON_MOVIE_ADDED=notifications.onMovieAdded
  NOTIFY_ON_SERIES_ADDED=notifications.onSeriesAdded
  NOTIFY_ON_ERROR=notifications.onError
  NOTIFY_ON_TOKEN_EXPIRED=notifications.onTokenExpired
  JELLYFIN_BASE_URL=jellyfin.baseUrl
  JELLYFIN_API_KEY=jellyfin.apikey
  JELLYFIN_USERS=jellyfin.users
  EMBY_BASE_URL=emby.baseUrl
  EMBY_API_KEY=emby.apikey
  EMBY_USERS=emby.users
  WEBUI_ENABLED=webui.enabled
  WEBUI_HTTP_ENABLED=webui.httpEnabled
  WEBUI_HTTP_PORT=webui.httpPort
  WEBUI_HTTPS_ENABLED=webui.httpsEnabled
  WEBUI_HTTPS_PORT=webui.httpsPort
  WEBUI_TLS_KEYSTORE_PATH=webui.tlsKeystorePath
  WEBUI_TLS_KEYSTORE_PASSWORD=webui.tlsKeystorePassword
)

for mapping in "${MAPPINGS[@]}"; do
  env_name="${mapping%%=*}"
  if [ -n "${!env_name}" ]; then
    CMD+=("-D${mapping#*=}=${!env_name}")
  fi
done

exec "${CMD[@]}" "$@"