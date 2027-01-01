# Release, signing and recovery procedures

The production package is `com.example.watchdogbridge`. Android upgrades in
place only when the new APK has a higher `versionCode` and the **same signing
certificate** as the installed app. Never uninstall the app or clear its data to
work around a signature problem: that destroys the persisted `device_id`, Room
sync acknowledgements and preferences.

## Signing material

- Keystore file (local, mode 600):
  `~/.config/healthconnectbridge/signing/healthconnectbridge-release.keystore`
- Certificate: `CN=Android Debug, O=Android, C=US`
  - SHA-256: `9ce556dcb4be44470da0f5f6399c1d858e8ba1d4b4c690158efb381ef1471575`
  - Alias: `androiddebugkey`
  - Store/key password: stored in 1Password; see the 1Password items
    `HealthConnectBridge Android signing keystore` and
    `HealthConnectBridge signing credentials` in the `Hermes` vault.
- GitHub Actions secrets in `Skragus/HealthConnectBridge`:
  `ANDROID_KEYSTORE_BASE64`, `ANDROID_KEYSTORE_PASSWORD`,
  `ANDROID_KEY_ALIAS`, `ANDROID_KEY_PASSWORD`.
- The keystore and passwords are **never** committed to Git. The workflow
  decodes `ANDROID_KEYSTORE_BASE64` to an ephemeral runner file.
- Backup copies also exist in the vault's 1Password document and in the
  original Windows SSD archive on the external `VENOM` drive.

If the keystore is ever lost, do **not** uninstall the installed app. A newly
generated key cannot update it. Recovery options are:
1. restore the keystore from 1Password (`Hermes` vault) or the VENOM backup;
2. verify its certificate fingerprint against the installed APK
   (`apksigner verify --print-certs <installed.apk>` must show the same
   SHA-256);
3. only if the key is truly unrecoverable, treat it as a new application
   identity and plan an explicit, user-approved data migration — never a silent
   uninstall.

## Cutting a signed release

1. Bump `version.properties` (`versionCode` increments by 1; `versionName`
   follows the release tag, e.g. `4`, `3.0.1`).
2. Commit with release notes in the commit body (the workflow uses the commit
   message as the GitHub Release body, shown in the app).
3. Tag `v<versionName>` and push the tag to GitHub. The
   `Android build and signed release` workflow runs unit tests, builds the
   signed prod APK, verifies the signer SHA-256 and package ID, generates
   `update.json` (`versionCode`, `versionName`, `packageName`, `apk`,
   `sha256`), and creates the GitHub Release with:
   - `healthconnectbridge.apk`
   - `healthconnectbridge-<versionName>.apk`
   - `healthconnectbridge.apk.sha256`
   - `update.json`
4. Verify the release from a clean checkout:
   ```
   gh release view v<versionName> --repo Skragus/HealthConnectBridge
   gh release download v<versionName> --repo Skragus/HealthConnectBridge -p update.json -D /tmp/check
   ```
5. The phone finds the release automatically on launch/every 12 hours, or via
   **Settings → App Updates → Check for Updates**. It downloads, verifies
   checksum + package + signer + newer versionCode, then opens Android's
   native installer confirmation.

For a local signed build (USB recovery path only):

```
export JAVA_HOME=$HOME/.local/share/jdk17
export ANDROID_HOME=$HOME/Android/Sdk
./gradlew --no-daemon testProdDebugUnitTest assembleProdRelease
# confirm signer:
$ANDROID_HOME/build-tools/36.0.0/apksigner verify --print-certs \
  app/build/outputs/apk/prod/release/app-prod-release.apk
adb install -r app/build/outputs/apk/prod/release/app-prod-release.apk  # in-place only
```

Never use `adb install` on a package with a different signature; never run
`pm clear` or uninstall unless the owner explicitly approves losing app data.

## Recovery / rollback

- **App data:** an in-place `adb install -r` preserves `watchdog_bridge_prefs`
  (`device_id`, preserved legacy-unused `api_key`, `lookback_days`, hc/2 keys),
  the Room database (`watchdog_bridge_db`) and files. Keep the pre-upgrade data
  copy if a device is debuggable (the historical debug-signed install allowed
  `run-as` backup).
- **Broken release:** publish a higher `versionCode` with the fix (the app
  only installs newer versions). Do not attempt a downgrade install; Android
  rejects it. If a bad release must be stopped, mark the GitHub Release as
  not-latest / delete the release assets, then publish a fixed release.
- **Update checker failure:** verify
  `https://api.github.com/repos/Skragus/HealthConnectBridge/releases/latest`
  is reachable and has `update.json` + `healthconnectbridge.apk`; check the app
  log tag `UpdateCheck`; verify the manifest `packageName` is
  `com.example.watchdogbridge`.
- **ContextKernel ingestion:** the bridge uploads only hc/2
  (`POST https://kernel.skragus.me/v2/ingest/health-connect`) with the stored
  hc/2 credential; the legacy `/v1/ingest/daily` upload path was retired. Verify
  CK health at `https://kernel.skragus.me/health`, check
  `contextkernel-api`/`contextkernel-ingest` logs, and confirm the hc/2 staging
  tables receive rows with the existing `device_id` and epoch.
- **hc/2 sync credential (4.0.0+):** stored only in app preferences under
  `api_key_v2` (masked Settings field, never logged or committed). Issue it in
  ContextKernel `INGEST_SOURCE_CREDENTIALS` with the same producer id
  (`watchdogbridge`), the phone's `device_ids`, `epoch` = `store-<device_id>`,
  `types` and domains `sleep`, `steps`, `weight`, `nutrition`,
  `health_connect_raw`. A blank credential stops sync with a missing-hc/2-key
  report; the legacy `api_key` preference is preserved for upgrade compatibility
  but unused.
- **Keystore restore:** copy the 1Password document back to `~/.config/healthconnectbridge/signing/healthconnectbridge-release.keystore`
  (chmod 600), confirm the SHA-256 certificate fingerprint, and keep the same
  GitHub secrets (`ANDROID_KEYSTORE_BASE64` is base64 of that file).
