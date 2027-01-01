# Meal export to Health Connect and weekly readback comparison (4.0.10)

HealthConnectBridge can write ContextKernel-owned meals to Health Connect and,
once a week while export is enabled, read back only its own records to report
which meals are present. Export is **off by default**; nothing is written,
read back or uploaded while the **Export meals to Health Connect** switch is
off. Server contract: `docs/nutrition.md` sections "Outbound nutrition export"
and "Comparing exported meals (T-243)" in ContextKernel.

## Opt-in switch and permissions

- **Export meals to Health Connect** (`export_enabled`, default false) turns on
  the export pass and the weekly comparison.
- Export needs `android.permission.health.WRITE_NUTRITION`; the comparison
  needs `android.permission.health.READ_NUTRITION`. Both are requested through
  the existing Health Connect permission flow. Refusing either leaves inbound
  hc/2 sync and its remote ack working unchanged.
- While the switch is off there is no export network call, no Health Connect
  write, no readback provider read and no comparison network call.

## Export pass (`GET /api/hc-export/pending`, `POST /api/hc-export/receipts`)

The export pass runs in the same serialized `HealthConnectDailyWorker` right
after inbound hc/2 sync and its remote ack under its own error boundary. It
uses the same `BuildConfig.BASE_URL` root, `X-API-Key` and
`X-Source-ID: watchdogbridge` headers as hc/2, and never logs payloads,
credentials or food names.

- `GET /api/hc-export/pending?cursor=...&limit<=100` pages with the cursor
  (repeated-cursor stop, finite page bound). Every fetched item is persisted in
  the additive Room table `hc2_export_queue` before any Health Connect write or
  receipt; crash/stop resumes from the queue.
- `present` → `NutritionRecord` with `clientRecordId = contextkernel:<entry
  uuid>`, `clientRecordVersion = version`, manual-entry metadata, `+00:00`
  offsets, slot meal type, energy kcal and only known macros (unknown macros
  are omitted, never zero). Higher versions replace on the same client id; an
  identical content hash at the same version is not rewritten.
- `absent` → delete by client record id; the receipt carries no
  `hc_record_id`.
- Per-item outcomes (`written`, `deleted`, `rejected`, `retry`) are persisted
  before `POST /api/hc-export/receipts` sends batches of at most 100 items
  (below 1,000,000 bytes); queue rows are removed only after HTTP 200.
- `401` stops the pass without a retry loop; `403` reports permission missing;
  `429`/provider quota stops and keeps the place; transient provider failures
  are `retry` (bounded to 5 attempts) and only record validation is `rejected`.
- Written Health Connect ids are retained in `hc2_exported_record`
  (`hcRecordId -> clientRecordId -> version`), so inbound nutrition reads skip
  the bridge's own records (`contextkernel:` client id prefix or own package
  data origin) and own deletions never enter the hc/2 delete upload path.

## Weekly comparison (`POST /api/hc-export/comparison`)

Once export is enabled, the same worker runs a readback comparison **at most
once per 7 days** (persisted gate `comparison_last_at`, additive shared
preferences; no Room migration). A run within 7 days of the last attempt makes
no provider read and no comparison network call. The attempt timestamp is
persisted before the read so a denied permission, read failure or network
error retries on the next weekly window, never in a tight loop. It runs after
the export pass even when nothing was queued for export that day.

- **Scope:** only the bridge's own `NutritionRecord`s for the last 30
  inclusive UTC days (`range_start = UTC today - 29 days`, `range_end = UTC
  today`). Own means `metadata.clientRecordId` starting with `contextkernel:`
  or `metadata.dataOrigin.packageName` equal to this app's package. Reads page
  with `pageToken` and pace provider calls; meal names are never read.
- **Read-only:** the comparison never inserts, updates or deletes a Health
  Connect record.
- **Incomplete is never zero:** a missing `READ_NUTRITION` permission, provider
  failure, repeated page token or page-bound stop is reported as
  `complete: false` at report level and for every affected day, with the
  records that were actually read. ContextKernel only creates missing findings
  where both the report and the day are `complete`.
- **Report body:** one POST per weekly run with `range_start`, `range_end`,
  top-level `complete` and one entry per covered UTC day:
  `{day, complete, count, calories_kcal, records:[{client_record_id,
  hc_record_id, version, calories_kcal}]}`. `hc_record_id` is omitted when the
  provider exposes none; unknown calories are omitted/null, never zero; day
  calories is the sum of the day's reported record calories when all are known
  and the day is complete.
- **Bounds:** days are unique, inside the range and non-empty (30); each day is
  capped at 200 records and the whole report at 2,000 records, with body bytes
  at most 1,000,000. Any cap truncation, unplaceable record or invalid own
  record (`client_record_id` not `contextkernel:<uuid>`, non-positive version)
  marks that day and the report incomplete instead of sending an invalid body.
- **Error classification:** `200` accepted, `401` auth failure, `403`
  permission missing, `429` rate limited, `400`/`413`/`422` permanent
  rejection, `5xx`/network retry — the same classification as the export
  endpoints.
- **Isolation:** the comparison runs in its own try/catch inside the serialized
  worker after inbound sync and export, so a readback/report failure, rate
  limit, missing permission or network error never fails, delays or alters
  inbound sync, its remote ack or the export pass.

## Reinstall index rebuild

The readback rebuilds `hc2_exported_record` from the own records present in
Health Connect (client id, Health Connect id, version, `writtenAt`) without
writing anything to Health Connect:

- rows for records not seen stay (the 30-day readback cannot speak for older
  rows, and keeping the record id keeps the own-delete filter working);
- an existing row for the same Health Connect id keeps its `contentHash` and
  `writtenAt`; a record whose provider exposes no Health Connect id is keyed by
  its client record id so the own-deletion filter still recognises it;
- the rebuild is idempotent and safe on every weekly comparison;
- a pending export item whose version matches a rebuilt row is treated as
  already written (no double write in Health Connect).

## Settings status

Settings shows local counts and states only, derived from shared preferences:

- **last export** (last successful export pass), last attempt, waiting
  (`queued`/`retry`), failed (`rejected`/`retry`), write permission
  (`WRITE_NUTRITION`) and read permission (`READ_NUTRITION`) state;
- **comparison:** last comparison time, status, `complete`/`incomplete` and
  read permission state.

No food names, meal titles, record bodies or credentials appear in logs,
status lines, receipts, comparison bodies or error strings.

## Storage and release

- Additive shared preferences: `export_last_success`, `comparison_last_at`,
  `comparison_last_status`, `comparison_last_complete`,
  `comparison_read_permission`. Existing `hc2_export_queue` and
  `hc2_exported_record` Room tables (migration 3 → 4) are reused; no new Room
  migration and no destructive fallback.
- Release 4.0.10 (`versionCode 15`), same package and signing key. The owner
  must grant `WRITE_NUTRITION` and `READ_NUTRITION` on the phone, and the
  ContextKernel ingest source credential must carry the `nutrition_export`
  domain (see ContextKernel `docs/nutrition.md`). Live confirmation of a real
  exported meal in Samsung Health and the first live weekly comparison report
  are owner/device residual checks.
