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

    /** Reads mapped-relevant raw events in [startMs, endMs); null means the provider read failed. */
    fun readEvents(startMs: Long, endMs: Long): RawUsageRead?

    /** Completed (end <= nowMs) period aggregates overlapping [fromMs, nowMs]. */
    fun readTotals(fromMs: Long, nowMs: Long): List<RawAppTotal>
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

    override fun readTotals(fromMs: Long, nowMs: Long): List<RawAppTotal> {
        val manager = usage ?: return emptyList()
        val out = mutableListOf<RawAppTotal>()
        val zone = ZoneId.systemDefault()
        val fromDate = Instant.ofEpochMilli(fromMs).atZone(zone).toLocalDate()
        val today = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()

        // Daily: completed local days overlapping [fromMs, nowMs], bounded to 40.
        var day = fromDate
        var count = 0
        while (!day.isAfter(today) && count < MAX_DAILY_BUCKETS) {
            val start = day.atStartOfDay(zone).toInstant().toEpochMilli()
            val end = day.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
            if (end <= nowMs && end > fromMs) {
                collect(manager, UsageStatsManager.INTERVAL_DAILY, "daily", start, end, out)
            }
            day = day.plusDays(1)
            count++
        }

        // Weekly: ISO weeks (Monday start) in local time; completed weeks only.
        var weekStart: LocalDate = fromDate.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
        count = 0
        while (!weekStart.isAfter(today) && count < MAX_WEEKLY_BUCKETS) {
            val startDate = weekStart
            val start = startDate.atStartOfDay(zone).toInstant().toEpochMilli()
            val end = startDate.plusWeeks(1).atStartOfDay(zone).toInstant().toEpochMilli()
            if (end <= nowMs && end > fromMs) {
                collect(manager, UsageStatsManager.INTERVAL_WEEKLY, "weekly", start, end, out)
            }
            weekStart = weekStart.plusWeeks(1)
            count++
        }

        // Monthly: completed local calendar months.
        var month = YearMonth.from(fromDate)
        count = 0
        while (!month.atDay(1).isAfter(today) && count < MAX_MONTHLY_BUCKETS) {
            val start = month.atDay(1).atStartOfDay(zone).toInstant().toEpochMilli()
            val end = month.plusMonths(1).atDay(1).atStartOfDay(zone).toInstant().toEpochMilli()
            if (end <= nowMs && end > fromMs) {
                collect(manager, UsageStatsManager.INTERVAL_MONTHLY, "monthly", start, end, out)
            }
            month = month.plusMonths(1)
            count++
        }

        // Yearly: completed local calendar years.
        var year = Year.from(fromDate)
        count = 0
        while (!year.atDay(1).isAfter(today) && count < MAX_YEARLY_BUCKETS) {
            val start = year.atDay(1).atStartOfDay(zone).toInstant().toEpochMilli()
            val end = year.plusYears(1).atDay(1).atStartOfDay(zone).toInstant().toEpochMilli()
            if (end <= nowMs && end > fromMs) {
                collect(manager, UsageStatsManager.INTERVAL_YEARLY, "yearly", start, end, out)
            }
            year = year.plusYears(1)
            count++
        }

        return out
    }

    private fun collect(
        manager: UsageStatsManager,
        interval: Int,
        period: String,
        startMs: Long,
        endMs: Long,
        out: MutableList<RawAppTotal>,
    ) {
        val span = endMs - startMs
        val stats = try {
            manager.queryUsageStats(interval, startMs, endMs)
        } catch (_: Exception) {
            null
        } ?: return
        for (item in stats) {
            val pkg = item.packageName ?: continue
            val ms = item.totalTimeInForeground
            if (ms < 0 || ms > span) continue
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
    }

    companion object {
        const val MAX_RAW_EVENTS = 50_000
        const val MAX_DAILY_BUCKETS = 40
        const val MAX_WEEKLY_BUCKETS = 10
        const val MAX_MONTHLY_BUCKETS = 4
        const val MAX_YEARLY_BUCKETS = 3
    }
}
