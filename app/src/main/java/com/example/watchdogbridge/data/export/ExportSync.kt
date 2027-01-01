package com.example.watchdogbridge.data.export

import android.content.Context
import com.example.healthconnectbridge.BuildConfig
import com.example.watchdogbridge.data.PreferencesRepository
import com.example.watchdogbridge.data.local.AppDatabase
import com.example.watchdogbridge.data.local.Hc2ExportQueueRow
import com.example.watchdogbridge.data.local.Hc2ExportedRecord
import kotlinx.coroutines.CancellationException

/** Redacted export pass summary for logs/status (counts and states only, never food names). */
data class ExportRunStatus(
    val status: String,
    val permission: String = "unknown",
    val fetched: Int = 0,
    val written: Int = 0,
    val deleted: Int = 0,
    val rejected: Int = 0,
    val retry: Int = 0,
    val unchangedWrites: Int = 0,
    val receiptsAccepted: Int = 0,
    val waiting: Int = 0,
    val failed: Int = 0,
)

/**
 * Opt-in outbound export pass. Fetches ContextKernel pending items and persists
 * them in Room before any Health Connect write or receipt; writes/replaces/deletes
 * by clientRecordId; persists each outcome before sending receipts; removes queue
 * rows only after a 200 receipt response. Resumes from the queue on any stop.
 */
class NutritionExportRunner(
    private val store: ExportStore,
    private val transport: ExportTransport,
    private val provider: ExportProvider,
    private val now: () -> Long = { System.currentTimeMillis() },
    private val maxAttempts: Int = 5,
    private val maxFetchPages: Int = 100,
    private val maxProcessBatches: Int = 100,
    private val maxReceiptBatches: Int = 100,
) {
    companion object {
        /** Production wiring: Room queue, Kernel HTTP endpoints and Health Connect writer. */
        fun defaultRunner(
            context: Context,
            prefs: PreferencesRepository,
            database: AppDatabase,
        ): NutritionExportRunner = NutritionExportRunner(
            store = RoomExportStore(database),
            transport = HttpExportTransport(BuildConfig.BASE_URL) { prefs.getV2ApiKey() },
            provider = HealthConnectExportBackend(context),
        )
    }

    private enum class RowResult { WRITTEN, DELETED, REJECTED, RETRY, UNCHANGED_WRITE, STOP }

    private data class RowOutcome(val result: RowResult, val stopReason: String? = null)

    suspend fun run(enabled: Boolean = true): ExportRunStatus {
        if (!enabled) return ExportRunStatus(status = "disabled")
        val granted = try {
            provider.hasWritePermission()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            false
        }
        if (!granted) return ExportRunStatus(status = "permission_missing", permission = "missing")

        val stamp = now()
        store.resetRetryToQueued(stamp)

        var fetched = 0
        var pages = 0
        var cursor: String? = null
        val seenCursors = mutableSetOf<String>()
        while (pages < maxFetchPages) {
            val page = when (val result = transport.fetchPending(cursor, EXPORT_PAGE_LIMIT)) {
                is PendingFetch.Ok -> result.page
                is PendingFetch.AuthFailure ->
                    return finish("auth_failed", "granted", fetched = fetched, httpStatus = result.status)
                PendingFetch.PermissionMissing ->
                    return finish("permission_denied_http", "missing", fetched = fetched)
                PendingFetch.RateLimited ->
                    return finish("rate_limited", "granted", fetched = fetched)
                PendingFetch.Retry ->
                    return finish("retry", "granted", fetched = fetched)
                is PendingFetch.Permanent ->
                    return finish("request_rejected", "granted", fetched = fetched, httpStatus = result.status)
            }
            if (page.items.isNotEmpty()) {
                // Durable before any Health Connect write or receipt.
                store.persistFetched(page.items, stamp)
                fetched += page.items.size
            }
            pages++
            val next = page.nextCursor?.takeIf { it.isNotBlank() }
            if (!page.hasMore || next == null || next == cursor || !seenCursors.add(next)) break
            cursor = next
        }

        var written = 0
        var deleted = 0
        var rejected = 0
        var retry = 0
        var unchanged = 0
        var receipts = 0
        var stopReason: String? = null

        var processBatches = 0
        while (stopReason == null && processBatches < maxProcessBatches) {
            val rows = store.queuedRows(EXPORT_PAGE_LIMIT)
            if (rows.isEmpty()) break
            processBatches++
            for (row in rows) {
                val outcome = processRow(row, stamp)
                when (outcome.result) {
                    RowResult.WRITTEN -> written++
                    RowResult.DELETED -> deleted++
                    RowResult.REJECTED -> rejected++
                    RowResult.RETRY -> retry++
                    RowResult.UNCHANGED_WRITE -> unchanged++
                    RowResult.STOP -> Unit
                }
                if (outcome.stopReason != null) {
                    stopReason = outcome.stopReason
                    break
                }
            }
        }

        if (stopReason == null) {
            var receiptBatches = 0
            while (receiptBatches < maxReceiptBatches) {
                val rows = store.rowsForReceipt(EXPORT_RECEIPT_LIMIT)
                if (rows.isEmpty()) break
                receiptBatches++
                val items = rows.map { row ->
                    ExportReceiptItem(
                        clientRecordId = row.clientRecordId,
                        state = row.state,
                        version = row.version,
                        hcRecordId = if (row.state == "written") row.hcRecordId else null,
                        error = if (row.state == "rejected" || row.state == "retry") {
                            HttpExportTransport.sanitizeError(row.lastError) ?: "error"
                        } else {
                            null
                        },
                    )
                }
                when (val result = transport.sendReceipts(items)) {
                    ReceiptSendResult.Accepted -> {
                        val deleteIds = rows.filter { it.state != "retry" }.map { it.clientRecordId }
                        val keepIds = rows.filter { it.state == "retry" }.map { it.clientRecordId }
                        store.markReceiptAccepted(deleteIds, keepIds, now())
                        receipts += rows.size
                    }
                    is ReceiptSendResult.AuthFailure -> {
                        stopReason = "auth_failed"
                        break
                    }
                    ReceiptSendResult.PermissionMissing -> {
                        stopReason = "permission_denied_http"
                        break
                    }
                    ReceiptSendResult.RateLimited -> {
                        stopReason = "rate_limited"
                        break
                    }
                    ReceiptSendResult.Retry -> {
                        stopReason = "retry"
                        break
                    }
                    is ReceiptSendResult.Permanent -> {
                        stopReason = "receipts_rejected"
                        break
                    }
                }
            }
        }

        return finish(
            status = stopReason ?: "ok",
            permission = if (stopReason == "permission_denied_http" || stopReason == "permission_missing") {
                "missing"
            } else {
                "granted"
            },
            fetched = fetched,
            written = written,
            deleted = deleted,
            rejected = rejected,
            retry = retry,
            unchanged = unchanged,
            receipts = receipts,
        )
    }

    private suspend fun processRow(row: Hc2ExportQueueRow, stamp: Long): RowOutcome {
        if (row.attempts >= maxAttempts) {
            val updated = row.copy(
                state = "rejected",
                lastError = "retry_exhausted",
                receiptPending = true,
                updatedAt = stamp,
            )
            store.saveOutcome(updated, null)
            return RowOutcome(RowResult.REJECTED)
        }
        val attempts = row.attempts + 1
        return when (row.wanted) {
            "present" -> processPresent(row, attempts, stamp)
            "absent" -> processAbsent(row, attempts, stamp)
            else -> {
                val updated = row.copy(
                    state = "rejected",
                    lastError = "invalid_wanted",
                    attempts = attempts,
                    receiptPending = true,
                    updatedAt = stamp,
                )
                store.saveOutcome(updated, null)
                RowOutcome(RowResult.REJECTED)
            }
        }
    }

    private suspend fun processPresent(row: Hc2ExportQueueRow, attempts: Int, stamp: Long): RowOutcome {
        val parsed = ExportRecordParser.parse(row.recordJson)
            ?: return reject(row, attempts, stamp, "invalid_record")
        val spec = if (parsed.clientRecordId == row.clientRecordId) {
            parsed
        } else {
            parsed.copy(clientRecordId = row.clientRecordId)
        }
        val existing = store.writtenRecordForClient(row.clientRecordId)
        if (existing != null && existing.version == row.version &&
            (existing.contentHash == null || existing.contentHash == row.contentHash)
        ) {
            // Identical record at the same version already written: never rewrite (no churn).
            // A row rebuilt from readback after reinstall has no content hash yet; matching
            // version is still proof the record exists in Health Connect (no doubles).
            val updated = row.copy(
                state = "written",
                hcRecordId = existing.hcRecordId,
                lastError = null,
                attempts = attempts,
                receiptPending = true,
                updatedAt = stamp,
            )
            store.saveOutcome(updated, null)
            return RowOutcome(RowResult.UNCHANGED_WRITE)
        }
        return when (val outcome = provider.write(spec, row.version)) {
            is ExportWriteOutcome.Written -> {
                val hcId = outcome.hcRecordId
                if (hcId == null) {
                    return saveRetry(row, attempts, stamp, "provider_missing_record_id", null)
                }
                val updated = row.copy(
                    state = "written",
                    hcRecordId = hcId,
                    lastError = null,
                    attempts = attempts,
                    receiptPending = true,
                    updatedAt = stamp,
                )
                store.saveOutcome(
                    updated,
                    Hc2ExportedRecord(
                        hcRecordId = hcId,
                        clientRecordId = row.clientRecordId,
                        version = row.version,
                        contentHash = row.contentHash,
                        writtenAt = stamp,
                    ),
                )
                RowOutcome(RowResult.WRITTEN)
            }
            is ExportWriteOutcome.Rejected -> reject(row, attempts, stamp, outcome.error)
            is ExportWriteOutcome.Retry -> saveRetry(row, attempts, stamp, outcome.error, null)
            is ExportWriteOutcome.RateLimited -> saveRateLimited(row, stamp, outcome.error)
            ExportWriteOutcome.PermissionMissing -> RowOutcome(RowResult.STOP, "permission_missing")
        }
    }

    private suspend fun processAbsent(row: Hc2ExportQueueRow, attempts: Int, stamp: Long): RowOutcome {
        return when (val outcome = provider.delete(row.clientRecordId)) {
            ExportDeleteOutcome.Deleted -> {
                val updated = row.copy(
                    state = "deleted",
                    hcRecordId = null,
                    lastError = null,
                    attempts = attempts,
                    receiptPending = true,
                    updatedAt = stamp,
                )
                store.saveOutcome(updated, null)
                RowOutcome(RowResult.DELETED)
            }
            is ExportDeleteOutcome.Rejected -> reject(row, attempts, stamp, outcome.error)
            is ExportDeleteOutcome.Retry -> saveRetry(row, attempts, stamp, outcome.error, null)
            is ExportDeleteOutcome.RateLimited -> saveRateLimited(row, stamp, outcome.error)
            ExportDeleteOutcome.PermissionMissing -> RowOutcome(RowResult.STOP, "permission_missing")
        }
    }

    private suspend fun reject(row: Hc2ExportQueueRow, attempts: Int, stamp: Long, error: String): RowOutcome {
        val safe = HttpExportTransport.sanitizeError(error) ?: "rejected"
        val updated = row.copy(
            state = "rejected",
            lastError = safe,
            attempts = attempts,
            receiptPending = true,
            updatedAt = stamp,
        )
        store.saveOutcome(updated, null)
        return RowOutcome(RowResult.REJECTED)
    }

    /** Provider rate limit: stop the pass, keep place, never consume bounded transient attempts. */
    private suspend fun saveRateLimited(row: Hc2ExportQueueRow, stamp: Long, error: String): RowOutcome {
        val safe = HttpExportTransport.sanitizeError(error) ?: "provider_rate_limited"
        val updated = row.copy(
            state = "retry",
            lastError = safe,
            attempts = row.attempts,
            receiptPending = true,
            updatedAt = stamp,
        )
        store.saveOutcome(updated, null)
        return RowOutcome(RowResult.RETRY, "rate_limited")
    }

    private suspend fun saveRetry(
        row: Hc2ExportQueueRow,
        attempts: Int,
        stamp: Long,
        error: String,
        stopReason: String?,
    ): RowOutcome {
        val safe = HttpExportTransport.sanitizeError(error) ?: "retry"
        val updated = row.copy(
            state = "retry",
            lastError = safe,
            attempts = attempts,
            receiptPending = true,
            updatedAt = stamp,
        )
        store.saveOutcome(updated, null)
        return RowOutcome(RowResult.RETRY, stopReason)
    }

    private suspend fun finish(
        status: String,
        permission: String,
        fetched: Int = 0,
        written: Int = 0,
        deleted: Int = 0,
        rejected: Int = 0,
        retry: Int = 0,
        unchanged: Int = 0,
        receipts: Int = 0,
        httpStatus: Int? = null,
    ): ExportRunStatus {
        val (waiting, failed) = try {
            store.counts()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            0 to 0
        }
        return ExportRunStatus(
            status = if (httpStatus != null) "${status}_$httpStatus" else status,
            permission = permission,
            fetched = fetched,
            written = written,
            deleted = deleted,
            rejected = rejected,
            retry = retry,
            unchangedWrites = unchanged,
            receiptsAccepted = receipts,
            waiting = waiting,
            failed = failed,
        )
    }
}
