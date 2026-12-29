# HealthConnectBridge Contract

This file records the enduring product and architecture invariants of
HealthConnectBridge (`com.example.watchdogbridge`). It is deliberately short
and stable: implementation mechanics live in
[README.md](README.md), [HC2_SYNC.md](HC2_SYNC.md),
[HISTORICAL_SYNC.md](HISTORICAL_SYNC.md) and
[RELEASE_AND_RECOVERY.md](RELEASE_AND_RECOVERY.md), and one-time feature or
release acceptance criteria (version numbers, setup steps, test counts, a
specific fix) are not part of this contract.

Each clause names permanent regression evidence: a test under `app/src/test`
run by `sh scripts/check.sh`, or an explicit verification procedure where the
behaviour can only be exercised against a real Health Connect provider or a
real signed release.

**Change history and review evidence.** Contract clauses are intentional,
documented architecture decisions. A change that alters behaviour covered here
must update this file and the named regression evidence together in the same
reviewed PR, with the reason in the commit/PR; never silently edit a clause or
weaken a test to make failing behaviour pass. Superseding a clause is a design
decision that needs owner-approved review, not a test fix.

## 1. Ownership and sync topology

**C1. The app is a capture-and-transport client; ContextKernel owns canonical
data.** HealthConnectBridge preserves original record timestamps, source
identities, native record fields and wire envelopes. It performs no nutrition,
weight or step interpretation and keeps no second canonical database.
Missing, empty, failed, permission-denied or partially read provider data is
never converted to zero and never treated as a deletion; hc/2 deletions are
explicit ID-only `{"delete": id}` records. The backend never infers deletion
from absence.
*Evidence:* `Hc2EngineTest.stepsAggregateIsSeparateAndNeverTurnsFailureIntoZero`,
`Hc2EngineTest.permissionDeniedStopsTypeOnceWithoutTokenOrEndlessRetry`,
`Hc2EngineTest.partialReadUsesActualSubrangeAndNeverAdvancesDigest`,
`Hc2EngineTest.deletesUseChangesCursorAndAdvanceOnlyAfterAcceptance`.

**C2. One serialized sync worker owns all uploads.** The periodic
`HealthConnectDailySync` job runs every six hours; manual sync, date-range
backfill and claimed remote requests are enqueued to the same
`HealthConnectDailyWorker`, whose in-process mutex serializes sync runs. The
retired hourly intraday worker/tags are cancelled on reconcile and never
recreated. With no hc/2 credential configured, the legacy `/v1/ingest/daily`
path remains in force; an hc/2 authorization rejection stops the run and is
never silently downgraded to legacy.
*Evidence:* `ScheduleMigrationTest.upgradingCancelsOldJobsAndLeavesExactlyOnePeriodicSync`,
`ScheduleMigrationTest.remoteCheckAndRemoteSyncSchedulingDeduplicates`,
`Hc2EngineTest.authRejectionStopsWithoutFallbackAndKeepsPending`,
`PreferencesContractTest.epochIsDerivedFromPreservedDeviceIdAndLegacyPreferencesSurvive`.

## 2. hc/2 wire and digest contract

**C3. Canonical JSON and digests follow the shared hc/2 contract.** Object keys
sort by Unicode scalar value, no whitespace, literal non-ASCII, plain decimals
without trailing fractional zeroes, negative zero becomes `0`, NUL is
rejected, SHA-256 is lowercase hex. A window digest is the SHA-256 of the
canonical sorted array of per-record canonical digests.
*Evidence:* `CanonicalJsonTest.canonicalVectorMatchesServerContract`,
`CanonicalJsonTest.sleepFixtureRequestDigestMatchesServerContract`,
`CanonicalJsonTest.numbersArePlainDecimalsWithoutTrailingZeros`,
`CanonicalJsonTest.stringsEscapeControlsAndKeepNonAsciiLiteral`,
`CanonicalJsonTest.windowDigestIsOrderIndependentAndDetectsChanges`.

**C4. Every hc/2 body is bound to producer credentials and a declared type.**
Bodies carry `contract: "hc/2"`, the preserved `device` id, deterministic
`epoch = "store-" + device_id`, a declared `type`, a unique `request_id`,
window/actual bounds and state; the HTTP client sends `X-API-Key` and
`X-Source-ID: watchdogbridge` and never logs body, credential or change-token
content. hc/2 declares 27 types: 26 Health Connect record types (each with a
READ permission mapping) plus all-origin daily `StepsAggregate`.
*Evidence:* `ContractInvariantsTest.hc2DeclaresTwentySevenTypesIncludingStepsAggregate`,
`ContractInvariantsTest.hc2RequestEnvelopeCarriesProducerBindingAndDeclaredType`,
`ContractInvariantsTest.apiBindsProducerHeadersAndKeepsCredentialsOutOfLogs`,
`PreferencesContractTest.epochIsDerivedFromPreservedDeviceIdAndLegacyPreferencesSurvive`.

**C5. hc/2 state is replay-exact and never acknowledges unaccepted data.**
Every unit body is canonical JSON persisted in Room before the first send and
replayed verbatim with the same request id until a durable receipt. Unchanged
windows send a digest confirmation instead of records; a `409 reread_required`
clears the baseline and performs one bounded full reread with a fresh request
id. Scans over 1,000 records are paged with a stable scan id and all pages are
spooled before the first send. Partial, failed, permission-limited and
unavailable reads never advance the last-good digest; the per-type Changes
cursor advances only after durable acceptance of the window and delete batches.
*Evidence:* `Hc2EngineTest.completeThenCheapUnchangedConfirm`,
`Hc2EngineTest.rereadRequiredClearsBaselineAndResendsFullWithFreshRequestId`,
`Hc2EngineTest.largeWindowIsPagedWithPersistedPagesAndFinalDigest`,
`Hc2EngineTest.failedUploadReplaysIdenticalRequestAfterRestart`,
`Hc2EngineTest.failedDeleteStaysPendingWithSameBodyAndCursorNotAdvanced`,
`Hc2EngineTest.partialReadUsesActualSubrangeAndNeverAdvancesDigest`.

**C6. Provider reads page, pace and scope Changes feeds.**
`HealthConnectHc2Backend` exhausts every records page with `pageToken` passed
on each request, stops on a null/blank token and fails a type on a repeated
token; it paces provider calls (800 ms per records page, 300 ms per daily
aggregate, 200 ms per Changes call), caches granted permissions per run, and
waits 40 s to retry once on a provider quota/rate-limit error. Changes feeds
are limited to `StepsRecord`, `SleepSessionRecord`, `WeightRecord` and
`NutritionRecord`; the token is acquired before the bounded read, and expiry,
revoked permission or unsupported changes falls back to a fresh bounded read
without looping.
*Evidence:* `PaginationTest` (every page, blank final token, failure, repeated
token), `ContractInvariantsTest.providerBackendPagesPacesAndRetriesQuotaOnce`,
`ContractInvariantsTest.changesFeedsAreScopedToFourCoreTypes`,
`Hc2EngineTest.changesTokenIsAcquiredBeforeBoundedReadAndDrainedAfterAcceptance`,
`Hc2EngineTest.changesFeedsOnlyForCoreTypes`.
Verification procedure for the provider-only parts: confirm the named source
guards in `HealthConnectHc2Backend.kt` still match and run a real-device
Health Connect sync over a >1,000-record window before release.

## 3. Local state, identity and in-place upgrade

**C7. App identity and local state are preserved across in-place upgrades.**
Production application id stays `com.example.watchdogbridge` (staging adds
`.staging`). The app keeps the shared-preferences file
`watchdog_bridge_prefs` (`device_id`, existing v1 `api_key`, `lookback_days`
1–30) and Room database `watchdog_bridge_db`. The hc/2 credential is stored
separately (`api_key_v2`, masked, never logged); blank restores legacy.
Room migration 1 → 2 is additive (`hc2_pending_unit`, `hc2_window_state`,
`hc2_change_token`, `hc2_pending_ack`) with no destructive fallback, keeping
existing `daily_sync_state` acknowledgements. Never uninstall or clear app data
to resolve a signature or upgrade problem.
*Evidence:* `Hc2MigrationTest.upgradesRoomWithoutDestructiveFallbackAndKeepsLegacyAckHistory`,
`PreferencesContractTest.epochIsDerivedFromPreservedDeviceIdAndLegacyPreferencesSurvive`,
`PreferencesContractTest.newInstallationGetsStableDeviceIdEpochAndBoundedLookback`,
`ContractInvariantsTest.upgradeAndLegacySwitchHaveNoDestructiveFallback`.

## 4. Release and CI boundary

**C8. Ordinary CI never sees release signing secrets; signed releases run
only for matching version tags.** Pull-request and `main` runs execute unit
tests only (`testProdDebugUnitTest`). Android signing secrets are decoded only
in a `push` of a `refs/tags/v*` tag, and release publication additionally
requires the tag to equal `v<versionName>`. Release identity is fixed: package
`com.example.watchdogbridge`, higher `versionCode`, same signing certificate
(pinned SHA-256 `9ce556dcb4be44470da0f5f6399c1d858e8ba1d4b4c690158efb381ef1471575`);
keystores, passwords, production credentials and `local.properties` are never
committed.
*Evidence:* `ContractInvariantsTest.workflowGatesSigningSecretsBehindVersionTagPush`,
`ContractInvariantsTest.localCheckMatchesCiUnitTestStepAndNeedsNoSecrets`,
`ContractInvariantsTest.releaseSignerAndPackageIdentityArePinnedEverywhere`.
Verification procedure for an actual release: follow the tag checklist in
`RELEASE_AND_RECOVERY.md`; PR/main CI logs must show no signing step ran.

**C9. Self-updates verify before invoking the Android installer.** The update
client requires the release's `update.json` and APK asset, verifies the
manifest and APK SHA-256, package id, a `versionCode` newer than installed,
the APK certificate matching the installed app, and the pinned release signer,
then opens Android's native installer confirmation; it never silently
installs.
*Evidence:* `UpdateManifestTest.parsesReleaseAndManifest`,
`UpdateManifestTest.rejectsReleaseWithoutManifestOrApk`,
`ContractInvariantsTest.releaseSignerAndPackageIdentityArePinnedEverywhere`.
Verification procedure: inspection of `UpdateManager.downloadAndVerify`
(checksum, package, versionCode, installed and pinned signer checks before
`installApk`).

## 5. Verification expectations

**C10. Local checks are isolated and match CI's unit-test step.** `sh
scripts/check.sh` runs `./gradlew --no-daemon testProdDebugUnitTest`; tests use
Robolectric, temporary folders and in-memory/fixture state only, need no
device, network, Health Connect provider, or signing secrets, and must not be
replaced by build/signing steps. The `build` job in
`.github/workflows/android.yml` runs the same unit-test command on every PR and
main push.
*Evidence:* `ContractInvariantsTest.localCheckMatchesCiUnitTestStepAndNeedsNoSecrets`;
run `sh scripts/check.sh` and report the pass count in the PR/ticket evidence.

## Not part of this contract

Release notes and one-time acceptance criteria for specific versions (for
example the 4.0.0 hc/2 rollout, the 4.0.1 epoch derivation fix, the 4.0.2 paged
reader/pacing fixes), setup steps, and current test counts are recorded in
`HC2_SYNC.md` and `RELEASE_AND_RECOVERY.md`. They describe a point in time,
not an enduring invariant.
