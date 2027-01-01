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
recreated. The bridge uploads only hc/2; the legacy `/v1/ingest/daily` upload
path is removed. With no hc/2 credential configured, the worker logs that the
hc/2 key is missing and stops with a non-retry outcome without any network
call; an hc/2 authorization rejection stops the run and is never silently
downgraded.
*Evidence:* `ScheduleMigrationTest.upgradingCancelsOldJobsAndLeavesExactlyOnePeriodicSync`,
`ScheduleMigrationTest.remoteCheckAndRemoteSyncSchedulingDeduplicates`,
`Hc2EngineTest.authRejectionStopsWithoutFallbackAndKeepsPending`,
`PreferencesContractTest.epochIsDerivedFromPreservedDeviceIdAndLegacyPreferencesSurvive`,
`LegacyV1RetirementTest.missingHc2KeyStopsWithoutLegacyUploadOrRetry` (also asserts the
logged `SyncStatus.MISSING_HC2_KEY_REASON`),
`LegacyV1RetirementTest.legacyV1UploadImplementationIsRemoved`.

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
`ContractInvariantsTest.backendRecordTypeMapCoversEveryDeclaredType`,
`ContractInvariantsTest.apiBindsProducerHeadersAndKeepsCredentialsOutOfLogs`,
`PreferencesContractTest.epochIsDerivedFromPreservedDeviceIdAndLegacyPreferencesSurvive`.

**C5. hc/2 state is replay-exact and never acknowledges unaccepted data.**
Every unit body is canonical JSON persisted in Room before the first send and
replayed verbatim with the same request id until acceptance or terminal
rejection. Only acceptance produces a receipt; a `409` conflict or a permanent
rejection deletes the pending unit without one. Unchanged windows send a digest
confirmation instead of records; a `409 reread_required` clears the baseline
and performs one bounded full reread with a fresh request id. Scans over 1,000
records are paged with a stable scan id: provider pages are read one bounded
page at a time, each raw page is durably spooled before the next provider read,
each page body is built from one spool page at a time, and all page units are
persisted in Room before the first send (the window is never materialised as
one record list or as all page bodies in heap at once). Pending replay loads
one persisted body at a time and replays a pending page scan only when the
scan is complete (pages `1..pageTotal` all present and consistent); an
interrupted persist cannot leave a partial page set, and any incomplete scan
is dropped, its window baseline cleared and the window re-read instead of
being counted complete (`incomplete_scan`). Partial, failed, permission-limited and
unavailable reads never advance the last-good digest. The last delete batch of
a drain carries the next Changes cursor, and that cursor is persisted only
after durable acceptance of that batch; a drain with no deletions persists the
drained next token immediately.
The cursor mechanism is fail-closed: a permanently rejected (`rejected_*`)
window or a retryable failed upload (including a pending `confirm`) surfaces
its blocking state and leaves the per-type Changes cursor at its last accepted
position. The guard before `drainDeletes` requires that the current window send
path ended in durable acceptance and that no pending unit of that type remains,
for any kind (not only `window`/`page`/`partial`), so the drain does not run
past unaccepted work. A rejected or retry-pending window is re-read on a later
run and the cursor advances only once that window or delete batch is accepted.
*Evidence:* `Hc2EngineTest.completeThenCheapUnchangedConfirm`,
`Hc2EngineTest.rereadRequiredClearsBaselineAndResendsFullWithFreshRequestId`,
`Hc2EngineTest.largeWindowIsPagedWithPersistedPagesAndFinalDigest`,
`Hc2EngineTest.denseThirtyOneDayHeartRateWindowIsReadStoredAndSentInBoundedMemory`,
`Hc2EngineTest.interruptedStreamedPagePersistCleansPartialPagesAndRereadsWindow`,
`Hc2EngineTest.incompletePersistedPageScanIsNeverReplayedAsComplete`,
`Hc2EngineTest.failedUploadReplaysIdenticalRequestAfterRestart`,
`Hc2EngineTest.deletesUseChangesCursorAndAdvanceOnlyAfterAcceptance`,
`Hc2EngineTest.permanentRejectionDoesNotAdvanceChangesCursor`,
`Hc2EngineTest.retryableConfirmStaysPendingAndDoesNotAdvanceChangesCursor`,
`Hc2EngineTest.failedDeleteStaysPendingWithSameBodyAndCursorNotAdvanced`,
`Hc2EngineTest.partialReadUsesActualSubrangeAndNeverAdvancesDigest`.

**C6. Provider reads page, pace and scope Changes feeds.**
`HealthConnectHc2Backend.readRecordsBounded` exhausts every records page with
`pageToken` passed on each request, stops on a null/blank token and fails a type
on a repeated token; it streams at most one 1,000-record provider page at a time
to the engine's durably spooled page sink instead of collecting the window in
memory. It paces provider calls (800 ms per records page, 300 ms per daily
aggregate, 200 ms per Changes call), caches granted permissions for 20 s of
`elapsedRealtime` TTL, and waits 40 s to retry once on a provider
quota/rate-limit error (only before any page was emitted). Changes feeds are
limited to `StepsRecord`, `SleepSessionRecord`, `WeightRecord` and
`NutritionRecord`; the token is acquired before the bounded read. A mid-drain
token expiry deletes the token and fetches a fresh one, stopping that type for
the run with `changes_token_expired`; missing or revoked permission deletes the
token and stops the type with `permission_denied`; a type whose changes token
cannot be obtained (unsupported changes) stays snapshot-only.
*Evidence:* `ContractInvariantsTest.providerBackendPagesPacesAndRetriesQuotaOnce`
(source guard for `pageToken = token`, the three `pace(...)` intervals, the
one-shot quota retry and the 20 s permission cache),
`ContractInvariantsTest.changesFeedsAreScopedToFourCoreTypes`,
`Hc2EngineTest.changesTokenIsAcquiredBeforeBoundedReadAndDrainedAfterAcceptance`,
`Hc2EngineTest.changesFeedsOnlyForCoreTypes`,
`Hc2EngineTest.permissionDeniedStopsTypeOnceWithoutTokenOrEndlessRetry`,
`Hc2EngineTest.denseThirtyOneDayHeartRateWindowIsReadStoredAndSentInBoundedMemory`.
Gap: `PaginationTest` exercises the legacy `PageReader.readAllPages` helper
used by `HealthConnectRepository`, not the hc/2 backend's own page loop; the
blank final-token stop and repeated-token failure in
`HealthConnectHc2Backend.readRecordsBounded` have no dedicated unit test, and no
unit test exercises a mid-drain token expiry.
Verification procedure for the provider-only parts: confirm the named source
guards and the paging loop in `HealthConnectHc2Backend.kt` still match, and
run a real-device Health Connect sync over a >1,000-record window before
release.

## 3. Local state, identity and in-place upgrade

**C7. App identity and local state are preserved across in-place upgrades.**
Production application id stays `com.example.watchdogbridge` (staging adds
`.staging`). The app keeps the shared-preferences file
`watchdog_bridge_prefs` (`device_id`, preserved legacy-unused v1 `api_key`,
`lookback_days` 1–30) and Room database `watchdog_bridge_db`. The hc/2
credential is stored separately (`api_key_v2`, masked, never logged); a blank
credential stops sync with a missing-hc/2-key report (the v1 upload path is
retired).
Room migrations are additive with no destructive fallback: 1 → 2 adds
`hc2_pending_unit`, `hc2_window_state`, `hc2_change_token`, `hc2_pending_ack`
keeping existing `daily_sync_state` acknowledgements, 2 → 3 adds the
transient bounded read spool `hc2_read_spool` keeping every existing hc/2 row,
3 → 4 adds the opt-in export queue `hc2_export_queue` and the retained
written-record index `hc2_exported_record` keeping every existing hc/2, spool
and export row, and 4 → 5 adds the opt-in Android activity spool
`activity_spool` (including its `nextAttemptAt` stalled-batch cooldown
column), per-window state `activity_window`, exclusion list
`activity_excluded_package`, terminal-suppression fence
`activity_suppressed_window` and cursor/first-run state `activity_state`
keeping every existing hc/2, spool, export and legacy row. The activity
credential (`api_key_activity`) is stored separately from `api_key_v2`, and
the activity collection switch (`activity_enabled`, off by default) is
separate from the health settings.
Never uninstall or clear app data to resolve a signature or upgrade problem.
*Evidence:* `Hc2MigrationTest.upgradesRoomWithoutDestructiveFallbackAndKeepsLegacyAckHistory`,
`Hc2MigrationTest.upgradesV2ToV3AdditivelyKeepingHc2Rows`,
`Hc2MigrationTest.upgradesV3ToV4AdditivelyKeepingHc2ExportAndLegacyRows`,
`ActivityMigrationTest.upgradesV4ToV5AdditivelyKeepingEveryExistingRow`,
`PreferencesContractTest.epochIsDerivedFromPreservedDeviceIdAndLegacyPreferencesSurvive`,
`PreferencesContractTest.newInstallationGetsStableDeviceIdEpochAndBoundedLookback`,
`PreferencesContractTest.lookbackDaysAreClampedOnReadAndRejectedOutOfRangeOnWrite`,
`ContractInvariantsTest.upgradeAndLegacySwitchHaveNoDestructiveFallback`,
`LegacyV1RetirementTest.storedPreferencesAndSyncHistorySurviveMissingCredentialRun`.

## 4. Release and CI boundary

**C8. Ordinary CI never sees release signing secrets; signing runs only on
`v*` tag pushes and release publication only for the matching tag.**
Pull-request and `main` runs execute unit tests only
(`testProdDebugUnitTest`). Android signing secrets are decoded only in a `push`
of a `refs/tags/v*` tag, and release publication additionally requires the tag
to equal `v<versionName>`. Release identity is fixed: package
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

## 6. Remote-triggered sync control

**C11. Remote sync requests report capabilities and honor dated, typed, full-read and resumable ranges.** The 15-minute outbound poll reports `capabilities=date_range,record_types,full_read`; Kernel never claims a request needing a capability the bridge did not report. A dated request applies its inclusive `start_date`/`end_date` (capped at UTC today, at most 3,660 days), restricts reads to the requested Health Connect record types (skipping `StepsAggregate` unless `StepsRecord` is requested) and, with `full`, resends all records even when the stored window checksum matches. Completed date windows are persisted so a re-claimed (`claim_attempt > 1`, `resumed: true`) request continues from the first unfinished window instead of restarting the range; a window with any failing unit (`SyncReport.FAILURE_STATES`: failed, partial, permission_denied, history_limited, unavailable, disabled) stays unfinished in persisted progress and is re-read on resume instead of being skipped. Progress is persisted after each completed window and after each record-type checkpoint with a last-progress timestamp (`updated_at`) and a bounded completed/in-progress summary (`checkpoints`: completed types, last active type, last-active timestamp, acknowledged count; at most 16 checkpoints, 64 types each, 80-char type names, 200 windows, 256 receipts, 32 KiB JSON) that never stores Health Connect record contents. Every dated remote request checkpoints each requested record type (and `StepsAggregate` when steps are requested) as it completes, so a resumed or re-claimed request continues at the next unfinished type of the first unfinished window instead of restarting window 1; a type is checkpointed only when the report has no blocking reason and every unit of it is `complete` or `unchanged`, and a crash between the last checkpoint and window completion finishes the window without re-reading. A full read additionally plans smaller windows (7 days, widened so the plan never exceeds the 200-window ack bound). A dated result ack names the range actually read with `read_start_date`/`read_end_date` and a non-empty ascending non-overlapping `windows: [{start_date, end_date, count}]` list; its `blocking_reason` is bounded to the Kernel 200-char limit (a `failed_types=Type:count,...` list is cut at a comma boundary) and names the last active window/type as `;last=Type@start..end`, and the canonical ack body is trimmed (receipts, then units, then windows) to stay within the Kernel 16384-byte result limit while a succeeded dated ack keeps a non-empty window list and at least one receipt. Configured-lookback requests, the six-hour sync and the manual button keep their existing shape and behaviour. Progress is cleared only when the pending ack is accepted (`Retry` and `409 claim_conflict` keep it) and only by the ack of that open request; persisted receipts are capped at the 256-receipt ack limit. Kernel's result ack is terminal and idempotent and has no non-terminal progress field, so mid-run progress is visible through request status only when the request reaches a terminal partial/failed/succeeded ack (completed `windows`, `read_start_date`/`read_end_date`, `blocking_reason`); the persisted progress is the client-side resume state.
*Evidence:* `RemoteSyncTest.pollUrlReportsDatedTypesAndFullCapabilities`,
`RemoteSyncTest.parsesDatedRequestAndForwardsEveryFieldIntoWorkerInput`,
`RemoteSyncTest.configuredLookbackRequestKeepsDefaultsAndFullConfiguredTypes`,
`RemoteSyncTest.requestedTypesAreRestrictedToKnownRecordTypes`,
`RemoteSyncTest.resumedRangeContinuesFromFirstUnfinishedWindowWithPersistedProgress`,
`RemoteSyncTest.datedWindowWithStopStateFailureStaysUnfinishedAndResumedClaimDoesNotSucceed`,
`RemoteSyncTest.configuredLookbackRemoteRequestUsesLegacyAckWithoutDatedFields`,
`RemoteSyncTest.datedRemoteAckAssemblesStatusAndReadRange`,
`RemoteSyncTest.resultAckCarriesReadRangeAndExactWindowShape`,
`RemoteSyncTest.retryableBlockingDefersRemoteAck`,
`RemoteSyncTest.remoteDatesCapAtUtcTodayAndEnforceRangeBound`,
`RemoteSyncTest.unsupportedRequestedTypesProduceClearBlockingReason`,
`RemoteSyncTest.progressPersistsLastProgressTimestampAndInProgressCheckpoint`,
`RemoteSyncTest.resumedClaimContinuesFromPerTypeCheckpointInsteadOfRestartingWindow`,
`RemoteSyncTest.fullReadPlansSmallerWindowsWithinWorkerLimitAndAckWindowBound`,
`RemoteSyncTest.cancelledWorkerAckNamesLastActiveWindowAndTypeAndCompletedWindows`,
`RemoteSyncTest.ackBlockingReasonAndBodyStayWithinKernelBounds`,
`RemoteSyncTest.progressBoundsCheckpointsTypesAndReceiptsAndParsesLegacyJson`,
`RemoteSyncTest.lastActiveOrdersByInstantNotTimestampText`,
`RemoteSyncTest.crashBetweenLastCheckpointAndWindowCompletionFinishesWindowWithoutRereading`,
`RemoteSyncTest.perTypeStopStateStaysUnfinishedAndResumesThatType`,
`RemoteSyncTest.blockedMultiUnitReportDoesNotCheckpointTypeOrCompleteWindow`,
`RemoteSyncTest.wholeWindowReportWithoutAcknowledgedUnitsStaysUnfinished`,
`RemoteSyncDispatchTest.reportRemoteClearsProgressOnlyWhenAckAccepted`,
`RemoteSyncDispatchTest.acceptedAckForDifferentRequestKeepsOpenProgress`,
`RemoteSyncDispatchTest.staleTokenReclaimReusesPersistedWindowsWithoutRestartingAtWindowOne`,
`RemoteSyncDispatchTest.persistedProgressReceiptsAreBoundedToAckLimit`,
`RemoteSyncDispatchTest.datedRemoteRequestThroughWorkerUsesOrchestratorAndDatedAck`,
`RemoteSyncDispatchTest.configuredLookbackRequestThroughWorkerUsesLegacyLoopAndLegacyAck`,
`RemoteSyncDispatchTest.workerStartFlushAcceptsAckPersistedByRetry`,
`RemoteSyncDispatchTest.workerCancellationWithProgressPersistsPartialAckNamingLastActiveAndWindows`,
`RemoteSyncDispatchTest.resumedWorkerContinuesFromCheckpointAfterCancellation`,
`RemoteSyncDispatchTest.perTypeCheckpointKeepsRawRecordAndIngestContractsUnchanged`,
`RemoteSyncDispatchTest.fullReadDatedRequestThroughRunnerPlansSevenDayWindows`,
`RemoteSyncDispatchTest.multiUnitTypeWithAcceptedThenPendingUnitIsNotCheckpointedOrCompleted`,
`RemoteSyncDispatchTest.datedStepsRequestCheckpointsStepsAndAggregateItemsAndCompletesWindow`,
`ScheduleMigrationTest.remoteSyncRefreshesClaimTokenAndDeduplicatesIdenticalClaims`,
`Hc2EngineTest.fullReadSkipsChecksumAndSendsAllRecords`,
`Hc2EngineTest.restrictedTypesOnlyReadRequestedRecordTypesAndSkipAggregates`,
`Hc2EngineTest.completeThenCheapUnchangedConfirm`.

**C12. Dense history syncs are bounded and per-type failures end with a terminal ack.**
A long (up to 31-day) window with tens of thousands of records (for example
HeartRateRecord) is read, stored and sent in bounded memory: provider pages are
streamed and durably spooled one at a time, page bodies are materialised one at
a time, and pending bodies are replayed one at a time; the 31-day/40,000-record
window never materialises all records or all page bodies in heap. A requested
type that cannot be read (provider exception, exhausted quota,
unsupported/security, or a Throwable such as OutOfMemoryError) is reported
failed without stopping the other requested types; its last-good digest is
never advanced and no zero or deletion records are emitted (C1). A dated or
configured remote result ack is terminal and its `blocking_reason` names the
failing types with their failing-unit counts (`failed_types=Type:count,...`),
so Kernel does not re-claim the request forever. The worker catches Throwable
(rethrowing `CancellationException`) so an Error produces a terminal failure
ack (`worker_error:<SimpleName>`) and a failure result instead of a silent
process death or retry loop, and a cancelled or timed-out worker (WorkManager's
~10-minute limit) persists a durable terminal ack (`worker_cancelled`) that the
next worker start flushes. That ack is bounded, names the last active
window/type (`worker_cancelled;last=Type@start..end`) and carries the completed
windows, read range and receipts persisted so far (status `partial` when any
receipt exists, `failed` otherwise) — never record contents.
*Evidence:* `Hc2EngineTest.denseThirtyOneDayHeartRateWindowIsReadStoredAndSentInBoundedMemory`,
`Hc2EngineTest.interruptedStreamedPagePersistCleansPartialPagesAndRereadsWindow`,
`Hc2EngineTest.incompletePersistedPageScanIsNeverReplayedAsComplete`,
`Hc2EngineTest.unreadableTypeIsReportedFailedWhileOtherTypesComplete`,
`RemoteSyncTest.datedWindowWithStopStateFailureStaysUnfinishedAndResumedClaimDoesNotSucceed`,
`RemoteSyncDispatchTest.datedRequestWithUnreadableTypeAcksTerminalFailureNamingType`,
`RemoteSyncDispatchTest.workerCancellationPersistsTerminalRemoteAck`,
`RemoteSyncDispatchTest.workerCancellationWithProgressPersistsPartialAckNamingLastActiveAndWindows`,
`RemoteSyncDispatchTest.resumedWorkerContinuesFromCheckpointAfterCancellation`,
`RemoteSyncDispatchTest.workerErrorPersistsTerminalRemoteAckWithoutRetryLoop`.

## 7. Outbound nutrition export

**C13. Outbound nutrition export is opt-in, resumable and echo-safe.** The
bridge writes ContextKernel-owned nutrition records to Health Connect only when
the export switch is enabled (off by default); while off the export pass makes
no export network call and no Health Connect write, and inbound sync is
unchanged. When enabled the pass runs inside the same serialized worker right
after inbound hc/2 sync under its own error boundary, so export failures, a
rate limit or a refused `WRITE_NUTRITION` permission never fail, delay or alter
inbound sync or its remote ack. Fetched pending items are persisted in Room
before any Health Connect write or receipt; `present` items map exactly
(`contextkernel:<entry id>` client id, `clientRecordVersion`, manual-entry
metadata, `+00:00` offsets, slot meal type, known energy/macros only — unknown
macros are omitted, never zero); `absent` items delete by client record id.
Per-item outcomes are persisted before receipts are sent; receipts are at most
100 items and queue rows are removed only after a 200 response; stops, 429s and
crashes resume from the queue without doubles or gaps and retries are bounded.
Inbound hc/2 nutrition reads skip the bridge's own exported records (client id
prefix or own package data origin) and own deleted record ids are filtered from
the hc/2 delete upload path.
*Evidence:* `ExportSyncTest.disabledMakesNoNetworkOrProviderOrStoreCalls`,
`ExportSyncTest.permissionRefusalDoesNothingAndReportsPermissionMissing`,
`ExportSyncTest.persistHappensBeforeWriteAndReceiptOnlyAfterOutcomePersist`,
`ExportSyncTest.writePresentMapsExactFieldsAndUnknownMacrosAreOmittedNeverZero`,
`ExportSyncTest.replaceBumpsVersionAndSameVersionIdenticalRecordIsNotRewritten`,
`ExportSyncTest.deleteUsesClientRecordIdAndReportsNoHcRecordId`,
`ExportSyncTest.receiptStatesCoverWrittenDeletedRejectedRetryAndRetryResumes`,
`ExportSyncTest.receiptFailureKeepsQueueAndNextRunResendsWithoutRewriting`,
`ExportSyncTest.fetchRateLimitStopsPassAndKeepsPersistedRows`,
`ExportSyncTest.fetchAuthAndPermissionFailuresStopWithoutRetryLoop`,
`ExportSyncTest.paginationFollowsCursorAndBatchesReceiptsAtMost100`,
`ExportSyncTest.repeatedCursorAndPageBoundStopTheFetchLoop`,
`ExportSyncTest.crashAfterPersistResumesWithoutDoublesAndGap`,
`ExportSyncTest.crashBetweenHealthConnectWriteAndOutcomePersistDedupesWithoutDoubles`,
`ExportSyncTest.providerRateLimitStopsPassAndKeepsRemainingRowsQueued`,
`ExportSyncTest.retryAttemptsAreBoundedAndEndRejected`,
`ExportSyncTest.providerErrorsAreClassifiedAsTypedSafeOutcomesWithoutMessages`,
`ExportSyncTest.transientProviderErrorsAreRetryReceiptsNotRejectedAndKeepTheRow`,
`ExportSyncTest.validationRejectionAndPermissionStopKeepTheirOutcomes`,
`ExportSyncTest.consecutiveRateLimitedRunsNeverConsumeAttemptsOrBecomeRejected`,
`ExportSyncTest.ownNutritionRecordsAreSkippedOnInboundRead`,
`Hc2EngineTest.ownExportedNutritionDeletionIsFilteredFromHc2DeleteUpload`,
`Hc2EngineTest.ownOnlyNutritionDeletionsAdvanceCursorWithoutUploadingDeletes`,
`Hc2EngineTest.ownedFilterFailureFailsClosedAndKeepsChangesPlace`,
`ExportWorkerTest.exportOffByDefaultMakesNoExportCallsAndInboundAckSucceeds`,
`ExportWorkerTest.exportFailureNeverFailsInboundSyncOrRemoteAck`,
`ExportWorkerTest.refusedWriteNutritionPermissionLeavesInboundSyncAndAckWorking`,
`ExportWorkerTest.exportRunsAfterInboundWritesAndReceiptsAndStatusHasNoFoodNames`,
`ExportWorkerTest.remoteAndIllegalStateProviderFailuresStayRetryInRoomWithoutRejectedReceipt`,
`ExportWorkerTest.roomBackedExportResumesAfterCrashRateLimitAndTransientRetryThenWrites`,
`Hc2MigrationTest.upgradesV3ToV4AdditivelyKeepingHc2ExportAndLegacyRows`,
`ContractInvariantsTest.exportOutboundIsOptInHeaderBoundAndEchoSafe`.

## 8. Android activity collection

**C14. Android activity collection is opt-in, privacy-filtered and independent of health sync.**
Activity history collection is off by default (owner consent) and while off
makes no UsageEvents/UsageStats read, no network call and no spool write;
turning the switch off stops collection and uploads while preserving
already-spooled durable batches. It additionally requires Android **Usage
Access** and a dedicated device-activity producer credential stored separately
from the hc/2 key; the app declares no AccessibilityService and requests no
Accessibility access, and reads no content, title, text, URL, notification or
note field — only UsageEvents type/timestamp/package/class (nine mapped phone
event types, all others ignored) and completed `queryUsageStats` aggregates.
Invalid app/component values are dropped/omitted against the server regexes,
and an on-device exclusion list filters packages before counting, spooling or
storage. Wire models and serialized JSON match `device.activity/1` (canonical
deterministic JSON, UTC RFC3339 `...Z`, deterministic `twin` for identical
events, no client `key`, ≤2000 events/≤128 coverage/≤2000 totals/≤1 MiB
body/≤2048-byte event/≤1024-byte total, completed-period totals only). The
manifest declares `android.permission.PACKAGE_USAGE_STATS` (lint-ignored
protected permission) so the owner can grant Usage Access; it declares no
AccessibilityService and no notification-listener or content permissions.
Windows are fixed UTC-aligned six-hour intervals with a 48-hour overlap and a
bounded first-run lookback (at most 31 days); aggregate totals are requested
for completed buckets including the extended retention lookbacks (weekly
~4 weeks, monthly ~6 months, previous calendar year), bounded per period and
never in progress. Locked, denied and expired periods are never reported as
`complete`/0: permission missing is `denied` (count 0), locked/unreadable or a
totals-read failure is `unavailable` (count 0; the production source returns
null for a provider aggregate failure — exception, null result or
out-of-range aggregate — distinct from a genuinely empty result), zero events
with non-zero aggregate usage in any overlapping completed total bucket (daily, weekly,
monthly or yearly) is `expired` (count 0), a truncated read is `partial`, and
`complete`/0 requires a successful read with no usage. `denied`,
`unavailable` and `partial` windows never advance the cursor; `complete` and
`expired` windows (a successful read whose events Android already pruned) are
cursor-eligible once every batch the run spooled is acknowledged with HTTP 200
`stored`/`replay`. Every batch body is persisted in Room before the first send
and replayed verbatim with the same `batch_id`. HTTP 200 `batch_status:
suppressed` is terminal: the batch is dropped, its coverage windows are
recorded in a durable fence so they are never re-read or resent under a new
batch id, and the cursor does not advance for that run. `409 batch_id_conflict`/
`device_identity_conflict` and `400`/`413`/`422` drop that batch without
advancing the cursor; `503 device_activity_disabled`, `429`, `5xx`, `404`/`405`
(route not proxied yet), `409 storage_conflict` and network errors keep the
spool with bounded retries (5 attempts); an exhausted batch becomes `stalled`,
which pauses collection while visible in Settings, retries automatically after
a 24-hour cooldown with its attempts reset, and can be reset to pending
immediately by the explicit owner UI action (`Retry Stalled Batches`), which
also enqueues an immediate one-time run, without data loss; `401`/`403` stop
the run without a retry loop while keeping the
spool. A separate six-hour periodic worker (`ActivityCollect`, unique name,
`UPDATE` policy so reboot/upgrade keeps one job, network + battery-not-low
constraints, exponential backoff) owns collection and upload; it shares no
mutex, unique work name or code path with `HealthConnectDailyWorker`, and
health sync, remote sync and export behave identically whether activity
collection is off, enabled, failing or stalled.
*Evidence:* `ActivityContractTest.phoneBatchSerializesCanonicallyWithContractShapeAndNoSensitiveKeys`,
`ActivityContractTest.identicalEventsGetDeterministicTwinsAndOrdering`,
`ActivityContractTest.appAndComponentAreNormalizedAndInvalidValuesAreDropped`,
`ActivityContractTest.eventTypeMappingCoversNinePhoneTypesAndIgnoresEverythingElse`,
`ActivityContractTest.batchBuildingSplitsUnderEventCoverageTotalAndBodyLimits`,
`ActivityContractTest.totalsOnlyCompletedBucketsWithinServerBounds`,
`ActivityContractTest.coverageValidationDropsUnreadableNonZeroAndOversizedWindows`,
`ActivityContractTest.timestampsAndWindowAlignmentAreDeterministicUtc`,
`ActivityContractTest.responseClassificationCoversContractStatuses`,
`ActivityContractTest.wireSourceUsesOnlyAllowedPropertyNamesAndNoSensitiveFieldsOrAccessibilityApis`,
`ActivityContractTest.totalsBucketsCoverAndroidAggregateRetentionWithCompletedBucketsOnly`,
`ActivityCollectorTest.offByDefaultMakesNoProviderReadNetworkOrDbWrite`,
`ActivityCollectorTest.permissionDeniedReportsDeniedZeroWindowsAndNeverAdvancesCursor`,
`ActivityCollectorTest.lockedDeviceReportsUnavailableZeroWindowsAndNeverAdvancesCursor`,
`ActivityCollectorTest.providerReadFailureIsUnavailableNotCompleteZeroAndBlocksCursorAdvance`,
`ActivityCollectorTest.totalsReadFailureMarksWindowsUnavailableAndDoesNotAdvanceCursor`,
`ActivityCollectorTest.zeroEventsWithNonZeroAggregateUsageIsExpiredAndCompleteZeroOnlyWhenUnused`,
`ActivityCollectorTest.expiredIsDetectedFromWeeklyAndMonthlyTotalsWithoutDailyAggregates`,
`ActivityCollectorTest.firstRunPreservesEventsAndDailyWeeklyMonthlyYearlyCompletedTotalsSeparately`,
`ActivityCollectorTest.overlapReReadsFortyEightHoursAndCursorAdvancesOnlyAfterAck`,
`ActivityCollectorTest.durableSpoolReplayUsesIdenticalBatchIdAndBodyAfterCrash`,
`ActivityCollectorTest.serviceUnavailableKeepsSpoolAndRetriesSameBatchOnNextRun`,
`ActivityCollectorTest.boundedRetriesEndStalledAndStalledSpoolPausesCollection`,
`ActivityCollectorTest.stalledBatchRecoversAfterCooldownAndServerBecomesAvailable`,
`ActivityCollectorTest.ownerRetryMovesStalledBatchBackToPendingAndReplaysSameBody`,
`ActivityCollectorTest.authFailureStopsRunWithoutRetryLoopAndKeepsSpool`,
`ActivityCollectorTest.ackPerEntryStatusesDuplicateConflictRefusedAndReplayAreAcknowledged`,
`ActivityCollectorTest.suppressedIsTerminalDroppedFencesWindowsNeverResentAndDoesNotAdvanceCursor`,
`ActivityCollectorTest.batchIdConflictDropsThatBatchWithoutAdvancingCursorThenRecovers`,
`ActivityCollectorTest.permanentBadBatchDropsWithoutAdvancingCursorAndIsNotResent`,
`ActivityCollectorTest.excludedPackagesAreFilteredBeforeCountingSpoolingAndStorage`,
`ActivityCollectorTest.chunkedRunAdvancesCursorOnlyWhenEveryBatchIsAcknowledged`,
`ActivityWorkerTest.offByDefaultMakesNoProviderReadNetworkOrDbWrite`,
`ActivityWorkerTest.enabledWithoutDedicatedKeyStopsBeforeProviderOrNetworkAndHealthKeyStaysSeparate`,
`ActivityWorkerTest.workerRunsCollectorAndStatusLineHasCountsOnlyNeverAppNames`,
`ActivityWorkerTest.failingActivityWorkerLeavesHealthSyncAndRemoteAckUntouched`,
`ActivityWorkerTest.retryStalledResetsBatchesAndEnqueuesImmediateOneTimeRun`,
`ActivityMigrationTest.upgradesV4ToV5AdditivelyKeepingEveryExistingRow`,
`ScheduleMigrationTest.activityScheduleIsSeparateSixHourUniqueJobAndKeepsOneAcrossRebootUpgrade`,
`ContractInvariantsTest.activityCollectionIsOptInPrivacyFilteredAndIndependentOfHealthSync`.

## 9. Weekly exported-meal readback comparison

**C15. Weekly own-record readback comparison is opt-in, read-only and honest about incompleteness.** Once outbound export is enabled the bridge reads back only its own `NutritionRecord`s (client id prefix `contextkernel:` or this app's package data origin) for the last 30 inclusive UTC days and reports IDs, versions and calories per UTC day to `POST /api/hc-export/comparison` at most once per 7 days. The weekly gate is persisted (`comparison_last_at` in the shared preferences; additive, no Room migration) and a run within 7 days makes no provider read and no comparison network call; while export is off there is no readback or comparison network call. The pass runs in the same serialized worker after inbound hc/2 sync and the export pass under its own error boundary, so a readback/report failure, rate limit, missing `READ_NUTRITION` permission or network error never fails, delays or alters inbound sync, its remote ack or the export pass, and the attempt timestamp is persisted before the read so retries are bounded to the next weekly window. Provider reads page with `pageToken`, pace calls and never write, update or delete Health Connect records. A missing permission, partial/failed/cancelled read, repeated page token or page-bound stop is reported as `complete: false` at report and affected-day level with the records actually read — never converted to zero/absent — and ContextKernel creates missing findings only where both levels are complete. The report body carries `range_start`, `range_end`, `complete` and days with `day`, `complete`, `count`, calorie sum (null when incomplete or any record calories unknown, never zero) and `records` (`client_record_id`, optional `hc_record_id`, positive `version`, optional finite non-negative `calories_kcal`), respects the server bounds (≤62 days, ≤200 records/day, ≤2000 records total, ≤1,000,000 bytes) by flagging/truncating incomplete instead of sending an invalid body, and uses the same `401`/`403`/`429`/`5xx`/network classification as the export endpoints. The readback also rebuilds `hc2_exported_record` from records present in Health Connect (client id, Health Connect id, version, `writtenAt`) without writing any Health Connect record: rows for records not seen are kept, existing content-hash/written-at for the same Health Connect id are preserved, a record without a provider id is keyed by client id so the own-deletion filter still recognises it, the rebuild is idempotent, and a matching rebuilt version prevents a duplicate export write after reinstall. Settings shows last export, waiting, failed, write/read permission state and last comparison time with complete/incomplete, derived from local state; no food names, meal titles, record bodies or credentials appear in logs, status lines, receipts, comparison bodies or error strings.
*Evidence:* `ComparisonTest.ownRecordsFilterExcludesForeignClientIdsAndForeignPackageOrigins`,
`ComparisonTest.providerPagingDetectsRepeatedTokenPartialFailureAndMissingPermission`,
`ComparisonTest.completeReadBuildsReportMatchingServerContract`,
`ComparisonTest.incompleteReadIsReportedAsIncompleteNeverZero`,
`ComparisonTest.permissionMissingReportsIncompleteAndNeverCallsProviderRead`,
`ComparisonTest.providerExceptionIsIsolatedAndReportedIncomplete`,
`ComparisonTest.reportBoundsCapOversizedDayAndTotalAndMarkIncomplete`,
`ComparisonTest.invalidOwnIdsOrVersionsMarkTheAffectedDayIncompleteInsteadOfInvalidBody`,
`ComparisonTest.transportClassificationMirrorsExportAndFailureStopsWithoutRetryLoop`,
`ComparisonTest.weeklyGateAndStatusLinesArePersistedCountsOnly`,
`ComparisonTest.reinstallRebuildsIndexWithoutHealthConnectWritesAndPreservesDedupe`,
`ComparisonWorkerTest.weeklyComparisonRunsAfterInboundAndExportOnceThenSkipsWithinSevenDays`,
`ComparisonWorkerTest.comparisonOffWhenExportDisabledMakesNoProviderReadOrNetwork`,
`ComparisonWorkerTest.comparisonPermissionReadAndNetworkFailuresNeverAlterInboundOrExport`,
`ComparisonWorkerTest.settingsStatusShowsLastExportWaitingFailedPermissionsAndComparisonWithoutFoodNames`,
`ContractInvariantsTest.weeklyComparisonIsReadOnlyOptInAndHonestAboutIncompleteReads`.

## Not part of this contract

Release notes and one-time acceptance criteria for specific versions (for
example the 4.0.0 hc/2 rollout, the 4.0.1 epoch derivation fix, the 4.0.2 paged
reader/pacing fixes), setup steps, and current test counts are recorded in
`HC2_SYNC.md` and `RELEASE_AND_RECOVERY.md`. They describe a point in time,
not an enduring invariant.
