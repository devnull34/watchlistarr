<div align="center">
  <img src="assets/logo.png" alt="Watchlistarr" width="128" />
  <h1>Watchlistarr</h1>
  <p>Sync Plex watchlists and Jellyfin/Emby favorites to Sonarr and Radarr.</p>
</div>

---

Watchlistarr is a small headless service with an optional Web UI. It reads what you and your friends want to watch
from Plex watchlists (RSS + full API sync) and Jellyfin/Emby favorites, then adds the missing movies and shows to one
or more Radarr and Sonarr instances, routed by genre, source or user.

It is **strictly additive**: it never deletes anything from Sonarr, Radarr or your media servers.

## Features

- **Sources**: your own Plex watchlist (every configured token), friends' watchlists (Plex GraphQL), Plex Pass RSS
  feeds for low-latency adds, and Jellyfin / Emby user favorites.
- **Targets**: any number of Sonarr (v3, v4) and Radarr (v3 to v7) instances. Either side can be omitted for a
  movies-only or TV-only setup.
- **Routing**: send items to specific instances by `genres` (e.g. Anime, Kids), `sources` (`plex`, `jellyfin`,
  `emby`) and `users` (Plex friend / Jellyfin / Emby user name), with a `default` fallback.
- **Smart adds**: honours Sonarr/Radarr import-list exclusions, de-duplicates across watchlists by IMDb/TMDB/TVDB ID
  and title+year, tags per requesting user, anime `seriesType`, optional skip of unreleased movies.
- **Notifications**: Discord, Slack, generic JSON webhook, ntfy, Gotify, Telegram, Pushover, Pushbullet and email
  (SMTP) for movie added, series added, sync error and expired Plex token.
- **Web UI** (optional): admin account protected by a one-time setup token, CSRF protection, login rate limiting,
  "sign out everywhere", Status, Settings, Live Logs and a raw `config.yaml` editor. Changes are validated, written
  atomically and hot-reloaded without a restart. HTTP on `9090`, HTTPS on `9443` with an auto-generated self-signed
  certificate (host name and IP included) and HSTS.
- **Ops**: Prometheus `/metrics`, JSON `/healthz` (with a `degraded` state), Docker `HEALTHCHECK`, JSON logs, one-shot
  mode, lean JVM defaults, `PUID`/`PGID`.

> [!IMPORTANT]
> Delete sync has been **permanently removed by design**. Removing something from a watchlist or favorites never
> removes it from Sonarr/Radarr. There are no `delete.*` settings any more.

## Quick start

```yaml
services:
  watchlistarr:
    image: ghcr.io/devnull34/watchlistarr:latest
    container_name: watchlistarr
    restart: unless-stopped
    environment:
      WEBUI_ENABLED: "true"
      # PUID: "1000"                     # run as this user/group instead of root
      # PGID: "1000"
      # WEBUI_SETUP_TOKEN: "choose-a-long-random-value"   # else a random one is printed in the logs
      # WEBUI_HTTPS_ENABLED: "true"
    ports:
      - "9090:9090"   # HTTP: Web UI, /metrics, /healthz
      # - "9443:9443" # HTTPS (self-signed unless you supply a keystore)
    volumes:
      - ./config:/app/config
```

1. `docker compose up -d` and open `http://<host>:9090`.
2. Create the admin account (first visit only) with the one-time **setup token** printed in the logs
   (`docker logs watchlistarr`), or the value of `WEBUI_SETUP_TOKEN`.
3. In **Settings**, add your Plex token(s), Sonarr/Radarr instances and anything else, then save.

Syncing starts as soon as at least one Sonarr or Radarr instance is configured and reachable. Until then the app runs
with sync paused, so a fresh container with only `/app/config` mounted is fine.

API keys and tokens belong in `config.yaml` (written by the Web UI or by hand), not in the compose file. Environment
variables still work for headless setups, see [Environment variables](#environment-variables).

## Configuration

Everything lives in `/app/config/config.yaml`. On first start an empty folder gets a fully commented
[config-template.yaml](src/main/resources/config-template.yaml). Use another path with `-DconfigPath=/path/config.yaml`
in `JAVA_OPTS`.

**Precedence:** a key set in `config.yaml` wins over the matching environment variable.

**Hot reload:** the file is checked every 30 seconds and Web UI saves apply immediately; a successful reload triggers a
full sync. Changes to the HTTP/HTTPS listeners (ports, enable flags, keystore) need a restart; the Web UI tells you when.
If a reload fails (invalid YAML, Sonarr/Radarr unreachable, unknown profile or root folder), the previous configuration
keeps running and the error is shown on the Status tab.

```yaml
interval:
  seconds: 120                # RSS poll interval (minimum 10; +0-20 % jitter)

plex:
  token: [YOUR-PLEX-TOKEN]    # one or more
  skipfriendsync: false
  friends:
    include: []               # only these friends (empty = all)
    exclude: [some-friend]    # never these; exclude wins
  perUserTags: false          # tag adds with the requesting user's name
  fullSyncInterval: 19        # minutes, or "1 hour", "45min" (minimum 1 minute)
  # watchlist1: https://rss.plex.tv/your-feed-id   # optional manual RSS URLs

sonarrInstances:
  - name: main
    enabled: true
    baseUrl: http://sonarr:8989
    apikey: YOUR-SONARR-KEY
    qualityProfile: HD-1080p          # default: first profile
    rootFolder: /tv                   # default: first accessible root folder
    seasonMonitoring: all             # Sonarr monitor type
    tags: [watchlistarr]
    animeRootFolder: /anime           # used when the item has the Anime genre
    animeQualityProfile: Anime
    bypassIgnored: false              # true = ignore the import-list exclusion list
  - name: anime
    enabled: true
    baseUrl: http://sonarr-anime:8989
    apikey: YOUR-OTHER-KEY
    routing:
      genres: [Anime]
      default: false

radarrInstances:
  - name: main
    enabled: true
    baseUrl: http://radarr:7878
    apikey: YOUR-RADARR-KEY
    qualityProfile: HD-1080p          # default: first profile
    rootFolder: /movies               # default: first accessible root folder
    availability: released            # minimumAvailability sent to Radarr
    skipUnreleased: false             # skip movies whose status is below availability
    tags: [watchlistarr]
    bypassIgnored: false
  - name: kids
    enabled: true
    baseUrl: http://radarr-kids:7878
    apikey: YOUR-KIDS-KEY
    routing:
      genres: [Kids, Family]
      default: false

jellyfinInstances:
  - name: jellyfin
    baseUrl: http://jellyfin:8096
    apikey: YOUR-JELLYFIN-KEY
    users: [alice, bob]               # empty = every user
    enabled: true

embyInstances:
  - name: emby
    baseUrl: http://emby:8096
    apikey: YOUR-EMBY-KEY
    users: []                         # empty = every user
    enabled: true

notifications:
  enabled: true
  discordWebhookUrl: https://discord.com/api/webhooks/...
  # slackWebhookUrl: https://hooks.slack.com/services/...
  # webhookUrl: https://example.com/hook
  ntfyUrl: https://ntfy.sh
  ntfyTopic: watchlistarr
  # ntfyToken: tk_...                 # or ntfyUsername / ntfyPassword
  # gotifyUrl: https://gotify.example.com
  # gotifyToken: Axxxxxxxxxxxxxxx
  telegram:
    botToken: "123456:ABC-DEF..."
    chatId: "123456789"
    # disableNotification: false
  # pushover:   { appToken: ..., userKey: ..., priority: 0, sound: pushover, device: phone }
  # pushbullet: { accessToken: o.XXXX, channelTag: my-channel }
  # email:
  #   host: smtp.example.com
  #   port: 587                       # default 587, or 465 with tls: true
  #   starttls: true                  # or tls: true for SMTPS
  #   username: me@example.com
  #   password: app-password
  #   from: watchlistarr@example.com
  #   to: [me@example.com]
  onMovieAdded: true
  onSeriesAdded: true
  onError: true
  onTokenExpired: true

webui:
  enabled: true
  httpEnabled: true
  httpPort: 9090
  httpsEnabled: false
  httpsPort: 9443
  # tlsKeystorePath: /app/config/my-cert.p12   # must exist; never generated
  # tlsKeystorePassword: watchlistarr
  # tlsHostnames: [watchlistarr.home.arpa, 192.168.1.10]   # extra SANs for the generated certificate

metrics:
  enabled: true                       # serves /metrics (/healthz is always on)
  port: 9090                          # fallback HTTP port when webui.httpPort is unset

log:
  level: INFO                         # applied at runtime
  format: text                        # text or json, applied at runtime
```

The single-instance blocks `sonarr:`, `radarr:`, `jellyfin:` and `emby:` (same keys as one list entry) are still
read and are listed first. When you save from the Web UI they are rewritten as `*Instances` lists. Up to 32 entries per
list are read. Instance names must be unique; duplicates get a numeric suffix.

Base URLs may omit the scheme (`http://` is assumed) and must include any URL base, e.g. `http://host:8989/sonarr`. If
a Sonarr/Radarr URL is unreachable at startup, Watchlistarr retries for about three minutes and also tries
`localhost`, `127.0.0.1` and `host.docker.internal` on the default port.

### Routing

Each Sonarr/Radarr instance can have a `routing` block:

| Key | Matches | Notes |
|---|---|---|
| `genres` | Item genres from Plex or Jellyfin/Emby | Case-insensitive, any value matches |
| `sources` | `plex`, `jellyfin`, `emby` | Where the item came from |
| `users` | Plex friend username, Jellyfin/Emby user name | Your own watchlist items have no user |
| `default` | `true` (default) / `false` | Whether the instance takes items no filter claimed |

Within one key any value may match (OR); all keys that are set must match (AND). For each item:

1. it goes to **every** instance whose filters match;
2. otherwise to default instances without filters;
3. otherwise to any instance with `default: true` (filtered instances included);
4. otherwise, if no instance uses filters at all, to every instance;
5. otherwise it is skipped and counted as `unrouted`.

Set `default: false` on filtered instances (anime, kids, 4K) so they only receive what they match.

> [!NOTE]
> Plex RSS items carry no genres and no requesting user. Genre/user routing, anime handling and per-user tags are
> applied from the periodic full sync, which reads full metadata.

### Plex

- **Tokens**: [finding your token](https://support.plex.tv/articles/204059436-finding-an-authentication-token-x-plex-token/).
  Several tokens can be listed; each one contributes its own watchlist and friends. Tokens are checked before every
  full sync and pinged daily to keep them alive. If every token is rejected, Plex sync is skipped, Jellyfin/Emby
  favorites still sync, `/healthz` reports `degraded` (still `200`) and a `token_expired` notification is sent once.
- **Friends**: friends need watchlist visibility set to *Friends Only* or *Friends of Friends* in their
  [Plex account settings](https://app.plex.tv/desktop/#!/settings/account). Private watchlists are skipped with a
  warning.
- **RSS** (Plex Pass): feed URLs are generated from your tokens at startup and on reload. Without Plex Pass, only the
  full sync runs.

| Method | Scope | Cadence |
|---|---|---|
| Plex RSS | Self + friends | `interval.seconds` (default 120 s) |
| Plex watchlist API | Self, per token | `plex.fullSyncInterval` (default 19 min) |
| Plex GraphQL | Friends | `plex.fullSyncInterval` |
| Jellyfin / Emby | Favorites of selected users | `plex.fullSyncInterval` |

### Jellyfin / Emby

Favorited **movies** and **series** of the selected users are treated like watchlist items (source `jellyfin` or
`emby`, user = the media server user). Use an API key created under *Dashboard → API Keys*; listing users needs an
admin-level key.

Requests send `Authorization: MediaBrowser Token="<key>"`, which Jellyfin 12+ requires, plus the older `X-Emby-Token`
header for Emby and earlier Jellyfin versions. Items are matched by their IMDb/TMDB/TVDB provider IDs. Sonarr needs a
TVDB ID, so series without one are skipped (`missing_id`).

### Notifications

| Channel | Keys | Delivery |
|---|---|---|
| Discord | `discordWebhookUrl` | Embed with colour per event |
| Slack | `slackWebhookUrl` | Incoming webhook `text` |
| Webhook | `webhookUrl` | JSON `{event, title, message, timestamp, data}` |
| ntfy | `ntfyUrl` (+ `ntfyTopic`), optional `ntfyToken` or `ntfyUsername` + `ntfyPassword` | JSON publish (`POST /` with `topic`, `title`, `message`), so non-ASCII titles are safe; without a topic, `ntfyUrl` is the full topic URL |
| Gotify | `gotifyUrl` + `gotifyToken` | `/message` with the token in the `X-Gotify-Key` header (never in the URL), priority 8 for errors, 5 otherwise |
| Telegram | `telegram.botToken` + `telegram.chatId`, optional `disableNotification` | Bot API `sendMessage` |
| Pushover | `pushover.appToken` + `pushover.userKey`, optional `priority` (-2..2), `sound`, `device` | `/1/messages.json` |
| Pushbullet | `pushbullet.accessToken`, optional `channelTag` or `deviceIden` | Note push (`/v2/pushes`) |
| Email | `email.host`, `from`, `to`, optional `port`, `tls` / `starttls`, `username`, `password` | Plain-text UTF-8 mail via SMTP (Jakarta Mail / Eclipse Angus); STARTTLS on 587 by default, `tls: true` for SMTPS on 465 |

Every configured channel receives every enabled event: `movie_added`, `series_added`, `error`, `token_expired`.
Messages name the instance the item was sent to (the legacy single instance is shown by its host). `notifications.enabled`
must be `true`. Failed deliveries are logged with URLs, tokens and passwords masked, and never break a sync. **Test
Notifications** on the Status tab sends a test message to all channels or to the selected one, even while notifications
are disabled.

## Web UI

Enable with `webui.enabled: true` or `WEBUI_ENABLED=true`.

- **First run**: creating the single admin account requires a one-time **setup token**. While no account exists,
  watchlistarr prints a random token (`XXXX-XXXX-XXXX-XXXX`) in a banner in its logs at every start; set
  `WEBUI_SETUP_TOKEN` to choose it yourself. The password hash (PBKDF2-HMAC-SHA256, 100k iterations) and the session
  signing secret live in `config/auth.json` (mode `600`), never in `config.yaml`. To reset the account, stop the
  container and delete `auth.json`; a new setup token is printed on the next start.
- **Sessions**: HMAC-signed `HttpOnly`, `SameSite=Lax` cookie valid for 30 days (`Secure` when served over HTTPS or
  when a reverse proxy sends `X-Forwarded-Proto: https`). Changing the password, or **Sign out everywhere** in
  Settings (`POST /api/auth/revoke-all`), invalidates every other session immediately (a `sessionEpoch` in
  `auth.json`).
- **Login protection**: at most 2 password hashes are computed at once, and after 3 failed logins a client address is
  locked out with exponential backoff (1 s, 2 s, 4 s, ... up to 15 min; `429` with `Retry-After`).
- **CSRF**: every state-changing `/api` request must send `X-Requested-With: XMLHttpRequest`, JSON bodies must be
  `application/json`, and a browser `Origin` must match the `Host` (or `X-Forwarded-Host`). Behind a reverse proxy,
  keep the original `Host` header or set `X-Forwarded-Host`.
- **Tabs**: **Status** (sync state, token validity, counters, *Sync now*, *Test notifications*), **Settings** (Plex,
  Sonarr/Radarr instances with routing, Jellyfin/Emby, notifications, Web UI/HTTPS, log level, password), **Live Logs**
  (last 500 lines, level filter, pause) and **Config File** (raw `config.yaml` editor). Saving from Settings rewrites
  `config.yaml` without comments; unmanaged keys are kept.
- **HTTPS**: with `webui.httpsEnabled: true` and no `webui.tlsKeystorePath`, a self-signed RSA-2048 PKCS12 keystore
  valid for 10 years is generated with `keytool` at `config/watchlistarr.p12` (mode `600`). Its SAN covers `localhost`, `127.0.0.1`,
  this host's name and IP, and any `webui.tlsHostnames` (delete the file to regenerate it after changing them). Bring
  your own certificate by pointing `tlsKeystorePath` / `tlsKeystorePassword` at a PKCS12 file: a configured path that
  does not exist is reported as an error and is never generated or overwritten. If the keystore can't be loaded, HTTPS
  is disabled (logged as an error) and HTTP keeps running. HTTPS responses carry `Strict-Transport-Security`.

### HTTP endpoints

| Path | Auth | Purpose |
|---|---|---|
| `/metrics` | none | Prometheus metrics |
| `/healthz` | none | JSON health; `degraded` (`200`) while every Plex token is rejected, `503` when no sync cycle finished for 3 full-sync intervals (at least 15 min) |
| `/`, static assets | none | Web UI (when enabled) |
| `GET /api/auth/status`, `POST /api/auth/{setup,login,logout}` | none | Account setup (needs `setupToken`) and sessions |
| `POST /api/auth/change-password` | session | Change password |
| `POST /api/auth/revoke-all` | session | Sign out every session, returns a fresh cookie |
| `GET /api/status` | session | Sync state and counters |
| `POST /api/sync/trigger` | session | Start a full sync now |
| `GET /api/logs?sinceId=&level=` | session | Buffered log lines (`ALL`, `DEBUG`, `INFO`, `WARN`, `ERROR`) |
| `GET/PUT /api/config/raw` | session | Read/write `config.yaml` as text |
| `GET/PUT /api/config/structured` | session | Read/write the Settings form model |
| `POST /api/notifications/test` | session | Test all channels or `{"channel": "telegram"}` |

`/metrics` and `/healthz` are served on every enabled listener even when the Web UI is off. All `POST`/`PUT` `/api`
calls need the `X-Requested-With: XMLHttpRequest` header (see CSRF above).

## Environment variables

Environment variables are read by the application itself and mapped to configuration keys by
[SystemPropertyReader.scala](src/main/scala/configuration/SystemPropertyReader.scala) (`EnvironmentVariables`), so
secrets are never passed on the command line. Precedence: `config.yaml`, then `-D` system properties, then environment
variables. They describe a
single (legacy) Sonarr/Radarr/Jellyfin/Emby instance; use `config.yaml` for multiple instances or routing.

> [!NOTE]
> When `config.yaml` defines `*Instances` (`sonarrInstances`, `radarrInstances`, `jellyfinInstances`, `embyInstances`),
> any legacy `SONARR_*`, `RADARR_*`, `JELLYFIN_*`, or `EMBY_*` environment variables for that service type are ignored
> with a startup warning. Once you manage instances in the Web UI, remove the old env vars from your compose file.

| Variable | Default | Key |
|---|---|---|
| `PLEX_TOKEN` | — | `plex.token` (comma-separated) |
| `SKIP_FRIEND_SYNC` | `false` | `plex.skipfriendsync` |
| `PLEX_FRIENDS_INCLUDE` / `PLEX_FRIENDS_EXCLUDE` | — | `plex.friends.include` / `exclude` |
| `PLEX_PER_USER_TAGS` | `false` | `plex.perUserTags` |
| `PLEX_FULL_SYNC_INTERVAL` | `19` | `plex.fullSyncInterval` |
| `PLEX_WATCHLIST_URL_1` / `_2` | — | `plex.watchlist1` / `2` (manual RSS URLs, `rss.plex.tv` only) |
| `REFRESH_INTERVAL_SECONDS` | `120` | `interval.seconds` |
| `SONARR_BASE_URL` / `SONARR_API_KEY` | `localhost:8989` / — | `sonarr.baseUrl` / `sonarr.apikey` |
| `SONARR_QUALITY_PROFILE` / `SONARR_ROOT_FOLDER` | first found | `sonarr.qualityProfile` / `rootFolder` |
| `SONARR_SEASON_MONITORING` | `all` | `sonarr.seasonMonitoring` |
| `SONARR_TAGS` | — | `sonarr.tags` |
| `SONARR_BYPASS_IGNORED` | `false` | `sonarr.bypassIgnored` |
| `SONARR_ANIME_ROOT_FOLDER` / `SONARR_ANIME_QUALITY_PROFILE` | standard ones | `sonarr.animeRootFolder` / `animeQualityProfile` |
| `RADARR_BASE_URL` / `RADARR_API_KEY` | `localhost:7878` / — | `radarr.baseUrl` / `radarr.apikey` |
| `RADARR_QUALITY_PROFILE` / `RADARR_ROOT_FOLDER` | first found | `radarr.qualityProfile` / `rootFolder` |
| `RADARR_AVAILABILITY` | Radarr default | `radarr.availability` |
| `RADARR_TAGS` | — | `radarr.tags` |
| `RADARR_BYPASS_IGNORED` | `false` | `radarr.bypassIgnored` |
| `RADARR_SKIP_UNRELEASED` | `false` | `radarr.skipUnreleased` |
| `JELLYFIN_BASE_URL` / `JELLYFIN_API_KEY` / `JELLYFIN_USERS` | — | `jellyfin.*` |
| `EMBY_BASE_URL` / `EMBY_API_KEY` / `EMBY_USERS` | — | `emby.*` |
| `NOTIFICATIONS_ENABLED` | `false` | `notifications.enabled` |
| `DISCORD_WEBHOOK_URL`, `SLACK_WEBHOOK_URL`, `WEBHOOK_URL` | — | `notifications.*` |
| `NTFY_URL` / `NTFY_TOPIC`, `NTFY_TOKEN` / `NTFY_USERNAME` / `NTFY_PASSWORD` | — | `notifications.ntfy*` |
| `GOTIFY_URL` / `GOTIFY_TOKEN` | — | `notifications.gotify*` |
| `TELEGRAM_BOT_TOKEN` / `TELEGRAM_CHAT_ID` / `TELEGRAM_DISABLE_NOTIFICATION` | — | `notifications.telegram.*` |
| `PUSHOVER_APP_TOKEN` / `PUSHOVER_USER_KEY` / `PUSHOVER_PRIORITY` / `PUSHOVER_SOUND` / `PUSHOVER_DEVICE` | — | `notifications.pushover.*` |
| `PUSHBULLET_ACCESS_TOKEN` / `PUSHBULLET_CHANNEL_TAG` / `PUSHBULLET_DEVICE_IDEN` | — | `notifications.pushbullet.*` |
| `SMTP_HOST` / `SMTP_PORT` / `SMTP_TLS` / `SMTP_STARTTLS` / `SMTP_USERNAME` / `SMTP_PASSWORD` / `EMAIL_FROM` / `EMAIL_TO` | — / `587` | `notifications.email.*` (`EMAIL_TO` comma-separated) |
| `NOTIFY_ON_MOVIE_ADDED`, `NOTIFY_ON_SERIES_ADDED`, `NOTIFY_ON_ERROR`, `NOTIFY_ON_TOKEN_EXPIRED` | `true` | `notifications.on*` |
| `WEBUI_ENABLED` | `false` | `webui.enabled` |
| `WEBUI_HTTP_ENABLED` / `WEBUI_HTTP_PORT` | `true` / `9090` | `webui.httpEnabled` / `httpPort` |
| `WEBUI_HTTPS_ENABLED` / `WEBUI_HTTPS_PORT` | `false` / `9443` | `webui.httpsEnabled` / `httpsPort` |
| `WEBUI_TLS_KEYSTORE_PATH` / `WEBUI_TLS_KEYSTORE_PASSWORD` | `config/watchlistarr.p12` / `watchlistarr` | `webui.tlsKeystore*` |
| `WEBUI_TLS_HOSTNAMES` | — | `webui.tlsHostnames` (comma-separated extra SANs) |
| `WEBUI_SETUP_TOKEN` | random, logged | One-time token required to create the Web UI account (environment only) |
| `PUID` / `PGID` | root | Run as this user/group; `/app/config` is `chown`ed to it at start |
| `METRICS_ENABLED` | `true` | `metrics.enabled` (gates `/metrics`; `/healthz` always stays enabled) |
| `METRICS_PORT` | `9090` | `metrics.port`, fallback for the HTTP port |
| `LOG_LEVEL` | `INFO` | `log.level` |
| `LOG_FORMAT` | `text` | `log.format` (`text` or `json`, hot-reloaded) |
| `RUN_ONCE` | `false` | Run one full sync and exit (same as `--once`) |
| `JAVA_TOOL_OPTIONS` | see below | Replaces the default JVM flags |
| `JAVA_OPTS` | — | Extra JVM flags for the launcher; win over the defaults |
| `HEALTHCHECK_FILE` | `/tmp/watchlistarr-healthy` | Marker touched after each successful cycle |

The app writes its active listeners to `/tmp/watchlistarr-health-port`, so the container healthcheck finds ports set in
`config.yaml` or the Web UI; the environment variables are only a fallback before that file exists.

## Observability

`/metrics` exposes:

- `watchlistarr_items_synced_total{target}`, `watchlistarr_items_skipped_total{reason}`,
  `watchlistarr_arr_api_errors_total{target}`
- `watchlistarr_sync_cycles_total{mode,status}`, `watchlistarr_last_sync_timestamp_seconds`
- `watchlistarr_plex_token_valid`

Skip reasons: `duplicate`, `missing_id`, `unrouted`, `unconfigured`.

Each cycle logs its duration and counts. Plex tokens, RSS feed IDs, API keys, passwords, webhook URLs and user info in
URLs are redacted from logs (console and Live Logs), and YAML errors never quote the offending line.
Set `LOG_FORMAT=json` for structured output.

## Runtime

- Image: `eclipse-temurin:25-jre-alpine`, built and tested with sbt in a multi-stage Dockerfile; published to
  `ghcr.io/devnull34/watchlistarr` (`latest` from `main`, plus a `sha-` tag per commit).
- Lean JVM defaults via `JAVA_TOOL_OPTIONS`: `-Xms32m -Xmx192m -XX:MaxMetaspaceSize=96m -XX:+UseSerialGC
  -XX:+ExitOnOutOfMemoryError`. Set `JAVA_TOOL_OPTIONS` to replace them, or `JAVA_OPTS` to override single flags.
  Because the JVM is already capped, you do not need `mem_limit` in `docker-compose.yml` (if you do set a host limit,
  keep it at `512m` or higher to leave room for Metaspace and JVM native overhead).
- The container runs as root unless `PUID` (and optionally `PGID`) is set; then `/app/config` is `chown`ed to that
  user and the app runs as it via `su-exec` (useful on TrueNAS/Unraid bind mounts).
- `HEALTHCHECK` probes `/healthz` on the recorded listeners (HTTP first, then HTTPS), with a 4-minute start period.

## Requirements

- A Plex account (Plex Pass for RSS) and/or Jellyfin/Emby
- Sonarr v3/v4 and/or Radarr v3 to v7 (all via `/api/v3`; on Sonarr v4 the removed language profiles are detected and
  `languageProfileId` is omitted)
- Docker, or Java 25 to run the staged build directly

## Build and test

```bash
sbt test
docker build -t watchlistarr:local -f docker/Dockerfile .
```

## Credits & Acknowledgments

This project is a ground-up v2.0 fork of the original [nylonee/watchlistarr](https://github.com/nylonee/watchlistarr) by [@nylonee](https://github.com/nylonee).

Thank you to the contributors whose pull requests and open issues on the original repository were adopted, adapted, or resolved in this fork:

- **[@fezster](https://github.com/fezster)** — [PR #229](https://github.com/nylonee/watchlistarr/pull/229) (fix `403 Forbidden` on redirects) & [PR #231](https://github.com/nylonee/watchlistarr/pull/231) (`radarr.availability` & startup version logging)
- **[@avaly](https://github.com/avaly)** — [PR #226](https://github.com/nylonee/watchlistarr/pull/226) / [Issue #225](https://github.com/nylonee/watchlistarr/issues/225) (Plex GraphQL & watchlist requests)
- **[@saulodias](https://github.com/saulodias)** — [PR #224](https://github.com/nylonee/watchlistarr/pull/224) (`eclipse-temurin:21-alpine` base image, later upgraded to Java 25)
- **[@mrj214](https://github.com/mrj214)** & **[@btouellette](https://github.com/btouellette)** — [PR #221](https://github.com/nylonee/watchlistarr/pull/221) & [PR #219](https://github.com/nylonee/watchlistarr/pull/219) (Plex Watchlist `discover.provider.plex.tv` URL)
- **[@nylonee](https://github.com/nylonee)** — [PR #215](https://github.com/nylonee/watchlistarr/pull/215) (`HttpClient` leak refactor, expanded with shared Ember client & lean JVM defaults)
- **[@Jno21](https://github.com/Jno21)** & **[@AhmedNSidd](https://github.com/AhmedNSidd)** — [PR #212](https://github.com/nylonee/watchlistarr/pull/212) & [PR #149](https://github.com/nylonee/watchlistarr/pull/149) (`radarr.availability`)
- **[@troshab](https://github.com/troshab)**, **[@AhmedNSidd](https://github.com/AhmedNSidd)** & **[@malon64](https://github.com/malon64)** — [PR #196](https://github.com/nylonee/watchlistarr/pull/196), [PR #150](https://github.com/nylonee/watchlistarr/pull/150) & [Issue #230](https://github.com/nylonee/watchlistarr/issues/230) (Sonarr v4 / Radarr v5+ & `importlistexclusion`)
- **[@petercockroach](https://github.com/petercockroach)** & **[@glensc](https://github.com/glensc)** — [PR #202](https://github.com/nylonee/watchlistarr/pull/202) & [PR #188](https://github.com/nylonee/watchlistarr/pull/188) (`config-template.yaml` clarity & top-level keys)
- **[@Shah-do](https://github.com/Shah-do)** & **[@Juxsta](https://github.com/Juxsta)** — [Issue #206](https://github.com/nylonee/watchlistarr/issues/206) (friends filter), [Issue #205](https://github.com/nylonee/watchlistarr/issues/205) / [Issue #201](https://github.com/nylonee/watchlistarr/issues/201) (multi-tags & multi-instance), and [Issue #160](https://github.com/nylonee/watchlistarr/issues/160) (anime root/profile)

## Links

[Configuration guide](CONFIGURATION.md) · [Config template](src/main/resources/config-template.yaml) ·
[Changelog](CHANGELOG.md) · [License](LICENSE.md) · Assets: [logo](assets/logo.png) (512×512), [icon](assets/icon.png) (128×128)
