#!/bin/sh
# Docker HEALTHCHECK: probes the unauthenticated /healthz endpoint over HTTP, falling back to HTTPS (self-signed, -k).
HTTP_PORT="${WEBUI_HTTP_PORT:-${METRICS_PORT:-9090}}"
HTTPS_PORT="${WEBUI_HTTPS_PORT:-9443}"

if [ "${WEBUI_HTTP_ENABLED:-true}" != "false" ]; then
  curl -fsS -o /dev/null --max-time 8 "http://127.0.0.1:${HTTP_PORT}/healthz" && exit 0
fi
curl -fsSk -o /dev/null --max-time 8 "https://127.0.0.1:${HTTPS_PORT}/healthz" && exit 0
exit 1
