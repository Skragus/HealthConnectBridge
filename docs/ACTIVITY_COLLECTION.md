# Android activity history collection (4.0.9, opt-in)

HealthConnectBridge can collect **Android activity history** and upload it to
ContextKernel's `device.activity/1` ingest contract (server contract:
`docs/device-activity.md` in ContextKernel). Collection is **off by default**
and requires three explicit owner actions: turning on the **Collect Android
activity history** switch, granting Android **Usage Access**, and entering the
dedicated **device activity ingestion key** (a producer credential whose
adapter and domain are `device_activity`, separate from the hc/2 key).

Nothing is collected while the switch is off: no UsageEvents read, no
`queryUsageStats` read, no upload and no spool write. Turning the switch off
stops both collection and uploads; already spooled durable batches stay in
Room and are replayed (same `batch_id`, same body) when collection is enabled
again.

## What is collected and what is never collected

Only these Android provider fields are read:

- `UsageEvents.Event`: event type, timestamp, package name and class name.
  Nine event types are mapped and **all other event types are ignored**:
  `ACTIVITY_RESUMED` → `app.resumed`, `ACTIVITY_PAUSED` → `app.paused`,
  `ACTIVITY_STOPPED` → `app.stopped`, `SCREEN_INTERACTIVE` → `screen.on`,
  `SCREEN_NON_INTERACTIVE` → `screen.off`, `KEYGUARD_SHOWN` → `lock.shown`,
  `KEYGUARD_HIDDEN` → `lock.hidden`, `DEVICE_STARTUP` → `device.started`,
  `DEVICE_SHUTDOWN` → `device.stopped`.
- `UsageStatsManager.queryUsageStats`: Android's own foreground time per app
  for completed `daily`, `weekly`, `monthly` and `yearly` buckets
  (`totalTimeInForeground`). Android's public UsageStats exposes no launch
  count, so `launches` is omitted rather than invented. Bucket enumeration
  (`TotalsBuckets`) covers Android's real aggregate retention beyond the
  event lookback: daily for the collection range (bounded to 40 days), at
  least the last ~4 weeks of weekly buckets, ~6 months of monthly buckets and
  the completed previous calendar year; every bucket is completed
  (`end <= now`), bounded per period and capped (weekly 10, monthly 16,
  yearly 3).

There is **no** title, text, URL, note, notification, content, webpage or
message field in any model, serializer, spool row or status line. The wire
package identifiers are validated against `^[A-Za-z][A-Za-z0-9_.-]{0,127}$`
(package) and `^[A-Za-z0-9][A-Za-z0-9_.$/-]{0,127}$` (component); invalid
values are dropped (an invalid component is omitted while the event is kept;
an app event without a valid package is dropped). The app declares **no
AccessibilityService** permission and requests **no Accessibility access**,
and reads no content or notification APIs. The manifest declares
`android.permission.PACKAGE_USAGE_STATS` (with
`tools:ignore="ProtectedPermissions"`) because Android requires it for the app
to be listed under Settings → Usage access and for the AppOps
`GET_USAGE_STATS` check to ever return `MODE_ALLOWED`; declaring it grants
nothing by itself and the owner still grants Usage Access manually. No
AccessibilityService, notification-listener or content permissions are
declared. The UI status line and logs carry counts and state labels only,
never app names.

An on-device **exclusion list** (Settings → *Android Activity History*)
filters packages before counting, spooling or storage: excluded packages never
appear in coverage counts, events or totals.

## Wire contract (`device.activity/1`)

`POST <BASE_URL>v1/ingest/device-activity` with `X-API-Key` of the dedicated
device-activity producer credential and `X-Source-ID: watchdogbridge`.

```json
{
  "format": "device.activity/1",
  "batch_id": "<uuid>",
  "sent_at": "2027-01-04T21:15:00Z",
  "device": {"id": "<existing prefs device_id>", "platform": "android", "collector": "bridge", "version": "4.0.9"},
  "coverage": [{"start": "...", "end": "...", "state": "complete", "count": 12}],
  "events": [{"type": "app.resumed", "at": "...", "app": "com.example.app", "component": "com.example.app/.Main"}],
  "totals": [{"app": "com.example.app", "period": "daily", "start": "...", "end": "...", "ms": 3600000}]
}
```

- Bodies are canonical deterministic JSON (sorted keys, no whitespace, UTC
  RFC3339 `...Z` timestamps). `key` is never sent: the server derives the
  event key from device, collector, type, at, app and component.
- `twin` (`0..n`, deterministic) separates identical events; it is omitted
  when 0.
- Limits enforced by the builder: ≤ 2000 events, ≤ 128 coverage windows,
  ≤ 2000 totals per batch, body ≤ 1 MiB, each canonical event ≤ 2048 bytes,
  each total ≤ 1024 bytes, coverage window span ≤ 31 days. A run that
  exceeds them is split into multiple batches.
- Totals are Android's own aggregates, sent separately from events, and
  **only completed buckets** (`end <= sent_at`) are ever sent: an in-progress
  bucket is mutable and would conflict on the server.
- The existing `device_id` preference (a UUID) is the device identity.

## States, retention, overlap and cursor

Windows are **fixed, UTC-aligned six-hour intervals**. Each run covers
`max(acknowledged cursor − 48 h overlap, first-run lookback start, 31-day
floor)` through the last completed window (at most 126 windows per run).

| State | Meaning | Count |
| --- | --- | --- |
| `complete` | Read succeeded; event count in the window. 0 only when the read succeeded and the window was unused | events |
| `partial` | Read was truncated/partly read | reported events |
| `unavailable` | Device locked / not unlocked since boot, provider read failure, or aggregate totals read failure | 0 |
| `denied` | Usage Access missing | 0 |
| `expired` | Zero events in the window but non-zero aggregate usage in **any** overlapping completed total bucket (daily, weekly, monthly or yearly) — Android already pruned the event log while aggregates remain | 0 |

- **Locked, denied and expired periods are never treated as zero.** Only a
  window that read successfully with no aggregate usage is `complete`/0.
  Android keeps daily aggregates only ~7 days while weekly (~4 weeks),
  monthly (~6 months) and yearly (~2 years) aggregates remain, so the expired
  check considers every overlapping completed total period, not daily only.
  A totals read failure (provider exception, null query result or an
  out-of-range aggregate — the production source returns null, distinct from
  a genuinely empty result) marks every pending window `unavailable`
  (count 0) rather than risking `complete`/0.
- **First run** looks back at most 31 days and preserves whatever native
  events Android still has; windows whose events were already pruned are
  reported `expired` (noting actual retention), and completed daily, weekly,
  monthly and yearly totals (including the extended retention lookbacks) are
  uploaded separately in the same run.
- **48-hour overlap.** Every run re-reads the last 48 hours before the cursor
  so late events are stored; the server dedupes by identity, so identical
  events/coverage/totals are `duplicate`. Coverage with a different count for
  the same window/state is reported by the server as `conflict` and the first
  stored count is kept.
- **Cursor.** The cursor is persisted **only** after the HTTP 200
  acknowledgement (`batch_status` `stored`/`replay`) covering the run's
  windows: every batch spooled by the run must be acknowledged and no pending
  or stalled batch may remain. `complete` and `expired` windows (a successful
  read whose events Android already pruned) are cursor-eligible; runs whose
  windows are `denied`, `unavailable` or `partial` never advance the cursor.
  A multi-batch run advances only when all of its batches are acknowledged.
  A stalled spool pauses further collection until it retries after cooldown
  or the owner resets it.
- **Durable spool.** Every batch body is persisted in Room before the first
  send and replayed verbatim with the same `batch_id`. HTTP 200
  (`stored`/`replay`) deletes the batch; per-entry `stored`/`duplicate`/
  `extended`/`refused`/`conflict` results are all accounted for. HTTP 200
  `batch_status: suppressed` is **terminal**: the batch is dropped, its
  coverage windows are recorded in a durable fence
  (`activity_suppressed_window`) so they are never re-read or resent under a
  new batch id, and the cursor is not advanced for that run. `409
  batch_id_conflict` or `device_identity_conflict` drops that batch without
  advancing the cursor (a later run re-reads with a fresh batch id).
  `400`/`413`/`422` permanent bad batches are dropped without advancing the
  cursor. `503 device_activity_disabled`, `429`, `5xx`, `404`/`405` (route not
  proxied yet), `409 storage_conflict` and network errors keep the spool and
  retry: after 5 attempts the batch is marked `stalled` (with `nextAttemptAt`
  24 hours ahead) and collection pauses with a visible status. A stalled
  batch retries automatically once the 24-hour cooldown has elapsed (attempts
  reset, same durable body), and the Settings **Retry Stalled Batches**
  action (`ActivityRecovery.retryStalled`) moves every stalled batch back to
  pending, enqueues an immediate one-time run and schedules the periodic job
  without data loss, so the rollout-state 503/404 can never disable
  collection permanently. `401`/`403` stop the run without a retry loop and
  keep the spool; the next scheduled run tries once more.

## Scheduling

A **separate** WorkManager job `ActivityCollect` runs every six hours
(network connected, battery not low, exponential backoff, 30-minute flex) and
is registered with `ExistingPeriodicWorkPolicy.UPDATE` under a stable unique
name, so reboot (`WorkerRestartReceiver.reconcile`) and app upgrade keep
exactly one job. A manual **Collect now** button enqueues a separate one-time
job. The health sync worker (`HealthConnectDailySync`), its mutex, its hc/2
code path, remote sync and export are untouched: activity collection has its
own unique work name, its own worker and its own credential, and a disabled,
failing or stalled activity collector never changes health sync behaviour.

## Local state (Room 4 → 5, additive)

- `activity_spool` — durable batch spool (`batchId`, `runId`, chunk index/total,
  `bodyJson`, `bodyDigest`, attempts, `nextAttemptAt` cooldown, state
  `pending`/`stalled`, `coveredEndMs`).
- `activity_window` — last observed state/count per six-hour window (counts and
  state only, no app names).
- `activity_excluded_package` — on-device exclusion list.
- `activity_suppressed_window` — durable terminal-suppression fence of
  coverage windows that must never be re-read or resent.
- `activity_state` — single-row cursor, first-run completion and last-run
  counts.

Room migration `4 → 5` only adds these five tables; every existing row and
table is kept (`MIGRATION_4_5`, no destructive fallback). Preferences
`watchdog_bridge_prefs` gain `activity_enabled` (default false),
`api_key_activity` (dedicated credential, separate from `api_key_v2`) and
counts-only status fields.

## Owner and deployment residuals (why live uploads stay off)

- The manifest declares `android.permission.PACKAGE_USAGE_STATS`
  (`tools:ignore="ProtectedPermissions"`) so the app appears under Settings →
  Usage access and AppOps can return `MODE_ALLOWED`; the owner still grants
  Usage Access manually on the phone (the declaration grants nothing by
  itself), and no Accessibility access is requested or declared.
- The phone reaches only `kernel.skragus.me` → api (port 8090). ContextKernel
  mounts `POST /v1/ingest/device-activity` on the **ingest** service only, and
  `app/ingestion/compatibility.py` on api does not proxy it yet.
- `DEVICE_ACTIVITY_INGEST_ENABLED` defaults to `false` in ContextKernel.
- The owner must issue a `device_activity` producer credential
  (`adapter=device_activity`, `domain=device_activity`, optionally a
  `device_ids` allowlist), expose/proxy the route, enable the ingest switch,
  grant Usage Access on the phone and enable the switch in the app.

Until then the app is safe while unreachable: `503`, `404`/`405` (route not
proxied yet), `429`, `5xx` and network errors keep the spool and retry
(bounded, then a visible `stalled` state); only `400`/`413`/`422` permanent bad
batches and terminal `suppressed`/conflict dispositions drop a spooled batch,
always without advancing the cursor. The Settings status line shows the last
state, pending and stalled counts. Nothing is collected or uploaded while the
switch is off.
