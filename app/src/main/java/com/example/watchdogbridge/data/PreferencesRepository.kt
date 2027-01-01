package com.example.watchdogbridge.data

import android.content.Context
import android.content.SharedPreferences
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
}
