#!/bin/sh
# Docker HEALTHCHECK: probes the unauthenticated /healthz endpoint over HTTP, falling back to HTTPS (self-signed, -k).
# The app records its active listeners ("http 9090" / "https 9443" lines) in the port file, so ports configured in
# config.yaml or the Web UI are found; environment variables are only the fallback before the file exists.
PORT_FILE="${WATCHLISTARR_HEALTH_PORT_FILE:-/tmp/watchlistarr-health-port}"
if [ -s "$PORT_FILE" ]; then
  while read -r scheme port; do
    case "$scheme" in
      http)  curl -fsS -o /dev/null --max-time 8 "http://127.0.0.1:${port}/healthz" && exit 0 ;;
      https) curl -fsSk -o /dev/null --max-time 8 "https://127.0.0.1:${port}/healthz" && exit 0 ;;
    esac
  done < "$PORT_FILE"
  exit 1
fi

HTTP_PORT="${WEBUI_HTTP_PORT:-${METRICS_PORT:-9090}}"
HTTPS_PORT="${WEBUI_HTTPS_PORT:-9443}"

if [ "${WEBUI_HTTP_ENABLED:-true}" != "false" ]; then
  curl -fsS -o /dev/null --max-time 8 "http://127.0.0.1:${HTTP_PORT}/healthz" && exit 0
fi
curl -fsSk -o /dev/null --max-time 8 "https://127.0.0.1:${HTTPS_PORT}/healthz" && exit 0
exit 1
