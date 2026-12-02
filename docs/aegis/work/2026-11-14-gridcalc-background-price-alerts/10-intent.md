# Task Intent — GridCalc background price alerts

Status: retired on 2026-11-20 by direct user request. The following intent is historical only and no longer authorizes notification implementation.

## TaskIntentDraft
- Retired outcome: remove the per-symbol price-alert behavior and all of its notification, scheduling, permission, persistence, and keep-alive paths.
- Scope: approved Kotlin/XML app files plus user-authorized metadata-only updates to `components.json`/`current-batch.json`, including shared `switch_track` reference reconciliation, and an R-22 consumer-description-only update listing `dbl_btn`, existing `mkt_sup_skip`, and new `price_alert_switch`. No `shots_manifest.json`, official golden/actual rewrite, no new drawable, no new quote provider/client, no saved-close fallback, no boot/force-stop guarantee, and no MktPanel code change.
- Retirement evidence: source closure review, negative reference scan, remaining unit tests, and Debug APK compilation; live preference/job/channel cleanup is intentionally outside this code-retirement record.
- Retirement stop state: `done` for code retirement after source and build verification; persistent preference/job/channel cleanup requires a separate scoped migration decision.

## BaselineReadSetHint / BaselineUsageDraft
- Parent plan: `docs/aegis/plans/2026-11-14-gridcalc-background-price-alerts.md` (approved behavior, file scope, service boundary, no-baseline-update boundary).
- Code read set: `app/src/main/java/cn/gridcalc/gridcalc/MktData.kt` (Nasdaq LiveQuote, MktCache/MktSave, Eastmoney HG00Y fetchMetals); `MktPanel.kt` (non-Nasdaq successful-leg meaning); `MainActivity.kt` (five-minute Activity-bound autoPull, calculator Po and stepThr); `app/src/main/AndroidManifest.xml` and `app/src/main/res/layout/page_calc.xml` (current permission/target/layout state).
- Base/branch at continuation: `1f9fc2b` on `publish`; worktree already had unrelated support-line edits and one unrelated untracked artifact. Preserve them; no staging/commit is authorized.
- User authorized metadata-only changes to `components.json` and `current-batch.json`, plus only the R-22 platform-Switch consumer wording in `41_`; keep fixture/baseline status unchanged. No official `shots_manifest.json`, golden, or actual reference rewrite is authorized. Pixel comparison remains blocked.
- Hindsight search/list endpoint is unavailable (`127.0.0.1:9077` refused; diagnostics show no API token configured), so the existing initiative page could not be located/updated. No duplicate page was created and no Hindsight passage was used as authority; the approved plan and this work record capture the user's latest choices.

## ImpactStatementDraft
Add one foreground-service owner for serialized alert polling and one SharedPreferences owner for per-symbol rules, edge/generation state, and a coalesced latest pending event. Reuse MktData as the only quote owner; preserve MainActivity's existing foreground pull and all existing support-line behavior. Android 13+ permission is requested only from the user-enabled calculator switch.
