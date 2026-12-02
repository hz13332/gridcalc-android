# Evidence Bundle — policy and MktData slices

Status: archived and retired on 2026-11-20; the notification feature and its implementation slices are no longer part of the app.

## Task 1 — policy and edge-state persistence seam
- Files: `app/src/main/java/cn/gridcalc/gridcalc/PriceAlertPolicy.kt`, `app/src/test/java/cn/gridcalc/gridcalc/PriceAlertPolicyTest.kt`.
- Behavior: inclusive `Po±Po×s` band; fresh finite outside→inside emits once; fresh outside rearms; invalid/stale/missing quotes preserve edge; changed rules reset; `currentInside`/`initialInside` allow state handoff.
- Reviews: independent spec review and code-quality review reported no findings in this narrow slice. Store/process persistence is not proven by the policy-only tests.
- Focused tests: the coordinator's fresh filtered run also included `PriceAlertPolicyTest`; a separate implementer run reported `BUILD SUCCESSFUL` for the policy test. Both wrappers lingered after Gradle success and were stopped; their final wrapper exit codes were not observed.

## Task 2 — fresh quote snapshot/source gating
- Files: `app/src/main/java/cn/gridcalc/gridcalc/MktData.kt`, `app/src/test/java/cn/gridcalc/gridcalc/AlertPriceSnapshotTest.kt`.
- Behavior: Nasdaq requires a fresh realtime `LiveQuote`, a positive finite price, a timestamp no more than 300,000 ms old, and a quote not older than the historical batch. Non-Nasdaq uses a successful fresh in-memory/source result, including HG00Y/Eastmoney, and the alert path does not read `MktSave.saved`.
- Concurrency: `MktCache.getSnapshot` captures the value and creation timestamp from one synchronized cache entry; alert evaluation uses that pair. Existing MktPanel `get()+atOf()` sequences remain unchanged and are outside the approved alert-source scope; do not describe this as a global MktCache concurrency repair.
- Tests: offline gates cover realtime/stale/invalid/batch-age Nasdaq quotes, inclusive 5-minute boundary, HG00Y three-bar source fixture, empty/failed/invalid market legs, source-read-before-validation-clock ordering, and cache snapshot stability across replacement.
- Fresh focused command: `cmd.exe /d /s /c "gradlew.bat :app:testDebugUnitTest --rerun-tasks --tests cn.gridcalc.gridcalc.PriceAlertPolicyTest --tests cn.gridcalc.gridcalc.AlertPriceSnapshotTest"`.
- Result: Gradle printed `BUILD SUCCESSFUL in 1m46s` and `28 actionable tasks: 28 executed`; the wrapper remained running after success and was stopped. Final wrapper exit code was not observed. `git diff --check` returned exit 0 for tracked changes; the new test files are untracked and were compiled by the forced Gradle run.
- Reviews: latest spec and code-quality reviews found no blocking issue in this slice. Residual: the source helper is tested through its ordering seam and validators; live network/cache orchestration was verified by source inspection, not a live quote integration test.

## Not yet covered by this evidence bundle
- The former Store/service/permission/UI/AVD work is superseded by retirement. This record is historical evidence only; it is not a pending implementation checklist.
- `adb devices -l` did not settle within 30 seconds and was stopped; this is not evidence that an emulator is unavailable.
- Pixel/golden comparison remains blocked by the existing fixture contract; no official baseline, golden, or `shots_manifest.json` was modified.
