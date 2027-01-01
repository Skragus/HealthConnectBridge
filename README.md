# HealthConnectBridge / WatchdogBridge

**Android Health Connect → ContextKernel historical sync bridge**  
Current source version: **4.0.8** (`versionCode 13`). See
[HC2_SYNC.md](HC2_SYNC.md) for the hc/2 per-type sync and remote-triggered
sync design, [HISTORICAL_SYNC.md](HISTORICAL_SYNC.md) for the retired legacy path and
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
  [HC2_SYNC.md](HC2_SYNC.md) 4.0.8 and [CONTRACT.md](CONTRACT.md) C13.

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
