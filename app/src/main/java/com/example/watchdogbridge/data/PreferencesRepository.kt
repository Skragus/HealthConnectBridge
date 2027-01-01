package com.example.watchdogbridge.data

import android.content.Context
import android.content.SharedPreferences
import com.example.watchdogbridge.data.comparison.COMPARISON_INTERVAL_MS
import java.util.UUID

class PreferencesRepository(context: Context) {

    private val sharedPreferences: SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    companion object {
        private const val PREFS_NAME = "watchdog_bridge_prefs"
        private const val KEY_DEVICE_ID = "device_id"
        private const val KEY_SETUP_COMPLETED = "setup_completed"
        private const val KEY_LAST_SYNC_RUN = "last_sync_run"
        private const val KEY_REMOTE_PROGRESS = "hc2_remote_progress"
        private const val KEY_EXPORT_ENABLED = "export_enabled"
        private const val KEY_EXPORT_LAST_ATTEMPT = "export_last_attempt"
        private const val KEY_EXPORT_LAST_SUCCESS = "export_last_success"
        private const val KEY_EXPORT_LAST_STATUS = "export_last_status"
        private const val KEY_EXPORT_WAITING = "export_waiting"
        private const val KEY_EXPORT_FAILED = "export_failed"
        private const val KEY_EXPORT_PERMISSION = "export_permission"
        private const val KEY_COMPARISON_LAST_AT = "comparison_last_at"
        private const val KEY_COMPARISON_LAST_STATUS = "comparison_last_status"
        private const val KEY_COMPARISON_LAST_COMPLETE = "comparison_last_complete"
        private const val KEY_COMPARISON_READ_PERMISSION = "comparison_read_permission"
        private const val KEY_ACTIVITY_ENABLED = "activity_enabled"
        private const val KEY_ACTIVITY_API_KEY = "api_key_activity"
        private const val KEY_ACTIVITY_LAST_ATTEMPT = "activity_last_attempt"
        private const val KEY_ACTIVITY_LAST_STATUS = "activity_last_status"
        private const val KEY_ACTIVITY_CURSOR = "activity_cursor"
        private const val KEY_ACTIVITY_PENDING = "activity_pending"
        private const val KEY_ACTIVITY_STALLED = "activity_stalled"
    }

    fun getDeviceId(): String {
        val existingId = sharedPreferences.getString(KEY_DEVICE_ID, null)
        if (existingId != null) {
            return existingId
        }
        val newId = UUID.randomUUID().toString()
        sharedPreferences.edit().putString(KEY_DEVICE_ID, newId).apply()
        return newId
    }

    fun isSetupCompleted(): Boolean {
        return sharedPreferences.getBoolean(KEY_SETUP_COMPLETED, false)
    }

    fun setSetupCompleted(completed: Boolean) {
        sharedPreferences.edit().putBoolean(KEY_SETUP_COMPLETED, completed).apply()
    }

    fun getLookbackDays(): Int = sharedPreferences.getInt("lookback_days", 7).coerceIn(1, 30)

    fun setLookbackDays(days: Int) {
        require(days in 1..30)
        sharedPreferences.edit().putInt("lookback_days", days).apply()
    }

    /** Preserved legacy v1 API key; retained for upgrade compatibility and unused for uploads. */
    fun getApiKey(): String = sharedPreferences.getString("api_key", null) ?: ""

    fun setApiKey(key: String) {
        sharedPreferences.edit().putString("api_key", key.trim()).apply()
    }

    /** Separate hc/2 ingestion credential; blank stops sync with a missing-credential report. */
    fun getV2ApiKey(): String = sharedPreferences.getString("api_key_v2", null) ?: ""

    fun setV2ApiKey(key: String) {
        sharedPreferences.edit().putString("api_key_v2", key.trim()).apply()
    }

    fun isHc2Configured(): Boolean = getV2ApiKey().isNotBlank()

    /** Stable hc/2 store epoch for this installation: derived from the preserved device id. */
    fun getEpoch(): String = "store-" + getDeviceId()

    fun setLastSyncRun(timestamp: Long) {
        sharedPreferences.edit().putLong(KEY_LAST_SYNC_RUN, timestamp).apply()
    }

    fun getLastSyncRun(): Long = sharedPreferences.getLong(KEY_LAST_SYNC_RUN, 0L)

    /** Persisted resume progress for the open dated remote sync request. */
    fun getRemoteProgress(): String? = sharedPreferences.getString(KEY_REMOTE_PROGRESS, null)

    fun setRemoteProgress(raw: String) {
        sharedPreferences.edit().putString(KEY_REMOTE_PROGRESS, raw).commit()
    }

    fun clearRemoteProgress() {
        sharedPreferences.edit().remove(KEY_REMOTE_PROGRESS).commit()
    }

    /** Opt-in outbound meal export switch; OFF by default (no network call, no Health Connect write). */
    fun isExportEnabled(): Boolean = sharedPreferences.getBoolean(KEY_EXPORT_ENABLED, false)

    fun setExportEnabled(enabled: Boolean) {
        sharedPreferences.edit().putBoolean(KEY_EXPORT_ENABLED, enabled).apply()
    }

    /** Last export pass summary (counts/status only, never food names). */
    fun setExportStatus(attemptAt: Long, status: String, waiting: Int, failed: Int, permission: String) {
        sharedPreferences.edit()
            .putLong(KEY_EXPORT_LAST_ATTEMPT, attemptAt)
            .putString(KEY_EXPORT_LAST_STATUS, status)
            .putInt(KEY_EXPORT_WAITING, waiting)
            .putInt(KEY_EXPORT_FAILED, failed)
            .putString(KEY_EXPORT_PERMISSION, permission)
            .apply()
    }

    fun getExportLastAttempt(): Long = sharedPreferences.getLong(KEY_EXPORT_LAST_ATTEMPT, 0L)
    fun getExportLastStatus(): String = sharedPreferences.getString(KEY_EXPORT_LAST_STATUS, null) ?: ""
    fun getExportWaiting(): Int = sharedPreferences.getInt(KEY_EXPORT_WAITING, 0)
    fun getExportFailed(): Int = sharedPreferences.getInt(KEY_EXPORT_FAILED, 0)
    fun getExportPermission(): String = sharedPreferences.getString(KEY_EXPORT_PERMISSION, null) ?: "unknown"

    /** Last successful export pass timestamp (count/state only). */
    fun setExportSuccess(timestamp: Long) {
        sharedPreferences.edit().putLong(KEY_EXPORT_LAST_SUCCESS, timestamp).apply()
    }

    fun getExportLastSuccess(): Long = sharedPreferences.getLong(KEY_EXPORT_LAST_SUCCESS, 0L)

    /** Persisted weekly comparison gate: at most one readback/report per 7 days. */
    fun setComparisonLastAt(timestamp: Long) {
        sharedPreferences.edit().putLong(KEY_COMPARISON_LAST_AT, timestamp).commit()
    }

    fun getComparisonLastAt(): Long = sharedPreferences.getLong(KEY_COMPARISON_LAST_AT, 0L)

    fun isComparisonDue(nowMs: Long): Boolean {
        val last = getComparisonLastAt()
        if (last <= 0L) return true
        return nowMs - last >= COMPARISON_INTERVAL_MS
    }

    /** Last comparison summary (counts/state only, never food names or record contents). */
    fun setComparisonStatus(attemptAt: Long, status: String, complete: Boolean, readPermission: String) {
        sharedPreferences.edit()
            .putLong(KEY_COMPARISON_LAST_AT, attemptAt)
            .putString(KEY_COMPARISON_LAST_STATUS, status)
            .putBoolean(KEY_COMPARISON_LAST_COMPLETE, complete)
            .putString(KEY_COMPARISON_READ_PERMISSION, readPermission)
            .apply()
    }

    fun getComparisonLastStatus(): String = sharedPreferences.getString(KEY_COMPARISON_LAST_STATUS, null) ?: ""
    fun getComparisonLastComplete(): Boolean = sharedPreferences.getBoolean(KEY_COMPARISON_LAST_COMPLETE, false)
    fun getComparisonReadPermission(): String =
        sharedPreferences.getString(KEY_COMPARISON_READ_PERMISSION, null) ?: "unknown"

    /** One-line UI export status: never includes food names or record contents. */
    fun exportStatusLine(): String {
        if (!isExportEnabled()) return "Export to Health Connect: off"
        val last = getExportLastAttempt().takeIf { it > 0 }?.let { java.time.Instant.ofEpochMilli(it).toString() } ?: "Never"
        val lastExport = getExportLastSuccess().takeIf { it > 0 }
            ?.let { java.time.Instant.ofEpochMilli(it).toString() } ?: "Never"
        val status = getExportLastStatus().ifBlank { "not run" }
        return "Export: $status · last attempt: $last · last export: $lastExport · waiting: ${getExportWaiting()} · " +
            "failed: ${getExportFailed()} · write permission: ${getExportPermission()} · " +
            "read permission: ${getComparisonReadPermission()}"
    }

    /** One-line UI comparison state: last comparison time and complete/incomplete, no meal names. */
    fun comparisonStatusLine(): String {
        val last = getComparisonLastAt().takeIf { it > 0 }?.let { java.time.Instant.ofEpochMilli(it).toString() } ?: "Never"
        val status = getComparisonLastStatus().ifBlank { "not run" }
        val completeness = when {
            getComparisonLastAt() <= 0L -> "unknown"
            getComparisonLastComplete() -> "complete"
            else -> "incomplete"
        }
        return "Comparison: $status · last comparison: $last · $completeness · " +
            "read permission: ${getComparisonReadPermission()}"
    }

    /**
     * Opt-in Android activity history switch; OFF by default (owner consent). While
     * off there is no provider read, no upload and no spool write.
     */
    fun isActivityCollectionEnabled(): Boolean = sharedPreferences.getBoolean(KEY_ACTIVITY_ENABLED, false)

    fun setActivityCollectionEnabled(enabled: Boolean) {
        sharedPreferences.edit().putBoolean(KEY_ACTIVITY_ENABLED, enabled).apply()
    }

    /** Dedicated device_activity producer credential; stored separately from api_key_v2. */
    fun getActivityApiKey(): String = sharedPreferences.getString(KEY_ACTIVITY_API_KEY, null) ?: ""

    fun setActivityApiKey(key: String) {
        sharedPreferences.edit().putString(KEY_ACTIVITY_API_KEY, key.trim()).apply()
    }

    /** Last activity collection summary (counts/states only, never app names or event content). */
    fun setActivityStatus(attemptAt: Long, status: String, cursorMs: Long, pending: Int, stalled: Int) {
        sharedPreferences.edit()
            .putLong(KEY_ACTIVITY_LAST_ATTEMPT, attemptAt)
            .putString(KEY_ACTIVITY_LAST_STATUS, status)
            .putLong(KEY_ACTIVITY_CURSOR, cursorMs)
            .putInt(KEY_ACTIVITY_PENDING, pending)
            .putInt(KEY_ACTIVITY_STALLED, stalled)
            .apply()
    }

    fun getActivityLastAttempt(): Long = sharedPreferences.getLong(KEY_ACTIVITY_LAST_ATTEMPT, 0L)
    fun getActivityLastStatus(): String = sharedPreferences.getString(KEY_ACTIVITY_LAST_STATUS, null) ?: ""
    fun getActivityCursor(): Long = sharedPreferences.getLong(KEY_ACTIVITY_CURSOR, 0L)
    fun getActivityPending(): Int = sharedPreferences.getInt(KEY_ACTIVITY_PENDING, 0)
    fun getActivityStalled(): Int = sharedPreferences.getInt(KEY_ACTIVITY_STALLED, 0)

    /** One-line UI activity status: counts/state only — never app names or event content. */
    fun activityStatusLine(): String {
        if (!isActivityCollectionEnabled()) return "Android activity history: off"
        val last = getActivityLastAttempt().takeIf { it > 0 }
            ?.let { java.time.Instant.ofEpochMilli(it).toString() } ?: "Never"
        val status = getActivityLastStatus().ifBlank { "not run" }
        val cursor = getActivityCursor().takeIf { it > 0 }
            ?.let { java.time.Instant.ofEpochMilli(it).toString() } ?: "none"
        return "Activity: $status · last attempt: $last · cursor: $cursor · " +
            "pending batches: ${getActivityPending()} · stalled: ${getActivityStalled()}"
    }
}
