#!/bin/bash
# Docker entrypoint for watchlistarr: JVM defaults and optional PUID/PGID.

# Lean JVM defaults for this small, mostly idle service (the JVM reads JAVA_TOOL_OPTIONS itself). Without a cap the heap
# could grow to a share of the host's RAM when no container memory limit is set. Set JAVA_TOOL_OPTIONS to replace them;
# JAVA_OPTS (read by the sbt-native-packager launcher) is still passed through and wins for options given in both.
if [ -z "${JAVA_TOOL_OPTIONS:-}" ]; then
  export JAVA_TOOL_OPTIONS="-Xms32m -Xmx192m -XX:MaxMetaspaceSize=96m -XX:+UseSerialGC -XX:+ExitOnOutOfMemoryError"
fi

# Configuration environment variables (SONARR_API_KEY, PLEX_TOKEN, ...) are read by the application itself (see
# src/main/scala/configuration/SystemPropertyReader.scala) instead of being passed as -D arguments, so API keys, tokens and
# passwords never show up in the process list.
CMD=("/app/bin/watchlistarr")

# Optional PUID/PGID: run as that user (files written to /app/config then belong to it) instead of root.
if [ -n "${PUID:-}" ] && [ "$(id -u)" = "0" ]; then
  PGID="${PGID:-$PUID}"
  mkdir -p /app/config
  chown -R "${PUID}:${PGID}" /app/config
  exec su-exec "${PUID}:${PGID}" "${CMD[@]}" "$@"
fi

exec "${CMD[@]}" "$@"