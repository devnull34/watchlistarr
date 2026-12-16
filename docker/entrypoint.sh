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
  REFRESH_INTERVAL_SECONDS=interval.seconds
  ALLOW_MOVIE_DELETING=delete.movie
  ALLOW_ENDED_SHOW_DELETING=delete.endedShow
  ALLOW_CONTINUING_SHOW_DELETING=delete.continuingShow
  DELETE_INTERVAL_DAYS=delete.interval.days
  LOG_LEVEL=log.level
)

for mapping in "${MAPPINGS[@]}"; do
  env_name="${mapping%%=*}"
  if [ -n "${!env_name}" ]; then
    CMD+=("-D${mapping#*=}=${!env_name}")
  fi
done

exec "${CMD[@]}" "$@"
