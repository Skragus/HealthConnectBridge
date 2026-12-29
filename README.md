# HealthConnectBridge / WatchdogBridge

**Android Health Connect → ContextKernel historical sync bridge**  
Current source version: **4.0.0** (`versionCode 5`). See
[HC2_SYNC.md](HC2_SYNC.md) for the hc/2 per-type sync and remote-triggered
sync design, [HISTORICAL_SYNC.md](HISTORICAL_SYNC.md) for the legacy path and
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
that same worker. With the hc/2 credential blank the legacy v1 path below
remains in force. See [HC2_SYNC.md](HC2_SYNC.md).

HealthConnectBridge is the Android app behind WatchdogBridge. It reads Health
Connect records, preserves original record timestamps and source identities,
and sends a field-agnostic raw snapshot to the canonical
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
- **All new uploads go to `POST /v1/ingest/daily`.** The default ingestion host
  is **`https://kernel.skragus.me/`** (local ContextKernel API compatibility
  ingress, forwarding to the local ingest service). The old Railway hostname is
  retired.
- **Paginated and partial reads are explicit.** The repository reads all Health
  Connect pages, records per-type completeness in `_sync`, and retains empty
  successful record types. A failed/incomplete read does **not** advance a
  complete local acknowledgment hash.
- **Existing local identity is preserved across an in-place upgrade.** The app
  keeps the previous `device_id`, preferences, API key and Room storage.

## Architecture

```text
Android Health Connect
  → HealthConnectRepository (raw records + paginated reads)
  → HealthConnectDailyWorker (six-hour schedule / manual history)
  → DataHasher + Room DailySyncState (complete-upload acknowledgments)
  → IngestApi POST https://kernel.skragus.me/v1/ingest/daily
  → ContextKernel API compatibility ingress
  → ContextKernel canonical ingestion + PostgreSQL
```

The app sends the existing V3 field-agnostic payload (`schema_version`, `date`,
`raw_json`, and `source` including `device_id` and `collected_at`). This is
**not** a second nutrition database, and the bridge must not interpret missing
records as deletions.

## Build and configuration

Production application ID: **`com.example.watchdogbridge`** (matches the
installed app). The `staging` flavor adds `.staging`.

```
./gradlew --no-daemon testProdDebugUnitTest assembleProdRelease
```

`local.properties` (gitignored) supplies the local Android SDK path, optional
`baseUrl`/`apiKey` overrides, and the **non-committed** release signing values:

```properties
sdk.dir=/home/.../Android/Sdk
# optional overrides (defaults work for production)
# baseUrl="https://kernel.skragus.me/"
# apiKey="..."
# signingStoreFile=/path/to/healthconnectbridge-release.keystore
# signingStorePassword=...
# signingKeyAlias=androiddebugkey
# signingKeyPassword=...
```

The app also has a masked API-key setting; existing installations keep their
stored API key across upgrades. Release builds are signed with the recovered
original certificate (`SHA-256 9ce556dc…71575`). Never commit a keystore,
password or production credential.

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

The UI provides Health Connect permissions, lookback and API-key settings,
sync-now, WorkManager status, date-range backfill and app updates. Do not rely
on WorkManager's `SUCCEEDED` alone as independent proof that every Health
Connect record was available. See [HISTORICAL_SYNC.md](HISTORICAL_SYNC.md) for
partial-read, retry and rollback behavior.

The standalone legacy `health-ingest-api` repository is retired; backend fixes
belong in [`Skragus/contextkernel`](https://github.com/Skragus/contextkernel),
and Android app fixes belong here.

## License

MIT
