# Unified Android prototype integration

Baseline: PR #16 (stacked on #1–10). This is a local validation prototype, not a production release.

## Integration gates
- [ ] Compare QA PRs #22–25 for overlapping changes; integrate compatible changes on this branch, not main.
- [ ] Run offline pack compiler, integrity checks, search regression tests and benchmarks.
- [ ] Keep worker drafts #11–15 and #17–21 excluded from public safety content until qualified review, provenance and licensing checks.
- [ ] Run `gradle :app:testDebugUnitTest :app:assembleDebug` with Java 17, SDK 36 and Gradle 8.13.
- [ ] Record exact commit, build result and APK checksum.
- [ ] Huawei P30: clean install, airplane-mode launch, five tabs, guide search and illustration rendering, local household plan, pantry add/edit/delete, camera permission denial and barcode scanning, process restart and data persistence.
- [ ] Review design against repository Impeccable and Emil skills before UI changes; check accessibility and reduced motion.
- [ ] Record failures and retest. No production merge, publication, subscriptions or live alerts.

## Next feature after baseline validation
Audit existing pantry against agreed continuous scanning, expiry, quantity and storage-location requirements; then implement missing local household/plan integration. Cloud family sharing requires separate security and privacy design.
