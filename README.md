# HealthConnectBridge / WatchdogBridge

**Android Health Connect → ContextKernel historical sync bridge**  
Current source version: **4.0.10** (`versionCode 15`). See
[HC2_SYNC.md](HC2_SYNC.md) for the hc/2 per-type sync and remote-triggered
sync design, [docs/NUTRITION_EXPORT.md](docs/NUTRITION_EXPORT.md) for the
opt-in meal export and weekly own-record readback comparison, [ACTIVITY_COLLECTION.md](docs/ACTIVITY_COLLECTION.md) for the
opt-in Android activity history collector, [HISTORICAL_SYNC.md](HISTORICAL_SYNC.md)
for the retired legacy path and
[RELEASE_AND_RECOVERY.md](RELEASE_AND_RECOVERY.md) for signing, release and
recovery procedures. Enduring product and architecture invariants, with their
permanent regression tests, are recorded in [CONTRACT.md](CONTRACT.md); clause
changes are reviewed architecture decisions, not silent edits.

## hc/2 per-type sync (4.0.0)

With an hc/2 sync credential entered under Settings (`hc/2 sync credential`),
the same serialized six-hour/manual worker uploads `POST /v2/ingest/health-connect`
per-type windows with durable receipts, unchanged confirmations, deletions and
sleep/stage plus all-origin daily `StepsAggregate` evidence. A 15-minute
outbound check claims an authorized Kernel remote-sync request and hands it to
that same worker. The bridge uploads only hc/2: the legacy `/v1/ingest/daily`
upload path was retired. With the hc/2 credential blank the worker reports
that the hc/2 key is missing and stops cleanly without any network call. See
[HC2_SYNC.md](HC2_SYNC.md).

HealthConnectBridge is the Android app behind WatchdogBridge. It reads Health
Connect records, preserves original record timestamps and source identities,
and sends them to the canonical
[Skragus/contextkernel](https://github.com/Skragus/contextkernel) ingestion
platform. The backend owns normalization, history and
nutrition/weight/steps interpretation.

## Current sync behavior

- **One historical sync worker, not daily + hourly workers.**
  `HealthConnectDailyWorker` runs every **six hours** under WorkManager's
  unique `HealthConnectDailySync` schedule. Its default lookback is **seven
  days including today**, configurable from 1–30 days in the app.
- **Manual sync and backfill use the same implementation.** The UI offers
  **Sync History Now** and a custom date-range sync. Duplicate pending manual
  ranges are deduplicated; the in-process mutex serializes reads and uploads.
- **The old hourly worker is retired.** Startup and app-upgrade reconciliation
  cancel the previous intraday work and tags. `HealthConnectIntradayWorker`
  remains only as a migration tombstone.
- **All uploads are hc/2.** The bridge posts per-type units to
  `POST /v2/ingest/health-connect`. The legacy `/v1/ingest/daily` upload path
  was retired in 4.0.6; with no hc/2 credential the worker reports the missing
  key and performs no network upload. The default ingestion host is
  **`https://kernel.skragus.me/`**. The old Railway hostname is retired.
- **Paginated reads are explicit.** The hc/2 backend pages every provider read
  and retains per-type completeness and bounded failure states. Failed or empty
  reads never advance a window digest.
- **Dense history is bounded and per-type isolated (4.0.7).** Provider pages
  are streamed and durably spooled one 1,000-record page at a time, page bodies
  are persisted one at a time before sending, and a 31-day window with 40,000+
  heart-rate records no longer materialises all records or all page bodies in
  heap. An unreadable requested type is reported failed while other requested
  types complete, and the terminal remote ack names the failing types
  (`failed_types=Type:count,...`); worker Errors/cancellations persist a
  terminal ack instead of leaving the request unacked. See [HC2_SYNC.md](HC2_SYNC.md)
  4.0.7.
- **Existing local identity is preserved across an in-place upgrade.** The app
  keeps the previous `device_id`, preferences (including the preserved,
  legacy-unused `api_key`), hc/2 settings and Room storage.

## Opt-in meal export to Health Connect (4.0.8)

A Settings switch **Export meals to Health Connect** (OFF by default) lets the
bridge write ContextKernel-owned meals to Health Connect through the dedicated
WRITE_NUTRITION permission. While off the export pass makes no export network
call and no Health Connect write. When on, it runs in the same serialized
worker right after inbound hc/2 sync and never fails, delays or alters inbound
sync or its remote ack:

- `GET /api/hc-export/pending?cursor=...&limit=<=100` (same `X-API-Key` and
  `X-Source-ID: watchdogbridge` headers, same `BuildConfig.BASE_URL` root as
  hc/2) returns pending `present`/`absent` items; every page is persisted in
  the additive Room `hc2_export_queue` table before any write or receipt.
- `present` items become `NutritionRecord`s with client id
  `contextkernel:<entry uuid>`, `clientRecordVersion` = item version, manual
  entry metadata, `+00:00` offsets, slot meal type, energy kcal and only known
  macros (unknown macros are omitted, never zero); higher versions replace on
  the same client id and an identical record at the same version is not
  rewritten.
- `absent` items delete by client record id; successfully written record ids
  are kept in `hc2_exported_record` so inbound nutrition reads skip the bridge's
  own records (client id prefix or own package) and own deletions never enter
  the hc/2 delete upload path (C13).
- `POST /api/hc-export/receipts` sends `written`/`deleted`/`rejected`/`retry`
  in batches of at most 100 after each outcome is persisted; queue rows are
  removed only after a 200. 401 stops the pass without a retry loop, 403
  reports "permission missing", 429/provider quota stops and keeps the place,
  and retries are bounded.
- Refusing WRITE_NUTRITION leaves inbound sync working; Settings shows last
  export attempt, status, waiting/failed counts and permission state (never
  food names). Room 3 → 4 is additive with no destructive fallback. See
  [docs/NUTRITION_EXPORT.md](docs/NUTRITION_EXPORT.md), [HC2_SYNC.md](HC2_SYNC.md) 4.0.8 and [CONTRACT.md](CONTRACT.md) C13.

## Opt-in Android activity history (4.0.9)

A Settings section **Android Activity History** (switch **OFF by default**)
lets the bridge collect Android activity history and upload it to
`POST /v1/ingest/device-activity` in the `device.activity/1` format. It needs
three explicit owner actions: the switch, Android **Usage Access**
(`Settings.ACTION_USAGE_ACCESS_SETTINGS`; the manifest declares
`PACKAGE_USAGE_STATS` with the protected-permission lint ignore so the app is
listed there and AppOps can ever allow it — the grant is still manual), and a
**dedicated device-activity producer credential** stored separately from the
hc/2 key. While the switch is off there is no UsageEvents read, no upload and
no spool write. The app declares no AccessibilityService and requests no
Accessibility access.

- **Only native, privacy-filtered fields:** UsageEvents type/timestamp/package/
  class for nine mapped phone event types (`app.resumed`, `app.paused`,
  `app.stopped`, `screen.on`, `screen.off`, `lock.shown`, `lock.hidden`,
  `device.started`, `device.stopped`; every other event type is ignored) and
  Android's own completed `queryUsageStats` totals for daily/weekly/monthly/
  yearly. No title, text, URL, notification, content or note is read, stored
  or sent. An on-device **exclusion list** filters packages before counting,
  spooling or storage.
- **Coverage is never zero for unreadable periods:** `complete` (0 only when
  the read succeeded and the window was unused), `partial`, `unavailable`
  (locked, read failure or aggregate-totals read failure, count 0), `denied`
  (no Usage Access, count 0) and `expired` (zero events but non-zero aggregate
  usage in any overlapping completed daily/weekly/monthly/yearly total —
  Android already pruned the event log, count 0). First run backfills at most
  31 days of available events and completed totals separately (totals reach
  back to Android's real retention: ~4 weeks weekly, ~6 months monthly, the
  previous calendar year), noting actual retention.
- **Separate six-hour worker:** `ActivityCollect` (unique name, `UPDATE`
  policy so reboot/upgrade keeps one job, network + battery-not-low
  constraints, exponential backoff) owns collection and upload; it is fully
  independent of `HealthConnectDailyWorker` (own worker, no shared mutex, no
  hc/2 code path). Health sync, remote sync and export are unchanged.
- **48-hour overlap, durable spool, acknowledgement cursor:** windows are
  fixed UTC-aligned six-hour intervals; each run re-reads the last 48 hours so
  late events are stored and the server dedupes by identity. Every batch body
  is persisted in Room before the first send and replayed verbatim with the
  same `batch_id`; the cursor advances only after HTTP 200 `stored`/`replay`
  acknowledgement of every batch the run spooled (`denied`, `unavailable` and
  `partial` windows never advance it; `complete` and `expired` do). `suppressed`
  is terminal: the batch is dropped, its windows are fenced durably and never
  resent; `503 device_activity_disabled`, `429`, `5xx`, `404`/`405` and network
  errors keep the spool with bounded retries — an exhausted batch is `stalled`,
  retries automatically after a 24-hour cooldown, and can be reset immediately
  with **Retry Stalled Batches** (which also enqueues an immediate one-time
  run); `401`/`403` stop the run without a retry loop.
- Room 4 → 5 is additive (`activity_spool`, `activity_window`,
  `activity_excluded_package`, `activity_suppressed_window`,
  `activity_state`). Status line and logs show
  counts/state only, never app names. Live uploads additionally wait on the
  ContextKernel deployment residuals (route proxy/switch/producer credential)
  listed in [docs/ACTIVITY_COLLECTION.md](docs/ACTIVITY_COLLECTION.md); the app
  keeps the spool safely while the route is unreachable. See
  [CONTRACT.md](CONTRACT.md) C14.

## Weekly exported-meal comparison and export status (4.0.10)

While **Export meals to Health Connect** is on, the same serialized
`HealthConnectDailyWorker` runs a weekly own-record readback after inbound
hc/2 sync and the export pass, at most once per 7 days (persisted gate; a run
within 7 days makes no provider read or network call). While export is off
there is no readback and no comparison network call.

- **Own records only, last 30 UTC days, read-only.** Reads only `NutritionRecord`s
  whose `clientRecordId` starts with `contextkernel:` or whose data origin is
  this app, paged with `pageToken` and paced, and never writes/updates/deletes
  Health Connect. It does not read meal names.
- **`POST /api/hc-export/comparison`** (same root and `X-API-Key` /
  `X-Source-ID: watchdogbridge` headers as export) carries `range_start`,
  `range_end`, top-level `complete` and one day entry per covered UTC day with
  `count`, calorie sum and `records` (`client_record_id`, optional
  `hc_record_id`, `version`, optional `calories_kcal`). Bounds match the server
  (≤62 days, ≤200 records/day, ≤2000 records/report, ≤1,000,000 bytes).
- **Incomplete is never zero.** Missing `READ_NUTRITION`, provider failure,
  partial paging or a repeated token reports `complete: false` at report and
  day level with only the records actually read; ContextKernel creates missing
  findings only where both are complete. Failed attempts are stamped for the
  weekly gate, so retries wait for the next weekly window instead of looping.
- **Isolated.** The pass has its own error boundary after inbound sync and the
  export pass; readback, permission, rate-limit or network failures never
  fail, delay or alter inbound sync, its remote ack or export.
- **Reinstall index rebuild.** The readback rebuilds `hc2_exported_record` from
  records present in Health Connect (HC id, client id, version) without
  writing anything to Health Connect, keeps rows for unseen records, keys by
  client id when no HC id is exposed, and prevents a duplicate write for a
  record already rebuilt from readback.
- **Settings status.** Shows last export (successful pass), waiting, failed,
  `WRITE_NUTRITION`/`READ_NUTRITION` permission state and last comparison time
  with complete/incomplete — local counts and states only, never food names.
- Additive shared preferences only (no Room migration). See
  [docs/NUTRITION_EXPORT.md](docs/NUTRITION_EXPORT.md) and
  [CONTRACT.md](CONTRACT.md) C15.

## Architecture

```text
Android Health Connect
  → HealthConnectHc2Backend (typed reads, paging, pacing, Changes)
  → HealthConnectDailyWorker (six-hour schedule / manual history / remote sync)
  → Hc2SyncEngine (canonical JSON, Room state, receipts, deletes)
  → Hc2Api POST https://kernel.skragus.me/v2/ingest/health-connect
  → ContextKernel hc/2 ingestion + PostgreSQL
```

This is **not** a second nutrition database, and the bridge must not interpret
missing records as deletions; removals are explicit ID-only delete records.

Activity history is a separate, opt-in pipeline (own worker, credential and
spool; never inside the health worker):

```text
Android UsageStatsManager (Usage Access, on-device exclusion list)
  → ActivityCollectWorker (separate six-hour job, off by default)
  → ActivityCollectRunner (fixed 6h UTC windows, 48h overlap, states, cursor)
  → Room activity_spool (durable batch bodies, replayed verbatim)
  → HttpActivityTransport POST https://kernel.skragus.me/v1/ingest/device-activity
  → ContextKernel device.activity/1 ingestion
```

## Build and configuration

Production application ID: **`com.example.watchdogbridge`** (matches the
installed app). The `staging` flavor adds `.staging`.

```
./gradlew --no-daemon testProdDebugUnitTest assembleProdRelease
```

`local.properties` (gitignored) supplies the local Android SDK path, optional
`baseUrl` overrides, and the **non-committed** release signing values:

```properties
sdk.dir=/home/.../Android/Sdk
# optional overrides (defaults work for production)
# baseUrl="https://kernel.skragus.me/"
# signingStoreFile=/path/to/healthconnectbridge-release.keystore
# signingStorePassword=...
# signingKeyAlias=androiddebugkey
# signingKeyPassword=...
```

The app has a masked **hc/2 sync credential** setting; the old `api_key`
preference is preserved across upgrades but unused for uploads. Release builds
are signed with the recovered original certificate
(`SHA-256 9ce556dc…71575`). Never commit a keystore, password or production
credential.

## Self-updates (GitHub Releases)

- The app checks GitHub Releases on launch and every 12 hours via WorkManager
  (`UpdateCheck`), and when the user taps **Check for Updates** in Settings.
- Settings shows the installed version, available version and release notes,
  and notifies once per new version.
- **Download & Install Update** downloads
  `https://github.com/Skragus/HealthConnectBridge/releases/latest` asset
  `healthconnectbridge.apk`, verifies:
  - `update.json` manifest and APK SHA-256,
  - package ID (`com.example.watchdogbridge`),
  - versionCode newer than installed,
  - APK signing certificate matches both the installed app and the pinned
    release signer,
  then opens Android's native installer confirmation (never a silent install).
  The app needs "Install unknown apps" permission once; it opens the system
  setting when missing.
- Releases are published automatically from version tags (`v<versionName>`) by
  `.github/workflows/android.yml`, which builds the signed APK, verifies the
  signature/package ID, generates `update.json` and the checksum, and creates
  the GitHub Release with the APK assets.

## Release and recovery

See [RELEASE_AND_RECOVERY.md](RELEASE_AND_RECOVERY.md) for the release
checklist, signing-key backup locations, rollback/recovery procedures and
emergency rebuild steps.

## Development and limitations

The UI provides Health Connect permissions, lookback and hc/2 credential
settings, sync-now, WorkManager status, date-range backfill and app updates.
Without an hc/2 credential the UI reports that the hc/2 key is missing and
refuses to start sync. Do not rely
on WorkManager's `SUCCEEDED` alone as independent proof that every Health
Connect record was available. See [HISTORICAL_SYNC.md](HISTORICAL_SYNC.md) for
partial-read, retry and rollback behavior.

The standalone legacy `health-ingest-api` repository is retired; backend fixes
belong in [`Skragus/contextkernel`](https://github.com/Skragus/contextkernel),
and Android app fixes belong here.

## License

MIT
