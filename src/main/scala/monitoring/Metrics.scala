package monitoring

import cats.effect.{IO, Ref}
import io.circe.Json
import io.circe.syntax._

import scala.concurrent.duration.FiniteDuration

case class MetricsSnapshot(
  itemsSynced: Map[String, Long] = Map.empty,
  itemsSkipped: Map[String, Long] = Map.empty,
  arrApiErrors: Map[String, Long] = Map.empty,
  lastSyncTimestampSeconds: Long = 0L,
  plexTokenValid: Boolean = true,
  syncCycles: Map[(String, String), Long] = Map.empty,
  startTimeMillis: Long = System.currentTimeMillis(),
  lastActivityMillis: Long = System.currentTimeMillis()
)

class Metrics(private val ref: Ref[IO, MetricsSnapshot]) {

  def incSynced(target: String, count: Long = 1L): IO[Unit] =
    ref.update { snap =>
      snap.copy(itemsSynced = snap.itemsSynced.updated(target, snap.itemsSynced.getOrElse(target, 0L) + count))
    }

  def incSkipped(reason: String, count: Long = 1L): IO[Unit] =
    ref.update { snap =>
      snap.copy(itemsSkipped = snap.itemsSkipped.updated(reason, snap.itemsSkipped.getOrElse(reason, 0L) + count))
    }

  def incError(target: String, count: Long = 1L): IO[Unit] =
    ref.update { snap =>
      snap.copy(arrApiErrors = snap.arrApiErrors.updated(target, snap.arrApiErrors.getOrElse(target, 0L) + count))
    }

  def setPlexTokenValid(valid: Boolean): IO[Unit] =
    ref.update(_.copy(plexTokenValid = valid))

  def recordCycle(mode: String, success: Boolean): IO[Unit] =
    ref.update { snap =>
      val status = if (success) "success" else "failure"
      val key = (mode, status)
      val updatedCycles = snap.syncCycles.updated(key, snap.syncCycles.getOrElse(key, 0L) + 1L)
      val updatedTimestamp =
        if (success) System.currentTimeMillis() / 1000L
        else snap.lastSyncTimestampSeconds
      snap.copy(
        syncCycles = updatedCycles,
        lastSyncTimestampSeconds = updatedTimestamp,
        lastActivityMillis = System.currentTimeMillis()
      )
    }

  /** Restarts the liveness clock, e.g. when a configuration becomes ready to sync. */
  def markAlive: IO[Unit] = ref.update(_.copy(lastActivityMillis = System.currentTimeMillis()))

  def snapshot: IO[MetricsSnapshot] = ref.get

  def renderPrometheus: IO[String] = snapshot.map { snap =>
    val sb = new StringBuilder

    // itemsSynced
    sb.append("# HELP watchlistarr_items_synced_total Number of items synced per target\n")
    sb.append("# TYPE watchlistarr_items_synced_total counter\n")
    snap.itemsSynced.foreach { case (target, value) =>
      sb.append(s"""watchlistarr_items_synced_total{target="${escapeLabel(target)}"} $value\n""")
    }

    // itemsSkipped
    sb.append("# HELP watchlistarr_items_skipped_total Number of items skipped per reason\n")
    sb.append("# TYPE watchlistarr_items_skipped_total counter\n")
    snap.itemsSkipped.foreach { case (reason, value) =>
      sb.append(s"""watchlistarr_items_skipped_total{reason="${escapeLabel(reason)}"} $value\n""")
    }

    // arrApiErrors
    sb.append("# HELP watchlistarr_arr_api_errors_total Number of API errors per target\n")
    sb.append("# TYPE watchlistarr_arr_api_errors_total counter\n")
    snap.arrApiErrors.foreach { case (target, value) =>
      sb.append(s"""watchlistarr_arr_api_errors_total{target="${escapeLabel(target)}"} $value\n""")
    }

    // lastSyncTimestampSeconds
    sb.append("# HELP watchlistarr_last_sync_timestamp_seconds Last successful sync timestamp (seconds since epoch)\n")
    sb.append("# TYPE watchlistarr_last_sync_timestamp_seconds gauge\n")
    sb.append(s"watchlistarr_last_sync_timestamp_seconds ${snap.lastSyncTimestampSeconds}\n")

    // plexTokenValid
    sb.append("# HELP watchlistarr_plex_token_valid Whether the Plex token is valid (1 = valid, 0 = invalid)\n")
    sb.append("# TYPE watchlistarr_plex_token_valid gauge\n")
    sb.append(s"watchlistarr_plex_token_valid ${if (snap.plexTokenValid) 1 else 0}\n")

    // syncCycles
    sb.append("# HELP watchlistarr_sync_cycles_total Number of sync cycles by mode and status\n")
    sb.append("# TYPE watchlistarr_sync_cycles_total counter\n")
    snap.syncCycles.foreach { case ((mode, status), value) =>
      sb.append(s"""watchlistarr_sync_cycles_total{mode="${escapeLabel(mode)}",status="${escapeLabel(status)}"} $value\n""")
    }

    sb.result()
  }

  /** Liveness and status. Returns `(alive, json)`: `alive` is false only when sync cycles are expected (`staleAfter`
    * given) and none finished (successfully or not) for longer than `staleAfter`. Rejected Plex tokens are reported as
    * `"status":"degraded"` but stay alive, since restarting the container can't fix them.
    */
  def healthJson(
    version: String,
    sonarrEnabled: Boolean,
    radarrEnabled: Boolean,
    staleAfter: Option[FiniteDuration] = None
  ): IO[(Boolean, Json)] = snapshot.map { snap =>
    val now           = System.currentTimeMillis()
    val stale         = staleAfter.exists(limit => now - snap.lastActivityMillis > limit.toMillis)
    val status        = if (stale) "stale" else if (snap.plexTokenValid) "ok" else "degraded"
    val uptimeSeconds = (now - snap.startTimeMillis) / 1000L

    val json = Json.obj(
      "status" -> status.asJson,
      "version" -> version.asJson,
      "plexTokenValid" -> snap.plexTokenValid.asJson,
      "lastSyncTimestamp" -> snap.lastSyncTimestampSeconds.asJson,
      "lastCycleTimestamp" -> (snap.lastActivityMillis / 1000L).asJson,
      "uptimeSeconds" -> uptimeSeconds.asJson,
      "sonarrEnabled" -> sonarrEnabled.asJson,
      "radarrEnabled" -> radarrEnabled.asJson,
      "itemsSynced" -> snap.itemsSynced.asJson,
      "itemsSkipped" -> snap.itemsSkipped.asJson,
      "arrApiErrors" -> snap.arrApiErrors.asJson
    )
    (!stale, json)
  }

  private def escapeLabel(s: String): String =
    s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n")
}

object Metrics {
  def create: IO[Metrics] =
    Ref.of[IO, MetricsSnapshot](MetricsSnapshot()).map(new Metrics(_))
}