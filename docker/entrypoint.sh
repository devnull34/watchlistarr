#!/bin/bash
# Maps container environment variables to -D system properties for watchlistarr.

# Lean JVM defaults for this small, mostly idle service (the JVM reads JAVA_TOOL_OPTIONS itself). Without a cap the heap
# could grow to a share of the host's RAM when no container memory limit is set. Set JAVA_TOOL_OPTIONS to replace them;
# JAVA_OPTS (read by the sbt-native-packager launcher) is still passed through and wins for options given in both.
if [ -z "${JAVA_TOOL_OPTIONS:-}" ]; then
  export JAVA_TOOL_OPTIONS="-Xms32m -Xmx192m -XX:MaxMetaspaceSize=96m -XX:+UseSerialGC -XX:+ExitOnOutOfMemoryError"
fi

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
  NTFY_TOKEN=notifications.ntfyToken
  NTFY_USERNAME=notifications.ntfyUsername
  NTFY_PASSWORD=notifications.ntfyPassword
  TELEGRAM_BOT_TOKEN=notifications.telegram.botToken
  TELEGRAM_CHAT_ID=notifications.telegram.chatId
  TELEGRAM_DISABLE_NOTIFICATION=notifications.telegram.disableNotification
  PUSHOVER_APP_TOKEN=notifications.pushover.appToken
  PUSHOVER_USER_KEY=notifications.pushover.userKey
  PUSHOVER_PRIORITY=notifications.pushover.priority
  PUSHOVER_SOUND=notifications.pushover.sound
  PUSHOVER_DEVICE=notifications.pushover.device
  PUSHBULLET_ACCESS_TOKEN=notifications.pushbullet.accessToken
  PUSHBULLET_CHANNEL_TAG=notifications.pushbullet.channelTag
  PUSHBULLET_DEVICE_IDEN=notifications.pushbullet.deviceIden
  SMTP_HOST=notifications.email.host
  SMTP_PORT=notifications.email.port
  SMTP_TLS=notifications.email.tls
  SMTP_STARTTLS=notifications.email.starttls
  SMTP_USERNAME=notifications.email.username
  SMTP_PASSWORD=notifications.email.password
  EMAIL_FROM=notifications.email.from
  EMAIL_TO=notifications.email.to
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
  WEBUI_TLS_HOSTNAMES=webui.tlsHostnames
)

for mapping in "${MAPPINGS[@]}"; do
  env_name="${mapping%%=*}"
  if [ -n "${!env_name}" ]; then
    CMD+=("-D${mapping#*=}=${!env_name}")
  fi
done

# Optional PUID/PGID: run as that user (files written to /app/config then belong to it) instead of root.
if [ -n "${PUID:-}" ] && [ "$(id -u)" = "0" ]; then
  PGID="${PGID:-$PUID}"
  mkdir -p /app/config
  chown -R "${PUID}:${PGID}" /app/config
  exec su-exec "${PUID}:${PGID}" "${CMD[@]}" "$@"
fi

exec "${CMD[@]}" "$@"