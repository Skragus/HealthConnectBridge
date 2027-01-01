package com.example.watchdogbridge

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.watchdogbridge.data.PreferencesRepository
import com.example.watchdogbridge.data.SyncStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID

/** Guards the preserved local identity and store binding clauses in CONTRACT.md. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PreferencesContractTest {
    private val prefsName = "watchdog_bridge_prefs"

    @Test
    fun epochIsDerivedFromPreservedDeviceIdAndLegacyPreferencesSurvive() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        context.getSharedPreferences(prefsName, Context.MODE_PRIVATE).edit()
            .putString("device_id", "legacy-device")
            .putString("api_key", "legacy-v1-key")
            .putInt("lookback_days", 7)
            .commit()
        val prefs = PreferencesRepository(context)
        assertEquals("legacy-device", prefs.getDeviceId())
        assertEquals("store-legacy-device", prefs.getEpoch())
        assertEquals("legacy-v1-key", prefs.getApiKey())
        assertFalse(prefs.isHc2Configured())

        prefs.setV2ApiKey("  hc2-key  ")
        assertEquals("hc2-key", prefs.getV2ApiKey())
        assertTrue(prefs.isHc2Configured())
        assertEquals("legacy-v1-key", prefs.getApiKey())
        assertEquals(
            "hc2-key",
            context.getSharedPreferences(prefsName, Context.MODE_PRIVATE).getString("api_key_v2", null),
        )

        // Blank hc/2 credential stops sync with a missing-hc/2-key report (CONTRACT C2/C7:
        // the v1 upload path is retired); the preserved v1 key and device id are untouched.
        prefs.setV2ApiKey("")
        assertFalse(prefs.isHc2Configured())
        assertEquals(SyncStatus.MISSING_HC2_KEY, SyncStatus.initialStatus(prefs.isHc2Configured()))
        assertTrue(SyncStatus.transport(prefs.isHc2Configured()).contains("hc/2 sync credential missing"))
        assertEquals("legacy-device", prefs.getDeviceId())
        assertEquals("store-legacy-device", prefs.getEpoch())
        assertEquals("legacy-v1-key", prefs.getApiKey())
    }

    @Test
    fun newInstallationGetsStableDeviceIdEpochAndBoundedLookback() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val prefs = PreferencesRepository(context)
        val deviceId = prefs.getDeviceId()
        UUID.fromString(deviceId)
        assertEquals(deviceId, PreferencesRepository(context).getDeviceId())
        assertEquals("store-$deviceId", prefs.getEpoch())
        assertEquals(7, prefs.getLookbackDays())
        prefs.setLookbackDays(30)
        assertEquals(30, prefs.getLookbackDays())
    }

    @Test
    fun lookbackDaysAreClampedOnReadAndRejectedOutOfRangeOnWrite() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val prefs = PreferencesRepository(context)
        val shared = context.getSharedPreferences(prefsName, Context.MODE_PRIVATE)

        shared.edit().putInt("lookback_days", 99).commit()
        assertEquals(30, prefs.getLookbackDays())
        shared.edit().putInt("lookback_days", 0).commit()
        assertEquals(1, prefs.getLookbackDays())

        for (bad in listOf(0, 31)) {
            var rejected = false
            try {
                prefs.setLookbackDays(bad)
            } catch (_: IllegalArgumentException) {
                rejected = true
            }
            assertTrue("setLookbackDays($bad) must be rejected", rejected)
        }
        assertEquals(1, prefs.getLookbackDays())
    }
}
