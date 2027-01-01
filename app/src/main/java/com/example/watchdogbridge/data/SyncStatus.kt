package com.example.watchdogbridge.data

/**
 * User-visible sync readiness and transport labels. The legacy v1 upload path is
 * retired; without an hc/2 credential the app reports the missing hc/2 key and
 * performs no upload instead of retrying a removed endpoint.
 */
object SyncStatus {
    const val MISSING_HC2_KEY = "hc/2 sync credential is missing — enter it in Settings"
    const val MISSING_HC2_KEY_REASON =
        "hc/2 sync credential is missing; upload stopped (v1 upload path retired)"

    fun initialStatus(hc2Configured: Boolean): String =
        if (hc2Configured) "Historical sync runs every 6 hours" else MISSING_HC2_KEY

    fun transport(hc2Configured: Boolean): String =
        if (hc2Configured) "hc/2 per-type receipts" else "hc/2 sync credential missing (v1 upload retired)"
}
