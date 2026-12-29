# Working on HealthConnectBridge

Android companion client that reads Health Connect and uploads hc/2 sync data to the
ContextKernel ingest service. Public repo; package `com.example.watchdogbridge`.

## Delivery workflow

All engineering work follows the shared DevLoop 1.0 workflow in the private
`Skragus/devloop` repository (`docs/agents/WORKFLOW.md`): pick up an exact `T-<n>`
ticket from ContextKernel Work in a dedicated session, use an isolated worktree and
`Work-Ref: T-<n>` commits, open/verify the PR with a review receipt, head-pinned squash
merge, release only on explicit version/release intent, verify the published asset, and
record evidence on the ticket. Ticket creation or assignment never dispatches anything;
never push `main`, force-push, or edit the live checkout as a workflow.

## Local rules

- Contract invariants and their permanent regression tests are in `CONTRACT.md`;
  changing a clause/test is an intentional documented decision reviewed in the same PR.
- Android release signing secrets are only decoded on `v*` tag pushes; PR and main runs
  execute unit tests only (`testProdDebugUnitTest`). Never add production signing
  material to ordinary PR checks or commit keystores/local.properties.
- Signing identity and app identity must be preserved: same `applicationId`, higher
  `versionCode`, same certificate. Tags must equal `v<versionName>`.
- hc/2 client state lives in Room and must be replay-exact; provider reads must page
  (`pageToken` on every page), pace calls and retry quota errors. See the existing
  `RELEASE_AND_RECOVERY.md`, `HISTORICAL_SYNC.md` and `MACRODROID_WATCHDOG_SETUP.md`
  for release mechanics and device binding (epoch derives from preserved `device_id`).
- Checks: `sh scripts/check.sh` (unit tests) matching the `build` job's unit-test step of
  the `Android build and signed release` workflow.
- Signed release: bump `versionCode`/`versionName` only on release intent, merge with the
  human-readable release notes in the merge commit message, then tag the exact merged
  SHA `v<versionName>` and verify the GitHub Release assets and `update.json`.
