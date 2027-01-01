package com.example.watchdogbridge.data.activity

import android.app.AppOpsManager
import android.app.KeyguardManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.os.Build
import android.os.Process
import android.os.UserManager
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.Year
import java.time.YearMonth
import java.time.ZoneId
import java.time.temporal.TemporalAdjusters

/** One raw UsageEvents record: only event type, timestamp, package and class are ever read. */
data class RawUsageEvent(
    val eventType: Int,
    val timestampMs: Long,
    val packageName: String?,
    val className: String?,
)

/** Result of one provider read; `truncated` marks a partly read window (`partial`). */
data class RawUsageRead(
    val events: List<RawUsageEvent>,
    val truncated: Boolean = false,
)

/** Android's own aggregate foreground total for one app and completed period bucket. */
data class RawAppTotal(
    val app: String,
    val period: String,
    val startMs: Long,
    val endMs: Long,
    val ms: Long,
    val launches: Int? = null,
)

enum class UsageAccess { GRANTED, DENIED }

/**
 * The only surface the collector has on Android activity data. Implementations
 * may read UsageEvents type/timestamp/package/class and queryUsageStats totals;
 * there is no API for titles, text, URLs, notifications or content.
 */
interface ActivitySource {
    fun usageAccess(): UsageAccess

    /** True only when the device is unlocked and the user is unlocked since boot. */
    fun isDeviceUnlocked(): Boolean

    /**
     * Reads raw events in [startMs, endMs); null means the provider read failed.
     */
    fun readEvents(startMs: Long, endMs: Long): RawUsageRead?

    /**
     * Completed (end <= nowMs) period aggregates overlapping [fromMs, nowMs).
     * Returns null when the provider aggregate read failed (exception, null query result or
     * an out-of-range aggregate) — a genuinely empty result is an empty list, never null —
     * so callers never mistake missing totals for zero usage.
     */
    fun readTotals(fromMs: Long, nowMs: Long): List<RawAppTotal>?
}

/** Strict UsageEvents event-type mapping; every other event type is ignored. */
object UsageEventMapping {
    fun wireType(eventType: Int): String? = when (eventType) {
        UsageEvents.Event.ACTIVITY_RESUMED -> "app.resumed"
        UsageEvents.Event.ACTIVITY_PAUSED -> "app.paused"
        UsageEvents.Event.ACTIVITY_STOPPED -> "app.stopped"
        UsageEvents.Event.SCREEN_INTERACTIVE -> "screen.on"
        UsageEvents.Event.SCREEN_NON_INTERACTIVE -> "screen.off"
        UsageEvents.Event.KEYGUARD_SHOWN -> "lock.shown"
        UsageEvents.Event.KEYGUARD_HIDDEN -> "lock.hidden"
        UsageEvents.Event.DEVICE_STARTUP -> "device.started"
        UsageEvents.Event.DEVICE_SHUTDOWN -> "device.stopped"
        else -> null
    }
}

/** AppOps/Keyguard checks shared by the UI status line and the real source. */
object ActivityPermissions {
    const val OPSTR = AppOpsManager.OPSTR_GET_USAGE_STATS

    fun hasUsageAccess(context: Context): Boolean {
        val ops = context.getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager ?: return false
        return try {
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ops.unsafeCheckOpNoThrow(OPSTR, Process.myUid(), context.packageName)
            } else {
                ops.checkOpNoThrow(OPSTR, Process.myUid(), context.packageName)
            }
            mode == AppOpsManager.MODE_ALLOWED
        } catch (_: Exception) {
            false
        }
    }

    fun usageAccessLabel(context: Context): String =
        if (hasUsageAccess(context)) "Usage Access: granted" else "Usage Access: not granted"

    fun isDeviceUnlocked(context: Context): Boolean {
        val keyguard = context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager ?: return false
        val users = context.getSystemService(Context.USER_SERVICE) as? UserManager ?: return false
        return try {
            !keyguard.isDeviceLocked && !keyguard.isKeyguardLocked && users.isUserUnlocked
        } catch (_: Exception) {
            false
        }
    }
}

/** Real Android source backed by UsageStatsManager (Usage Access), AppOps and Keyguard. */
class AndroidActivitySource(private val context: Context) : ActivitySource {
    private val usage: UsageStatsManager?
        get() = context.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager

    override fun usageAccess(): UsageAccess =
        if (ActivityPermissions.hasUsageAccess(context)) UsageAccess.GRANTED else UsageAccess.DENIED

    override fun isDeviceUnlocked(): Boolean = ActivityPermissions.isDeviceUnlocked(context)

    override fun readEvents(startMs: Long, endMs: Long): RawUsageRead? {
        val manager = usage ?: return null
        return try {
            val events = manager.queryEvents(startMs, endMs) ?: return null
            val event = UsageEvents.Event()
            val out = mutableListOf<RawUsageEvent>()
            var truncated = false
            while (events.hasNextEvent()) {
                if (!events.getNextEvent(event)) break
                if (out.size >= MAX_RAW_EVENTS) {
                    truncated = true
                    break
                }
                if (event.timeStamp < startMs || event.timeStamp >= endMs) continue
                // Only type, timestamp, package and class are read — never any content field.
                out.add(
                    RawUsageEvent(
                        eventType = event.eventType,
                        timestampMs = event.timeStamp,
                        packageName = event.packageName,
                        className = event.className,
                    )
                )
            }
            RawUsageRead(out, truncated)
        } catch (_: SecurityException) {
            null
        } catch (_: Exception) {
            null
        }
    }

    override fun readTotals(fromMs: Long, nowMs: Long): List<RawAppTotal>? {
        // A missing manager is an explicit provider failure, never an empty "no usage" result.
        val manager = usage ?: return null
        val out = mutableListOf<RawAppTotal>()
        val zone = ZoneId.systemDefault()
        // Completed buckets only. The bucket list extends the weekly/monthly/yearly lookbacks
        // beyond the collection range to Android's real aggregate retention (daily ~7 days,
        // weekly ~4 weeks, monthly ~6 months, yearly ~2 years), bounded per period.
        for (bucket in TotalsBuckets.completed(nowMs, fromMs, zone)) {
            // Any provider failure fails the whole aggregate read (null), so the collector marks
            // the pending windows unavailable instead of declaring zero-usage complete/0.
            if (!collect(manager, bucket.interval, bucket.period, bucket.startMs, bucket.endMs, out)) {
                return null
            }
        }
        return out
    }

    /**
     * Reads one completed bucket. Returns false on provider failure (exception, null result or
     * an out-of-range aggregate) so the caller can fail closed; a genuinely empty stats list is
     * success with no entries.
     */
    private fun collect(
        manager: UsageStatsManager,
        interval: Int,
        period: String,
        startMs: Long,
        endMs: Long,
        out: MutableList<RawAppTotal>,
    ): Boolean {
        val span = endMs - startMs
        val stats = try {
            manager.queryUsageStats(interval, startMs, endMs)
        } catch (_: Exception) {
            null
        } ?: return false
        for (item in stats) {
            val pkg = item.packageName ?: continue
            val ms = item.totalTimeInForeground
            if (ms < 0 || ms > span) return false
            if (ms == 0L) continue
            // Android's public UsageStats exposes foreground time only (no launch count);
            // `launches` stays omitted rather than invented.
            out.add(
                RawAppTotal(
                    app = pkg,
                    period = period,
                    startMs = startMs,
                    endMs = endMs,
                    ms = ms,
                    launches = null,
                )
            )
        }
        return true
    }

    companion object {
        const val MAX_RAW_EVENTS = 50_000
    }
}

/**
 * Completed aggregate period buckets to request from queryUsageStats. Pure and
 * unit-testable. Every bucket satisfies the server's device.activity/1 period bounds
 * (daily <= 2 d, weekly <= 8 d, monthly <= 32 d, yearly <= 367 d) and no in-progress
 * bucket is ever emitted. The weekly/monthly/yearly lookbacks extend beyond the collection
 * range to Android's real aggregate retention (weekly ~4 weeks, monthly ~6 months,
 * yearly ~2 years), bounded by fixed caps.
 */
object TotalsBuckets {
    data class Bucket(val interval: Int, val period: String, val startMs: Long, val endMs: Long)

    const val WEEKLY_LOOKBACK_MS = 35L * ActivityContract.DAY_MS
    const val MONTHLY_LOOKBACK_MS = 190L * ActivityContract.DAY_MS
    /** 365 days always reaches the whole previous calendar year. */
    const val YEARLY_LOOKBACK_MS = 365L * ActivityContract.DAY_MS
    const val MAX_DAILY = 40
    const val MAX_WEEKLY = 10
    const val MAX_MONTHLY = 16
    const val MAX_YEARLY = 3

    fun completed(nowMs: Long, fromMs: Long, zone: ZoneId = ZoneId.systemDefault()): List<Bucket> {
        val out = mutableListOf<Bucket>()
        val today = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
        fun startOfDay(date: LocalDate): Long = date.atStartOfDay(zone).toInstant().toEpochMilli()

        // Daily: completed local days overlapping the collection range.
        var day = Instant.ofEpochMilli(fromMs).atZone(zone).toLocalDate()
        var count = 0
        while (!day.isAfter(today) && count < MAX_DAILY) {
            val start = startOfDay(day)
            val end = startOfDay(day.plusDays(1))
            if (end <= nowMs && end > fromMs) {
                out.add(Bucket(UsageStatsManager.INTERVAL_DAILY, "daily", start, end))
            }
            day = day.plusDays(1)
            count++
        }

        // Weekly: completed ISO weeks (Monday start), at least the last ~4 weeks.
        val weeklyFrom = minOf(fromMs, nowMs - WEEKLY_LOOKBACK_MS)
        var weekStart = Instant.ofEpochMilli(weeklyFrom).atZone(zone).toLocalDate()
            .with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
        count = 0
        while (!weekStart.isAfter(today) && count < MAX_WEEKLY) {
            val start = startOfDay(weekStart)
            val end = startOfDay(weekStart.plusWeeks(1))
            if (end <= nowMs && end > weeklyFrom) {
                out.add(Bucket(UsageStatsManager.INTERVAL_WEEKLY, "weekly", start, end))
            }
            weekStart = weekStart.plusWeeks(1)
            count++
        }

        // Monthly: completed local calendar months, at least the last ~6 months.
        val monthlyFrom = minOf(fromMs, nowMs - MONTHLY_LOOKBACK_MS)
        var month = YearMonth.from(Instant.ofEpochMilli(monthlyFrom).atZone(zone).toLocalDate())
        count = 0
        while (!month.atDay(1).isAfter(today) && count < MAX_MONTHLY) {
            val start = startOfDay(month.atDay(1))
            val end = startOfDay(month.plusMonths(1).atDay(1))
            if (end <= nowMs && end > monthlyFrom) {
                out.add(Bucket(UsageStatsManager.INTERVAL_MONTHLY, "monthly", start, end))
            }
            month = month.plusMonths(1)
            count++
        }

        // Yearly: completed local calendar years, at least the previous calendar year.
        val yearlyFrom = minOf(fromMs, nowMs - YEARLY_LOOKBACK_MS)
        var year = Year.from(Instant.ofEpochMilli(yearlyFrom).atZone(zone).toLocalDate())
        count = 0
        while (!year.atDay(1).isAfter(today) && count < MAX_YEARLY) {
            val start = startOfDay(year.atDay(1))
            val end = startOfDay(year.plusYears(1).atDay(1))
            if (end <= nowMs && end > yearlyFrom) {
                out.add(Bucket(UsageStatsManager.INTERVAL_YEARLY, "yearly", start, end))
            }
            year = year.plusYears(1)
            count++
        }
        return out
    }
}
