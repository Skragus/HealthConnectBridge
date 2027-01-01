# HealthConnectBridge 4.0.0 — hc/2 sync and remote-triggered sync

Version 4.0.0 (`versionCode 5`). In-place signed update of `com.example.watchdogbridge`.

## What changed

- **hc/2 per-type transport.** When an hc/2 sync credential is entered in
  Settings (`hc/2 sync credential`), the single serialized worker uploads
  `POST /v2/ingest/health-connect` units per record type over the configured
  bounded lookback (1–30 days, split into <=31-day windows):
  - durable per-unit request ids and canonical JSON bodies persisted in Room
    **before** the first send and replayed verbatim until a durable receipt;
  - cheap unchanged confirmation (`confirm` window digest) when the last good
    digest still matches; `409 reread_required` clears the baseline and does one
    bounded full reread with a fresh request id;
  - native identities, source revisions (`clientRecordVersion`,
    `lastModifiedTime`), original units, precise instants, offsets and stage
    order are preserved via the Health Connect library record serialization;
  - empty, `permission_denied`, `partial`, `failed`, `history_limited`,
    `unavailable` and unchanged reads are reported distinctly; a failed or
    empty query is never turned into zero;
  - scans over 1,000 records are paged with a stable scan id and every page
    spooled before sending;
  - per-type Health Connect Changes tokens are acquired before the bounded read,
    deletable records are sent as explicit `{"delete": id}` records (spooled,
    ID-only, only acknowledged after durable acceptance), and the opaque cursor
    advances only after the window and delete batches are accepted or replayed;
  - token expiry, revoked permissions and unsupported changes fall back to a
    fresh bounded read with the gap reported; permanent gaps are not retried in
    a loop.
- **Sleep and steps evidence.** Complete authorized `SleepSessionRecord`
  (bounds, notes, stage order including unknown codes) is transported; a
  separate eligible Health Connect all-origin `StepsAggregate` is captured per
  calendar day with its exact timezone-qualified window and observation time,
  independently of unchanged interval digests. No new health permissions, GPS,
  vendor collectors, notification rules or extra scheduled data syncs.
- **Remote-triggered sync (device side).** A 15-minute WorkManager periodic
  check (`RemoteSyncCheck`, network required) polls
  `GET /v2/bridge/sync-requests/next` with the hc/2 credential. A claimed
  request is handed to the **same serialized sync worker** (no new data sync,
  no arbitrary commands or backfills). After the sync, the worker reports the
  real outcome and Kernel receipt ids to
  `POST /v2/bridge/sync-requests/{id}/result`; the ACK is persisted before
  sending and retried until acknowledged. Manual **Sync History Now**, the
  six-hour scheduled sync and pending ACK state are unchanged and independent.
- **Legacy upload path retired.** The `/v1/ingest/daily` snapshot upload and
  its client code are removed. With no hc/2 credential configured the worker
  logs and reports that the hc/2 key is missing, returns a non-retry outcome and
  makes no network call; stored `device_id`, `api_key`, `lookback_days`, hc/2
  preferences and Room history are preserved. An authorization rejection on
  hc/2 stops the run and is never silently downgraded.
- **Room migration 1 → 2** is additive (`hc2_pending_unit`,
  `hc2_window_state`, `hc2_change_token`, `hc2_pending_ack`); no destructive
  fallback, existing `daily_sync_state` rows survive.

## Setup after install

1. Confirm the installed version shows `4.0.0 (5)` in Settings → App Updates.
2. In Settings, enter the hc/2 sync credential issued by Kernel into
   **hc/2 sync credential** and tap **Save Settings**. Leave **API key** as-is.
3. Tap **Sync History Now** once to bootstrap. The scheduled six-hour sync and
   remote check then run on their own.

## Remote-sync wake latency and limits

The remote check is WorkManager periodic work with a 15-minute minimum. Android
Doze/App Standby may defer it to maintenance windows (minutes to hours; no
battery-optimisation exemption is requested) and network loss defers it until
connectivity returns. Requests expire (default 6 hours) rather than queue
forever. Manual fallback: open the app and tap **Sync History Now**. Nothing
promises an instantaneous wake and no inbound listener exists.

## Rollback

Forward fix only: publish a higher `versionCode` signed with the same
certificate. Never uninstall, clear data or replace the signing key; the
preserved settings and Room history survive, and a blank **hc/2 sync credential**
stops sync with a missing-key report (the v1 upload path is retired).

## Tests

`./gradlew --no-daemon testProdDebugUnitTest` (26 tests): hc/2 canonical JSON
vector and sleep fixture digest, per-type complete/unchanged/reread/paged/
partial/permission/auth-rejection/deletes/aggregate engine cases, Room 1→2
migration with retained legacy ACK row, WorkManager schedule and remote-sync
dedupe, existing pagination and update-manifest checks.

## 4.0.2 fixes (post-deployment evidence)

- Paged reads now pass the provider `pageToken` to subsequent
  `ReadRecordsRequest` calls; previously any type exceeding one 1,000-record page
  (StepsRecord, HeartRateRecord, DistanceRecord, TotalCaloriesBurnedRecord on a
  long window) failed with a repeated-token error.
- Provider calls are paced (800 ms per records page, 300 ms per daily aggregate,
  200 ms per Changes call), granted permissions are cached per run, and a
  Health Connect quota/rate exception waits 40 s and retries once.
- Per-type Changes feeds are limited to StepsRecord, SleepSessionRecord,
  WeightRecord and NutritionRecord (the domains needing deletion/late-edit
  evidence); other types are snapshot-only, cutting provider call volume and
  keeping long custom date-range backfills inside Health Connect rate limits.

## 4.0.4 — dated, typed and full remote syncs with resume

Version 4.0.4 (`versionCode 9` as released). In-place signed update of `com.example.watchdogbridge`, same signing key and no new Health Connect permission.

- **Capability reporting.** The 15-minute `RemoteSyncCheck` poll calls
  `GET /v2/bridge/sync-requests/next?device=<id>&capabilities=date_range,record_types,full_read`.
  Kernel only delivers a dated, typed or full request to a bridge that reported
  the needed capability; older bridges keep receiving configured-lookback
  requests.
- **Dated, typed and full requests applied.** The claim's `start_date`/`end_date`
  (inclusive, capped at UTC today, at most 3,660 days), `types` (restricted to
  the bridge's declared Health Connect record types; `StepsAggregate` is only
  read when `StepsRecord` is requested) and `full` flag are forwarded through
  the worker input (`remote_start_date`, `remote_end_date`, `remote_types`,
  `remote_full`, `remote_claim_attempt`, `remote_resumed`, `remote_lookback`).
  With `full=true` the engine bypasses the stored window checksum and sends all
  records for every window instead of a confirmation-only digest.
- **Resume after interruption.** Completed dated windows are persisted after
  each accepted window (`hc2_remote_progress` key, additive preferences; no
  Room migration). A re-claimed request (`resumed: true`, `claim_attempt > 1`,
  same request id) continues from the first unfinished window; progress and
  receipts survive the 15-minute claim lease and a stopped one-time worker.
- **Result ack.** A dated request's ack outcome includes `read_start_date` and
  `read_end_date` (the range actually read, covering the requested range when
  complete) plus `windows: [{start_date, end_date, count}]` (ascending,
  non-overlapping, count = records read for the window), alongside the existing
  redacted counts, units and Kernel receipt ids.
- **Root cause of the 26 Dec backfill stall.** One-time WorkManager jobs have a
  10-minute execution limit. The 26-type backfill finished ten 31-day windows
  (1 Jan–6 Nov) in about 10 minutes and was stopped partway through the next
  window before NutritionRecord was read, leaving 7 Nov–19 Dec unread; it sent
  no ack and had no per-window resume, so any re-run restarted at 1 Jan and hit
  the same limit. Per-window persisted progress plus requested-type/date
  tracking lets a re-claimed request finish across attempts.
- **Unchanged paths.** Configured-lookback six-hourly sync, the manual **Sync
  History Now** button and remote-result acks behave as before. (At 4.0.4 the
  legacy `/v1/ingest/daily` upload path was still present; it was retired in
  4.0.6.)
- **Retry, unsupported types and progress.** Retryable upload blocks
  (`upload_retry_pending`, `too_many_records`) defer the remote ack until the
  WorkManager retry instead of sending a terminal body; requested types matching
  no supported record type report `blocking_reason: "unsupported_types"`; a
  refreshed claim token replaces unfinished one-time work for the same request
  id; terminal dated acks clear `hc2_remote_progress`.
- **Tests.** `./gradlew --no-daemon testProdDebugUnitTest` (58 tests at 4.0.4)
  adds capability URL, claim parsing and worker-input forwarding,
  configured-request defaults and legacy ack shape, restricted types, full-read
  checksum bypass, persisted first-unfinished window resume, UTC-today/3660-day
  date bounds, deferred retryable ack, unsupported-type blocking, claim-token
  refresh, and ack `read_start_date`/`read_end_date`/`windows` shape/status
  assembly checks.

## 4.0.5 — accepted-only progress clear and bounded receipts

Version 4.0.5 (`versionCode 10`). In-place signed update of
`com.example.watchdogbridge`, same signing key and no new Health Connect
permission.

- **Resume progress cleared only on an accepted ack.** A dated request's
  `hc2_remote_progress` is cleared by `flushPendingAcks` only when Kernel accepts
  the pending ack. `Retry` and a `409 claim_conflict` keep the persisted windows
  so a stale-token re-claim resumes at the first unfinished window instead of
  restarting at window 1.
- **Bounded persisted receipts.** Receipts persisted in `hc2_remote_progress`
  are capped at the 256-receipt ack limit in `RemoteProgress` and the range
  orchestrator.
- **Worker dispatch tests.** Worker-level tests guard the dated-vs-configured
  dispatch: dated remote requests use the persisted range orchestrator and dated
  ack, configured-lookback requests keep the legacy loop and legacy ack shape.
- **Tests.** `./gradlew --no-daemon testProdDebugUnitTest` (63 tests at 4.0.5;
  58 before, 5 added).

## 4.0.6 — legacy v1 upload path retired

Version 4.0.6 (`versionCode 11`). In-place signed update of
`com.example.watchdogbridge`, same signing key and no new Health Connect
permission. The legacy `/v1/ingest/daily` upload path and its client code
(`IngestApi`, `NetworkClient`, v1 models/hasher), the empty Samsung Health
stubs and AAR, and stray `new*.sh` scripts are removed. The bridge uploads only
hc/2 (`POST /v2/ingest/health-connect`). With no hc/2 credential the worker logs
that the hc/2 key is missing and returns a non-retry failure without opening the
database or making a network call; the app status and sync button report the
missing hc/2 credential. Existing shared preferences (`device_id`, preserved
legacy-unused `api_key`, `lookback_days`, hc/2 keys) and Room
`daily_sync_state`/hc/2 tables survive the upgrade.
`./gradlew --no-daemon testProdDebugUnitTest` (67 tests at the 4.0.6 release;
the repository actually had 69 at that commit).

## 4.0.7 — long history syncs in bounded memory and per-type failure ack

Version 4.0.7 (`versionCode 12`). In-place signed update of
`com.example.watchdogbridge`, same signing key and no new Health Connect
permission. No new dependencies, no GPS, no extra scheduled syncs.

- **Why dense 31-day syncs died.** A dated remote request (2026-11-07..2026-12-19,
  full, 13 types; request `812bab73`) is split into <=31-day windows, the first
  31 days holding ~40,000+ Fitbit heart-rate records. Health Connect's 31-day
  `readRecords` collected every record into one list, sorted it globally and
  built a JSON tree per record; `sendPaged` then built every page body (up to
  256 x 1,000 records) in heap before storing the first. WorkManager cancels a
  `CoroutineWorker` at ~10 minutes; the worker rethrew `CancellationException`
  without reporting, so no `/result` was posted, the Kernel lease (900 s)
  expired and the same request was re-claimed 18 times. The worker also caught
  `Exception` but not `Throwable`, so an `OutOfMemoryError` killed the process
  with no report.
- **Bounded streaming reads and page spooling.** `HealthConnectHc2Backend.readRecordsBounded`
  streams at most one 1,000-record provider page at a time through the engine's
  page sink. Each raw page is durably written to the new transient Room table
  `hc2_read_spool` before the next provider page is read, and the page body is
  built/persisted one spool page at a time into `hc2_pending_unit`; all page
  units are still persisted before the first send and replayed verbatim, and
  pending replay fetches one body at a time. An interrupted page persist (error
  or cancellation) deletes the already-persisted page units for that scan under
  `NonCancellable` and drops the spool, and pending replay verifies a page scan
  is complete (`1..pageTotal`, consistent total) before treating the type as
  replayed: an incomplete scan is dropped, its window baseline cleared and the
  window re-read, so a partial page set can never be counted complete or ack
  success. Page bodies keep the same shape
  (`scan`, `number`, `total`), the same page sizes, deterministic
  `metadata.id` ordering inside each bounded page and the same window-digest
  behaviour (pages are still digested by Kernel; small windows keep local
  digest/confirm unchanged). The 31-day/40,000-record HeartRate window now
  reads, stores and sends with at most one page of records and one page body
  in heap at a time and finishes in well under the 10-minute worker budget.
- **Per-type failure isolation and terminal ack.** A requested type whose read
  fails (provider exception, exhausted quota, unsupported/security permission,
  or a `Throwable` such as `OutOfMemoryError`) is reported failed while the
  remaining requested types still complete. Its last-good digest is never
  advanced, no zero/empty and no deletion records are emitted (C1). The result
  ack is terminal and its `blocking_reason` names every failing type with its
  failing-unit count: `failed_types=HeartRateRecord:1,...` (dated and
  configured-lookback acks, including the engine's error-report paths), so
  Kernel does not re-claim the request forever. A dated window with any
  failing-state unit (including `permission_denied`/`history_limited` stop
  states with no stored data) stays unfinished in persisted progress; it is
  re-read on resume and cannot turn into a skipped completed window or a
  succeeded ack.
- **Worker Throwable and cancellation handling.** `HealthConnectDailyWorker`
  catches `Throwable` (rethrowing `CancellationException`). An Error persists a
  terminal failure ack (`blocking_reason: worker_error:<SimpleName>`, flushed
  when possible) and returns `Result.failure()` instead of dying silently or
  retrying forever. A cancelled worker persists a durable terminal ack
  (`worker_cancelled`) under `NonCancellable`; the next worker start flushes it
  before any new claim. No Kernel progress/cancel API is added here: the
  requester cancel route is ContextKernel change T-518, and a cancelled request
  is simply not handed to the bridge again.
- **Room 2 -> 3 additive migration.** Adds only `hc2_read_spool`; every
  existing `hc2_pending_unit`, `hc2_window_state`, `hc2_change_token`,
  `hc2_pending_ack` and `daily_sync_state` row survives with no destructive
  fallback.
- **Tests.** `./gradlew --no-daemon testProdDebugUnitTest` (78 tests at 4.0.7;
  69 before, 9 added): a 31-day/40,000-record HeartRate stream proving bounded
  pages, incremental spool persistence, one-at-a-time page bodies and pending
  replay (40 pages, 40 receipts, unchanged window digest); an interrupted
  page-body persist (CancellationException mid-persist) cleaning partial pages
  and re-reading the full window next sync; an incomplete persisted page scan
  being dropped/re-read rather than counted complete or acked success;
  per-type failure isolation
  (Throwable/NoData/permission-denied) with named `failed_types` reason; a
  dated window with a stop-state failure staying unfinished with a resumed
  claim never acking succeeded; a
  dated worker request with one unreadable type producing a terminal partial
  ack; worker cancellation persisting a `worker_cancelled` ack; worker Error
  producing a `worker_error` failure ack without retry; and a v2 -> v3 additive
  Room migration keeping hc/2 rows. The separate raw-type recovery of the
  7 Nov–19 Dec gap from the protected pre-purge backup and the phone-side crash
  log/recheck remain owner/device steps (no device is attached to this build).
