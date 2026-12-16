# Changelog

## Unreleased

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
- A failing add/delete no longer aborts the rest of the cycle; items without an *arr ID are reported, not sent as ID 0.
- Tighter `.dockerignore` (whitelist; excludes `target/`, `.git/`, IDE files).

### Logging
- Startup logs version, Java version, max heap and CPUs, followed by the redacted configuration.
- Each sync logs start, finish with duration in ms and counts (watchlist/self/friends/rss, radarr/sonarr library sizes,
  added|deleted, present, skipped, errors).
- Add/delete failures include item title and *arr IDs; Plex tokens are stripped from URLs in logs and errors.
- `logback.xml` honours `-Dlog.level`, then the `LOG_LEVEL` env var, defaulting to `INFO`.
