# GridCalc code efficiency optimization

Status: active

## Goal and acceptance

Improve the Kotlin/XML Android app's structure, energy efficiency, comment quality, and memory behavior without changing visible behavior, market-data semantics, persistence keys, UI geometry, refresh cadence, or lifecycle contracts. Acceptance requires focused and full JVM tests, Debug APK assembly, whitespace validation, artifact-size comparison, and emulator checks for favorites, market pages, calculation, settings, export, and A/H name behavior.

## Baseline and constraints

- Scope: gridcalc-native only; preserve all existing worktree changes and historical Aegis documents.
- TDD route: off / skipped; the user did not request strict test-first TDD. Add focused regression tests before or alongside behavior-preserving refactors.
- Canonical owners that must remain unchanged: MktData.acquire for the K-line market-data main path, independent FX/live-quote/step-target paths, FavDist.shown for displayed favorites state, SupSkip for skip state, and existing SharedPreferences keys/schemas.
- Do not change network providers, TTLs, cache keys, refresh intervals, UI copy/layout geometry, or Android permissions.

## Change necessity and architecture boundary

A docs-only cleanup cannot meet the requested memory/energy goals. The minimum code changes are limited to dead internal symbols, one cache snapshot adapter, one duplicate fetch-key owner, and a bounded in-memory cache. These are behavior-preserving internal changes with no public API, schema, migration, or distribution-surface change.

## Ordered tasks

1. Establish baseline: run focused/full tests, Debug build, git diff check, APK size/DEX/resources summary, and source scans for dead symbols and retired comments.
2. Remove only proven dead FavDist.hasValue code and compress misleading historical comments in FavDist.kt, FavPanel.kt, MktView.kt, and MktPanel.kt; retain comments that document live contracts.
3. Add a behavior-preserving MktCache snapshot consumer helper where callers currently split get and atOf; preserve values, age, TTL, fallback, and source-label behavior.
4. Make MktData.fetchKeyOf the sole gold/silver transport-key owner; remove the duplicate private mapping only after targeted cache/save/leg tests pass.
5. Bound FavDist in-memory cache with an access-order limit aligned to its existing persistent cap; preserve key format, TTL, invalidation, lastOk, and failure behavior. Add a JVM assertion for the bound.
6. Replace per-symbol unbounded refresh threads with a four-worker expiring executor; preserve stagger, MktData.acquire, generation guards, hidden-page drops, and UI callbacks.
7. Close P1 lifecycle/cache gaps: make non-network favorites derivation use readOnly only, cancel delayed and queued work on hide, make MktCache truly access-order, and share in-flight keys between normal/forced loads and derivations to prevent stale late writes.
8. Rebuild and validate the actual Gradle cache APK, install it on emulator-5554, and exercise favorites, A/H market identity, calculation, settings, export, and cold-start name persistence.

Higher-risk optimizations remain deferred from this plan: Recycler/View reuse, profile caching, and coroutine/thread-model changes beyond the bounded worker. Release R8/resource shrinking is an explicit measured slice: minimal keep rules are in app/proguard-rules.pro, dynamic attrs are retained, artifact size is compared, and release emulator rollback criteria are required.

## Verification

- :app:testDebugUnitTest focused tests for FavDist, MktCache/fetch keys, MktProfile, SupSkip, and A/H names; then full :app:testDebugUnitTest.
- :app:assembleDebug --rerun-tasks, git diff --check, actual cache APK metadata and size.
- Source scan confirms no live notification/alert code and no remaining references to removed dead symbols.
- Emulator runtime checks compare favorites order/labels, market source/name, chart/support display, calculation output, settings, export, and cold restart against the pre-edit behavior.
- Stop if a change alters a data value, cache key/TTL, request count/order, UI geometry/copy, persistence schema, or lifecycle callback acceptance.

## Retirement

Historical docs/aegis plans, old APKs, screenshots, and generated build outputs remain evidence and are not treated as active code or deleted by this optimization.
