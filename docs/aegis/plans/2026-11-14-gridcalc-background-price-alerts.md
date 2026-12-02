# GridCalc 按品种步长阈值后台价格提醒

Status: retired on 2026-11-20 by direct user request. The notification runtime, scheduling, permissions, UI, persistence owner, tests, and alert-only quote adapter are being removed; calculation records and ordinary market-data ownership remain. This file is historical and is not a current contract.

## Goal and acceptance
Add a per-symbol, default-off alert tied to the calculator trigger price Po. For that symbol's daily step ratio s=stepThr, the inclusive alert band is [Po-Po*s, Po+Po*s]. A fresh realtime quote entering the band posts one Android notification; remaining inside does not repeat; exiting rearms it. A close, cached fallback, failed or stale quote never triggers or changes the armed state. If notifications become unavailable after enablement, retain at most the latest pending entry per symbol and retry when delivery becomes available; disablement or a rule-generation change invalidates that pending event. This coalescing choice was explicitly approved by the user to avoid stale notification bursts.

The alert runs in an Android foreground service after the user enables at least one symbol. Poll at the existing five-minute cadence, show an ongoing service notification, request POST_NOTIFICATIONS on Android 13+ when enabling, and stop the service when no symbol remains enabled. It must continue when the Activity is backgrounded or swiped away; v1 does not promise recovery after force-stop or device reboot.

## Architecture and change necessity
Decision: code-change. The existing MainActivity auto-pull is Activity-bound and stops in onPause, so it cannot satisfy the approved background requirement. The required new owner is one PriceAlertService for scheduling and notification delivery; it must reuse MktData as the only market-data owner. For HG00Y, the user-authorized Eastmoney realtime quote endpoint reuses MktData's existing HTTP helper and Eastmoney source family; no second client or alternate provider is added.

MktData owns per-symbol stepThr and all alert quote reads. For Nasdaq stock, snapshots require LiveQuote.realtime, a source trade timestamp <= 5 minutes old, and a quote not older than the historical batch. For HG00Y, use the existing Eastmoney stock/get quote endpoint through MktData's HTTP helper and EMID secid 101.HG00Y. Parse the current quote, require f57 identity=HG00Y, finite positive f43 under fltt=2 (already a decimal; f59 is not a scale), and numeric integral f86 Unix seconds (provider update/last-trade time) in [now-5m,now]. Missing, string, fractional, invalid, stale, or future timestamps return null; do not infer a timezone or use local request/cache time. Daily/weekly/monthly KLine date labels and MktCache insertion time are not quote times. Other non-Nasdaq symbols with no timestamped live source return null. Never fall back to MktSave.saved or historical closes.

PriceAlertPolicy owns only the pure band/edge rule. PriceAlertStore owns per-symbol enablement, persistent inside/outside state, generation fencing, and the bounded latest-pending notification event. The active rule captures Po and stepThr when enabled and is refreshed after a successful recalculation; if a new step is temporarily unavailable, refresh Po with the last valid stored step and apply the new step when its asynchronous result arrives, even when manual-N suppresses auto-calculation. A failed mutation of an active rule or explicit disable must not restore an enabled snapshot: atomically persist a disabled, outbox-cleared quarantine state and marker, with one bounded retry, before service reconciliation. If both the rule write and safe-state persistence fail, the in-process fence remains but process-death durability cannot be guaranteed; log this failure. No rule is activated with missing Po or stepThr.

## Proposed UI and source scope
Place a compact per-symbol switch labeled 接近触发价提醒 directly below the existing calculator input card. It is off by default; enabling requests notification permission, then starts or updates the service. If permission is denied, leave the rule disabled and explain why. The 48dp row is the actual touch target (tapping its non-switch area toggles the labeled Switch) without adding a second accessibility control. This is the only new visible control; reuse existing styling and assets.

Proposed in-scope paths:
- app/src/main/AndroidManifest.xml
- app/src/main/res/layout/page_calc.xml
- app/src/main/java/cn/gridcalc/gridcalc/MainActivity.kt
- app/src/main/java/cn/gridcalc/gridcalc/MktData.kt
- new app/src/main/java/cn/gridcalc/gridcalc/PriceAlertPolicy.kt
- new app/src/main/java/cn/gridcalc/gridcalc/PriceAlertStore.kt
- new app/src/main/java/cn/gridcalc/gridcalc/PriceAlertService.kt
- new app/src/test/java/cn/gridcalc/gridcalc/PriceAlertPolicyTest.kt, PriceAlertStoreTest.kt, PriceAlertServiceTest.kt and source-gating tests as needed
- app/src/main/res/drawable/ (read-only reuse of existing switch track/thumb assets; no drawable writes planned)
- D:/deepseek工作区/design/稿到应用一致性-方法包/toolchain/components/components.json (add the alert row/Switch trace and reconcile shared switch_track ref_sites/live_refs for dbl_btn, the existing mkt_sup_skip, the new price_alert_switch, and the shared MainActivity reference)
- D:/deepseek工作区/design/稿到应用一致性-方法包/current-batch.json (refresh app/layout identity metadata only after build; preserve fixture/baseline status)
- D:/deepseek工作区/design/稿到应用一致性-方法包/41_白名单与裁定记录.md (update only R-22's platform-Switch consumer description to list dbl_btn, existing mkt_sup_skip, and new price_alert_switch; no other ledger entries)

MktPanel.kt and notification UI drawables are not planned for edits unless the shared freshness contract proves a change necessary; any such write-scope change requires a plan update first. Do not edit shots_manifest.json, official goldens, or actual references. Preserve the earlier uncommitted support-line changes and unrelated untracked artifact.

## Existence check and architecture risk
- Existing owner: MainActivity autoPull runs every five minutes only while resumed; it cannot monitor after onPause.
- Existing quote owner: MktData.acquire / refreshLiveQuote; MktPanel is the current UI consumer of the live/close distinction. The HG00Y alert snapshot must be added at this owner using the Eastmoney realtime endpoint; MktPanel remains unchanged.
- New owner proof: an Android foreground service is required for background execution and a persistent notification; no WorkManager/AlarmManager/foreground service currently exists, and WorkManager's periodic minimum does not meet the approved five-minute cadence.
- Entropy control: one service, one per-symbol store, one pure policy; one MktData-owned Eastmoney realtime path for HG00Y; no duplicate quote owner, no Activity polling while the service owns alert checks, and no stale-close fallback.
- ArchitectureReviewRequired: true because the change adds a background owner, persistent alert state, runtime permission and user-visible recovery states.

## TaskStartSnapshot and baseline
- Repo branch: publish; HEAD: 1f9fc2b301a4dd1cde0c486fc9e1df1c290fd9de.
- Existing worktree changes: FavDist.kt, MktData.kt, MktView.kt, SupSkip.kt, MktProfileTest.kt and SupSkipTest.kt; these belong to the preceding support-line change and must be preserved. One unrelated untracked artifact is untouched.
- Android app: Kotlin/XML, minSdk 26, targetSdk 33, compileSdk 34; package cn.gridcalc.gridcalc.
- UI baseline: current-batch fixture is blocked; the user authorized metadata-only identity refresh, not baseline mutation. Pixel comparison remains blocked; runtime screenshots are preview only, never pixel-pass evidence.
- Aegis TDD mode is off; route is skipped for strict TDD, but focused unit tests are required.

## Tasks and verification
1. Scope gate complete: user approved the page_calc.xml switch below calc_grid_card, the listed App paths, metadata-only components.json/current-batch.json updates including shared switch_track reference reconciliation, and a narrowly scoped R-22 consumer-description update in 41_ listing all current platform Switch consumers. No drawable write or official baseline change is authorized.
2. Implement PriceAlertPolicy and PriceAlertStore; test valid/invalid Po and s, inclusive band edges, first-entry notification, no duplicate while inside, exit/re-entry, rule-change rearm, and stale/missing quote behavior.
3. Add MktData fresh-price snapshots; test Nasdaq source-time/batch guards and the Eastmoney HG00Y source path, while proving date-labeled non-Nasdaq KLines still fail closed.
4. Add the foreground service, notification channels/permission handling, five-minute serialized polling, and stop/recovery behavior; request runtime permission only from the user-enabled toggle.
5. Wire the per-symbol calculator toggle and rule refresh after successful calculation; verify saved state across Activity recreation/service restart.
6. Add the approved row/Switch trace to components.json and recalculate its shared switch_track refs across calc, market, and MainActivity; update only R-22's consumer description; refresh current-batch app/layout identity metadata after build; preserve fixture=blocked and do not modify shots_manifest/goldens/actual or other 41_ entries.
7. Run focused tests, full :app:testDebugUnitTest, :app:assembleDebug and git diff --check; install on gridcalc_412, verify default-off/permission flow/ongoing service/background operation and pending-event retry/coalescing, and test a fresh in-band quote or report why live data was unavailable.
8. Resolve independent review findings: date-labeled KLines cannot be treated as fresh; failed disable/config writes must persist a safe quarantined state; active Po refresh must survive delayed/missing stepThr and manual N; the 48dp row must be a real touch target.
9. Implement and test the user-authorized Eastmoney HG00Y realtime snapshot within MktData only. Verify f57 identity, f43 decimal formatting under fltt=2 (do not scale by f59), numeric f86 Unix-second validation, 5-minute/future guards, and null on strings/malformed/absent timestamps; do not use daily KLine, cache-observation time, saved close, a new provider/client, or MktPanel. Run focused/full tests/build and AVD verification if the endpoint is reachable; actual HG00Y payload remains a runtime check; no pixel/baseline mutation.

Pixel comparison is blocked by the existing fixture contract; do not edit official goldens or claim pixel-pass.