package com.example.watchdogbridge.data.comparison

/** Transport boundary for the weekly comparison report; mirrors ExportTransport result typing. */
interface ComparisonTransport {
    suspend fun sendComparison(body: String): ComparisonSendResult
}

sealed class ComparisonSendResult {
    data object Accepted : ComparisonSendResult()
    data class AuthFailure(val status: Int) : ComparisonSendResult()
    data object PermissionMissing : ComparisonSendResult()
    data object RateLimited : ComparisonSendResult()
    data object Retry : ComparisonSendResult()
    data class Permanent(val status: Int) : ComparisonSendResult()
}

/** Same status classification as ExportApi's fetchPending/receipts handling. */
object ComparisonHttpClassifier {
    fun classify(status: Int): ComparisonSendResult = when (status) {
        200 -> ComparisonSendResult.Accepted
        401 -> ComparisonSendResult.AuthFailure(status)
        403 -> ComparisonSendResult.PermissionMissing
        429 -> ComparisonSendResult.RateLimited
        400, 413, 422 -> ComparisonSendResult.Permanent(status)
        in 500..599 -> ComparisonSendResult.Retry
        else -> ComparisonSendResult.Permanent(status)
    }
}
