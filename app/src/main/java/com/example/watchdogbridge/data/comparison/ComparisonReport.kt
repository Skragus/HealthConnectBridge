package com.example.watchdogbridge.data.comparison

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import java.math.BigDecimal
import java.time.LocalDate
import java.time.ZoneOffset

data class ComparisonRecordEntry(
    val clientRecordId: String,
    val hcRecordId: String?,
    val version: Long,
    val caloriesKcal: Double?,
)

data class ComparisonDayEntry(
    val day: LocalDate,
    val complete: Boolean,
    val records: List<ComparisonRecordEntry>,
    val caloriesKcal: BigDecimal?,
)

data class ComparisonReport(
    val rangeStart: LocalDate,
    val rangeEnd: LocalDate,
    val complete: Boolean,
    val days: List<ComparisonDayEntry>,
) {
    val recordCount: Int get() = days.sumOf { it.records.size }

    /** JSON body matching POST /api/hc-export/comparison; no meal names or contents. */
    fun json(): String {
        val root = JsonObject()
        root.addProperty("range_start", rangeStart.toString())
        root.addProperty("range_end", rangeEnd.toString())
        root.addProperty("complete", complete)
        val daysArray = JsonArray()
        for (day in days) {
            val dayJson = JsonObject()
            dayJson.addProperty("day", day.day.toString())
            dayJson.addProperty("complete", day.complete)
            dayJson.addProperty("count", day.records.size)
            day.caloriesKcal?.let { dayJson.addProperty("calories_kcal", it) }
            val recordsArray = JsonArray()
            for (record in day.records) {
                val recordJson = JsonObject()
                recordJson.addProperty("client_record_id", record.clientRecordId)
                record.hcRecordId?.let { recordJson.addProperty("hc_record_id", it) }
                recordJson.addProperty("version", record.version)
                record.caloriesKcal?.let { recordJson.addProperty("calories_kcal", it) }
                recordsArray.add(recordJson)
            }
            dayJson.add("records", recordsArray)
            daysArray.add(dayJson)
        }
        root.add("days", daysArray)
        return root.toString()
    }
}

/**
 * Builds the bounded comparison report from one own-record read. Complete=false stays
 * explicit for denied, failed or partly read ranges and for any capped/invalid day so
 * ContextKernel never turns missing or unreadable records into zero or missing findings.
 */
object ComparisonReportBuilder {
    fun build(read: OwnNutritionRead, rangeStart: LocalDate, rangeEnd: LocalDate): ComparisonReport {
        var overallComplete = read.complete && !read.permissionMissing
        val deduped = linkedMapOf<String, OwnNutritionRecord>()
        val invalidDays = mutableSetOf<LocalDate>()
        var unplaceable = false

        for (record in read.records) {
            val start = record.startTime
            if (start == null) {
                unplaceable = true
                continue
            }
            val day = start.atOffset(ZoneOffset.UTC).toLocalDate()
            if (day < rangeStart || day > rangeEnd) continue
            val clientId = OwnNutritionFilter.reportableClientRecordId(record.clientRecordId)
            if (clientId == null || record.version <= 0L) {
                invalidDays.add(day)
                overallComplete = false
                continue
            }
            val previous = deduped[clientId]
            if (previous == null || isBetter(record, previous)) deduped[clientId] = record
        }
        if (unplaceable) overallComplete = false
        val baseComplete = read.complete && !read.permissionMissing && !unplaceable

        val byDay = deduped.values.groupBy { it.startTime!!.atOffset(ZoneOffset.UTC).toLocalDate() }
        var budget = COMPARISON_MAX_RECORDS_TOTAL
        val days = mutableListOf<ComparisonDayEntry>()
        var day = rangeStart
        while (!day.isAfter(rangeEnd)) {
            val sorted = (byDay[day] ?: emptyList()).sortedWith(
                compareBy<OwnNutritionRecord>({ it.startTime }, { it.clientRecordId })
            )
            var complete = baseComplete && day !in invalidDays
            var kept = sorted
            if (kept.size > COMPARISON_MAX_RECORDS_PER_DAY) {
                kept = kept.take(COMPARISON_MAX_RECORDS_PER_DAY)
                complete = false
            }
            if (kept.size > budget) {
                kept = kept.take(budget)
                complete = false
            }
            budget -= kept.size
            if (!complete) overallComplete = false
            val entries = kept.map { record ->
                ComparisonRecordEntry(
                    clientRecordId = record.clientRecordId!!,
                    hcRecordId = record.hcRecordId?.takeIf { it.isNotBlank() && it.length <= 255 },
                    version = record.version,
                    caloriesKcal = record.caloriesKcal?.takeIf { it.isFinite() && it >= 0.0 },
                )
            }
            val calories = if (complete && entries.all { it.caloriesKcal != null }) {
                entries.fold(BigDecimal.ZERO) { total, entry ->
                    total.add(BigDecimal.valueOf(entry.caloriesKcal!!))
                }
            } else {
                null
            }
            days.add(ComparisonDayEntry(day, complete, entries, calories))
            day = day.plusDays(1)
        }
        return ComparisonReport(
            rangeStart = rangeStart,
            rangeEnd = rangeEnd,
            complete = overallComplete,
            days = days,
        )
    }

    private fun isBetter(candidate: OwnNutritionRecord, current: OwnNutritionRecord): Boolean {
        if (candidate.version != current.version) return candidate.version > current.version
        val candidateStart = candidate.startTime!!
        val currentStart = current.startTime!!
        if (candidateStart != currentStart) return candidateStart > currentStart
        return (candidate.hcRecordId ?: "") > (current.hcRecordId ?: "")
    }
}
