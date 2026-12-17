# Changelog

## Unreleased

### Multi-instance Sonarr/Radarr and routing
- `sonarrInstances` / `radarrInstances` lists (up to 32 each) next to the legacy `sonarr:` / `radarr:` blocks and
  environment variables. Every instance is probed at startup and resolves its own profiles, root folders and tags.
- Per-instance `routing` with `genres`, `sources` (`plex`, `jellyfin`, `emby`), `users` and `default`. Items go to all
  matching instances, else to default instances; unrouted items are skipped and counted (`unrouted`).
- Libraries are only downloaded for instances that receive items in the current cycle.

### Jellyfin / Emby favorites
- Favorite movies and series of selected users (`users`, empty = all) are synced from `jellyfin:` / `emby:` blocks or
  `jellyfinInstances` / `embyInstances` lists, with source and user available for routing and per-user tags.
- Requests send `Authorization: MediaBrowser Token="..."` (required by Jellyfin 12+) alongside `X-Emby-Token`.
- Jellyfin/Emby favorites keep syncing while every Plex token is rejected.

### Notifications
- Discord, Slack, generic JSON webhook, ntfy and Gotify. Events: `movie_added`, `series_added`, `error`,
  `token_expired` (sent once when all Plex tokens turn invalid). Delivery failures are logged only.

### Web UI, HTTPS and authentication
- **Web UI** (`webui.enabled` / `WEBUI_ENABLED`): offline vanilla HTML/CSS/JS with Status, Settings, Live Logs and Config
  File tabs. Settings and raw YAML edits are validated, written atomically and hot-reloaded into the running app.
- **First-run account**: single admin account in `config/auth.json` (PBKDF2WithHmacSHA256, 100k iterations, random salt);
  HMAC-SHA256 signed `HttpOnly`/`SameSite=Lax` session cookie. All `/api` routes except auth status/setup/login/logout
  require a session; `/metrics` and `/healthz` remain public.
- **HTTP + HTTPS listeners** (`webui.httpPort` 9090, `webui.httpsPort` 9443). Without a keystore a self-signed PKCS12
  keystore is generated with `keytool` at `config/watchlistarr.p12`.
- **No crash on a fresh container**: with the Web UI enabled and no Sonarr/Radarr keys, the app starts paused and
  begins syncing once a valid configuration is saved. Sonarr/Radarr probing runs in the background at startup.
- REST API: `/api/status`, `/api/sync/trigger`, `/api/logs`, `/api/config/raw`, `/api/config/structured`,
  `/api/notifications/test`, `/api/auth/*`. `log.level` changes apply at runtime.
- Docker: `EXPOSE 9090 9443`, `HEALTHCHECK` now probes `/healthz` (HTTP, falling back to HTTPS `-k`).

### Features & reliability
- **Removed delete sync.** Deleted `PlexTokenDeleteSync`, `DeleteConfiguration`, `delete.*` config/env keys, and unused `*arr` delete endpoints/IDs so `watchlistarr` is strictly additive.
- **IMDb GUID matching & dedup.** Prefixed `imdbId` with `imdb://` in Radarr/Sonarr conversions, deduplicated watchlist items by external IDs, folded newly added items within a cycle, and treated 400 "already been added" as `Present`.
- **Resilience & footprint.** Isolated per-token (401 warnings) and per-friend GraphQL failures; added startup *arr connection retries; scoped `X-Api-Key` / `X-Plex-Token` headers per host; cached Plex metadata lookups (2k entries, 24h); skipped RSS sync when URLs are empty or unchanged; the `/tmp/watchlistarr-healthy` marker is still touched, but the Docker `HEALTHCHECK` now probes `/healthz`.
- **New options.** Optional Sonarr or Radarr (single-*arr setups), configurable `plex.fullSyncInterval`, `plex.friends.include`/`exclude`, `plex.perUserTags`, and anime routing (`sonarr.animeRootFolder`/`sonarr.animeQualityProfile` + `seriesType: anime`).

### Sonarr v4+ / Radarr v5-v7+ compatibility
- **Sonarr v4 language profiles.** The `/api/v3/languageprofile` lookup is no longer fatal: a 404, an empty list or an
  undecodable body now yields `None` with an info log instead of "Unable to connect to Sonarr" or a warning on every
  startup. `SonarrConfiguration.sonarrLanguageProfileId` is now `Option[Int]`, and `languageProfileId` is omitted from
  the `POST /api/v3/series` payload when absent (still sent for Sonarr v3).
- `POST /api/v3/series` now sends `seasonFolder: true` (alongside `monitored: true`); `POST /api/v3/movie` now sends
  `monitored: true` explicitly (both fields were omitted before, and the *arr APIs default omitted booleans to
  `false`, i.e. unmonitored movies / no season folders).
- Exclusion decoders tolerate null titles (Sonarr `importlistexclusion.title`, Radarr `exclusions.movieTitle`), so a
  single bad entry no longer fails the whole sync.
- Added tests for v4 language-profile 404/empty, POST payloads and null-title exclusions. (DELETE support was later
  removed together with delete sync.)

### Memory leak fixes
- **One HTTP client for the app lifetime.** `HttpClient` previously ran `EmberClientBuilder...build.use(...)` for every
  request, allocating and tearing down a connection pool, SSLContext and selector per call. A single client is now
  created as a `Resource` in `Server.run` and shared by all syncs (`HttpClient.resource` / `HttpClient.fromClient`).
- **Constant-space sync loops.** The four sync loops recursed via `for { ...; _ <- loop() } yield ()`, which appended a
  `map` continuation every iteration so the fiber stack grew forever. They now use `foreverM`, and an unexpected error
  in one cycle is logged instead of terminating the app.
- **Bounded GET-only cache.** The response cache no longer stores POST/DELETE payloads/responses (up to 1000 entries)
  nor bridges through `unsafeToFuture` on the global runtime. Only successful GETs are cached (32 entries, 5s TTL).
- **JVM flags actually applied.** `-Xmx100m` was passed after the app arguments, where the launcher ignored it. The
  entrypoint now exports container-aware `JAVA_OPTS` (`MaxRAMPercentage=75`, G1, string dedup,
  `ExitOnOutOfMemoryError`); user `JAVA_OPTS` are appended and take precedence.

### Runtime & dependencies
- Build image `sbtscala/scala-sbt:eclipse-temurin-25.0.5.1_2_1.13.2_2.13.18`; runtime `eclipse-temurin:25-jre-alpine`.
- Scala 2.13.18, sbt 1.13.2, http4s 0.23.39, cats 2.13.0, cats-effect 3.7.1, circe 0.14.17, scaffeine 5.3.0,
  logback 1.5.38, slf4j 2.0.17, snakeyaml 2.5, scalatest 3.2.19; sbt plugins refreshed.
- Removed unused direct dependencies (fs2, shapeless, vault, cats-effect-kernel, explicit scala-library).

### Refactoring
- Shared Sonarr/Radarr GET/POST/DELETE + JSON decoding logic moved to `http.ArrClient`.
- `HttpClient` is now a trait (easy to mock) backed by http4s; removed dead code (`RadarrDelete`, unused config `Ref`,
  duplicate imports) and simplified the entrypoint into an env-to-property table.
- A failing add no longer aborts the rest of the cycle; items without an *arr ID are reported, not sent as ID 0.
- Tighter `.dockerignore` (whitelist; excludes `target/`, `.git/`, IDE files).

### Logging
- Startup logs version, Java version, max heap and CPUs, followed by the redacted configuration.
- Each sync logs start, finish with duration in ms and counts (watchlist/self/friends/rss, radarr/sonarr library sizes,
  added, present, skipped, errors).
- Add failures include item title and *arr IDs; Plex tokens are stripped from URLs in logs and errors.
- `logback.xml` honours `-Dlog.level`, then the `LOG_LEVEL` env var, defaulting to `INFO`.
