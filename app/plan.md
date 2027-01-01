## Android Bridge APK Plan

Historical planning document, superseded by `README.md` and `CONTRACT.md`. The legacy
`/v1/ingest/daily` upload path, `IngestApi` and Samsung Health code were removed in 4.0.6;
the bridge uploads only hc/2.

The original v1 design text (Samsung Health SDK, `SamsungHealthRepository`,
`DailyIngestRequest`, the daily `/v1/ingest/shealth/daily` upload, `BuildConfig.API_KEY` and
Retrofit) is obsolete and is not kept here; find it in the repository history
(`git log -- app/plan.md`). Current architecture and permanent invariants are in `README.md`,
`CONTRACT.md` and `HC2_SYNC.md`.

