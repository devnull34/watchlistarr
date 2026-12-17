<div align="center">
  <img src="assets/logo.png" alt="Watchlistarr" width="128" />
  <h1>Watchlistarr</h1>
  <p>Sync Plex watchlists (self and friends) to Sonarr and Radarr.</p>
</div>

---

Watchlistarr bridges Plex watchlists with your `*arr` stack as a lightweight headless service. It combines Plex Pass RSS feeds for low-latency updates with Plex GraphQL and metadata APIs for full-history and friend watchlist coverage.

## Features

- **Real-time + Full Sync** — Polls Plex Pass RSS feeds on a jittered interval (`REFRESH_INTERVAL_SECONDS`) and runs periodic full syncs (`PLEX_FULL_SYNC_INTERVAL`, default `19` min) across your own tokens and friends. Falls back cleanly to periodic full sync without Plex Pass.
- **Sonarr v4+ & Radarr v5–v7+ Ready** — Speaks `/api/v3` including Sonarr v4+ (where `/api/v3/languageprofile` was removed) and Radarr v5–v7+. Either Sonarr or Radarr can be omitted for movies-only or TV-only setups.
- **Friend Filtering & Per-User Tags** — Filter synced friends with `plex.friends.include` / `plex.friends.exclude` and optionally tag added media with the requesting user's Plex username (`PLEX_PER_USER_TAGS`).
- **Anime Routing** — Automatically detects Plex `Anime` genre shows and routes them with `seriesType: "anime"` to `SONARR_ANIME_ROOT_FOLDER` and `SONARR_ANIME_QUALITY_PROFILE`.
- **Exclusion & Release Filtering** — Respects Sonarr and Radarr import exclusions (`SONARR_BYPASS_IGNORED` / `RADARR_BYPASS_IGNORED`), guards against title+year duplicates, and can skip unreleased movies below `radarr.availability` (`RADARR_SKIP_UNRELEASED`).
- **Observability & Ops** — Exposes Prometheus `/metrics` and JSON `/healthz` (`METRICS_PORT`, default `9090`), supports structured JSON logging (`LOG_FORMAT=json`), one-shot cron execution (`--once` / `RUN_ONCE=true`), hot-reloadable `config.yaml`, and proactive Plex token expiry checks.
- **Hardened Runtime** — Runs on Eclipse Temurin Java 25 Alpine with container-aware memory limits, per-host API credential scoping, bounded HTTP/metadata caches, and a built-in Docker `HEALTHCHECK`.

## Docker Compose

```yaml
services:
  watchlistarr:
    image: ghcr.io/devnull34/watchlistarr:latest
    container_name: watchlistarr
    restart: unless-stopped
    environment:
      PLEX_TOKEN: your-plex-token
      SONARR_BASE_URL: http://sonarr:8989
      SONARR_API_KEY: your-sonarr-api-key
      RADARR_BASE_URL: http://radarr:7878
      RADARR_API_KEY: your-radarr-api-key
      REFRESH_INTERVAL_SECONDS: 120
      # SONARR_ANIME_ROOT_FOLDER: /anime
      # SONARR_ANIME_QUALITY_PROFILE: Anime
      # PLEX_PER_USER_TAGS: "true"
      # LOG_LEVEL: INFO
    volumes:
      - ./config:/app/config
```

> [!NOTE]
> `config.yaml` inside `/app/config` takes precedence over environment variables. On first run with an empty `/app/config`, Watchlistarr writes a commented [config-template.yaml](src/main/resources/config-template.yaml) for you.

## How Sync Works

| Method | Scope | Latency | Notes |
|---|---|---|---|
| **Plex Watchlist RSS** | Self + Friends | Seconds | Requires Plex Pass; capped at the 50 most recent items |
| **Plex GraphQL** | Friends | Periodic (`19` min default) | Full friend watchlists using only the main `PLEX_TOKEN` |
| **Plex Metadata API** | Self (per token) | Periodic (`19` min default) | Full watchlist for each configured `PLEX_TOKEN` |

## Common Environment Variables

| Variable | Required | Default | Description |
|---|---|---|---|
| `PLEX_TOKEN` | Yes | — | One or more Plex tokens (comma-separated) |
| `SONARR_BASE_URL` | No* | `localhost:8989` | Sonarr URL including scheme, port, and any base path |
| `SONARR_API_KEY` | No* | — | Sonarr API key (omit for movies-only) |
| `RADARR_BASE_URL` | No* | `localhost:7878` | Radarr URL including scheme, port, and any base path |
| `RADARR_API_KEY` | No* | — | Radarr API key (omit for TV-only) |
| `REFRESH_INTERVAL_SECONDS` | No | `60` | RSS poll interval in seconds (+ 0–20% jitter) |
| `PLEX_FULL_SYNC_INTERVAL` | No | `19` | Full sync interval (minutes or duration like `1 hour`) |
| `SKIP_FRIEND_SYNC` | No | `false` | Sync only your own token watchlists |
| `PLEX_PER_USER_TAGS` | No | `false` | Tag added media with the requesting friend's username |
| `RADARR_SKIP_UNRELEASED` | No | `false` | Skip Radarr movies whose status is below `radarr.availability` |
| `METRICS_ENABLED` | No | `true` | Enable Prometheus `/metrics` and JSON `/healthz` HTTP server |
| `METRICS_PORT` | No | `9090` | Port for `/metrics` and `/healthz` |
| `RUN_ONCE` | No | `false` | Run one full sync cycle and exit (or pass `--once`) |
| `LOG_FORMAT` | No | `text` | Console log format (`text` or `json`) |
| `LOG_LEVEL` | No | `INFO` | Logging verbosity (`INFO`, `DEBUG`, `WARN`, `ERROR`) |
| `WEBUI_ENABLED` | No | `false` | Serve the Web UI (setup, settings, live logs, config editor) |
| `WEBUI_HTTP_ENABLED` | No | `true` | HTTP listener (`/metrics`, `/healthz`, Web UI) |
| `WEBUI_HTTP_PORT` | No | `9090` | HTTP port (falls back to `METRICS_PORT`) |
| `WEBUI_HTTPS_ENABLED` | No | `false` | HTTPS listener |
| `WEBUI_HTTPS_PORT` | No | `9443` | HTTPS port |
| `WEBUI_TLS_KEYSTORE_PATH` | No | `config/watchlistarr.p12` | PKCS12 keystore; a self-signed one is generated when missing |
| `WEBUI_TLS_KEYSTORE_PASSWORD` | No | `watchlistarr` | Keystore password |

*\*At least one of `SONARR_API_KEY` or `RADARR_API_KEY` is required, unless the Web UI is enabled: then the container
starts with only `/app/config` mounted, you create the admin account in the browser, configure everything there and
syncing starts as soon as a valid configuration is saved.*

### Web UI

Set `WEBUI_ENABLED=true` (or `webui.enabled: true`) and open `http://<host>:9090`. The first visit creates the admin
account (stored as a PBKDF2 hash in `config/auth.json`, never in `config.yaml`). Tabs: **Status** (sync state, Plex
token, Sync Now, Test Notifications), **Settings** (Plex, Sonarr/Radarr instances with routing, Jellyfin/Emby,
notifications, Web UI/HTTPS, log level, password), **Live Logs** and **Config File** (raw `config.yaml` editor). Saving
validates, writes `config.yaml` atomically and applies it immediately, no restart needed (listener ports/HTTPS excepted).
`/metrics` and `/healthz` stay unauthenticated for Prometheus and the Docker `HEALTHCHECK`.

For all YAML and environment options (`sonarr.tags`, `sonarr.seasonMonitoring`, `plex.friends.include`/`exclude`, `radarr.availability`, etc.), see [CONFIGURATION.md](CONFIGURATION.md) and [config-template.yaml](src/main/resources/config-template.yaml).

## Requirements

- **Plex Token** ([finding an authentication token](https://support.plex.tv/articles/204059436-finding-an-authentication-token-x-plex-token/)) and Plex Pass for RSS sync
- **Friends' Watchlist Visibility** set to **Friends Only** or **Friends of Friends** in [Plex Account Settings](https://app.plex.tv/desktop/#!/settings/account)
- **Sonarr v3+** (v4 / nightly supported) and/or **Radarr v3+** (v5–v7+ supported)
- **Docker** or **Java 25** (image runs `eclipse-temurin:25-jre-alpine`)

## Build & Test

```bash
sbt test
docker build -t watchlistarr:local -f docker/Dockerfile .
```

## Assets

- [assets/logo.png](assets/logo.png) — 512×512 transparent PNG logo
- [assets/icon.png](assets/icon.png) — 128×128 transparent PNG for custom dashboard/app icons

## Links

- [Configuration Guide](CONFIGURATION.md) · [Changelog](CHANGELOG.md) · [License](LICENSE.md)
