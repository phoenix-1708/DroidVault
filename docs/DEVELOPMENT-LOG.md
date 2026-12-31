# Development Log — state of the project and everything done in the recent audit/polish sessions

> **Audience:** agents and developers picking this project up. This log records
> *what was done, why, and what was verified* — not just what the code is.
> For the architecture itself, start with `README.md` and
> [`STABILITY.md`](STABILITY.md); for the automation subsystem,
> [`AUTOMATION.md`](AUTOMATION.md).

**Snapshot:** `master` @ `57d022a` (pushed to
`github.com/phoenix-1708/DroidVault`), `versionName 4.0.1`,
`versionCode 600001`, Rust engine crate versioned `1.0.0`.

---

## 1. Current verified state

| Check | Result |
|---|---|
| `cd engine && cargo test --offline` | **136 passed, 0 failed** |
| Kotlin unit tests (`app/src/test`) | **947 `@Test` annotations** present; *not runnable in the offline sandbox* (junit 4.13.2 missing from the Gradle cache — pre-existing environment limitation, not a code problem) |
| `sh gradlew compileDebugKotlin` / `assembleDebug` | **BUILD SUCCESSFUL** (offline; bypass the Gradle config cache — pre-existing Gradle 9.7 cc issue in this environment) |
| On-device | `app-arm64-v8a-debug.apk` installed via `adb install -r` on a **Xiaomi POCO F6 (HyperOS, KernelSU root, arm64)**; app launched, root granted, onboarding/dashboard/migrator screens asserted via `uiautomator dump`; crash buffer empty; process alive after interaction |
| `ConventionGuardTest` invariants | intact (run-gate `tryAcquire`/`release` pairing; no `withRun` in `TransferService`) |

---

## 2. What was done, chronologically

### 2.1 Full-codebase audit (read-only)

Whole codebase traced end to end: startup chain (`DroidVaultApp` →
`MainActivity` → engine install/ABI check → onboarding wizard), 5-tab pager
(Home/Flash/Migrate/Tools/Automation), the run pipeline
(`MainViewModel` → `RunCoordinator` process-wide gate → `ShellEngine` (libsu)
→ Rust engine line protocol `ACTION:` / `PROGRESS|` / `GLOBAL_DONE` /
`ERROR`), all 17 engine modules, WorkManager scheduling, SMS-role handback,
transfer export/import, and every settings key. Findings that shaped later
work: no haptics anywhere, 9 UI files with zero animation, unkeyed lazy lists,
unanimated progress values, duplicate imports, README test-count drift,
engine crate never version-bumped.

### 2.2 UX / motion audit and phased plan

Plan (phases 1–3 shipped in `d3d50f4`; phase 4 deliberately parked):

1. **Foundation** — `DvHaptics` wrapper (`ui/theme/DvHaptics.kt`), press-scale
   spring on `DvButton`, animated `DvEmptyState` entrances, reduced-motion
   awareness.
2. **Per-screen motion** — `MigratorScreen`, `DeviceDataUi`,
   `TransferExportsUi`, `TransferImportScreen`, `TrashUi`,
   `VerificationDialog`, `AppInstallerUI`, `AccentPickerScreen`.
3. **Global** — theme/accent crossfades, `animateFloatAsState` on progress
   values, keyed placements.
4. **Optional polish (NOT done)** — shared-element tab transitions, dashboard
   stat count-ups, pull-to-refresh beyond Migrate.

### 2.3 UI/UX bug audit and fixes (in `d3d50f4`)

- **`MainViewModel.migrateFolder` race**: it checked `RunCoordinator.isBusy`
  then proceeded — a scheduled run could grab the gate between check and `mv`,
  moving the vault out from under a streaming engine. Now it *acquires* the
  gate (`tryAcquire("vault:move")`) and releases in `finally`; refusal toasts
  the current holder.
- **Onboarding permission re-ask**: `AnimatedContent` keyed by step disposed
  step 1, so Back→Forward re-raised SMS/call-log prompts. Now guarded by a
  saveable `permissionsRequested` flag (`requestInitialPermissionsOnce`).
- **Duplicate imports** removed (`DashboardScreen`, `AutomateScreen`,
  `MigratorScreen`).
- **Unkeyed `items()`** in `FlashScreen` (3 sites) now keyed.

### 2.4 Polish commit `d3d50f4`

Motion system + the fixes above, plus: `AppPrefs` helper grown (repository for
shared settings keys — see STABILITY "Split in progress"), engine crate bumped
`0.1.0 → 1.0.0`, libsu pinned to its tag's commit SHA in
`gradle/libs.versions.toml`, README corrected.

### 2.5 Merge of the pre-restore-backup feature (`57d022a`)

The main checkout had an in-progress feature (invariant 80); merged 3-way
against base `3853205` with **zero conflicts**, both sides verified intact:

- **`models/PreRestoreBackup.kt` (new, 225 lines)** — opt-in *live* backup
  taken immediately before a restore, so a failed restore never destroys the
  only good copy. Toggled in Settings (`AppState.preRestoreBackup`), wired
  through `InstallerPolicy`, `MigratorManager` (`RunOutcome` + part-size
  helpers), `MainViewModel` device-data restore plumbing.
- **`AutomationRunner` honesty fix** — scheduled runs record `CANCELLED` /
  `FAILED` when the engine never started, instead of marking the plan as
  success.
- **`ProgressModels.kt` (new) + `ProgressTracker`** and `DeviceManager`
  additions (180 lines).

### 2.6 Device verification and release

- `assembleDebug` → 72 MB APK (Rust engine `.so` packaged), incremental
  `adb install -r` (data preserved), UI asserted from hierarchy dumps (root
  granted, vault path, dashboard, 5 tabs, migrator list), crash buffer zero.
- `master` fast-forwarded `3853205 → 57d022a` and pushed to GitHub (no
  force-push; remote was a direct ancestor). The user's main checkout was not
  touched.

### 2.7 Docs sync for other agents (`e508b8a` + this entry)

- Tracked docs (`README.md`, `docs/STABILITY.md`, `docs/AUTOMATION.md`,
  `docs/SETUP.md`, `CREDITS.md`, `Privacy.md`) updated to current state; this
  log created (commit `e508b8a`).
- **Local-only docs also updated** (they are gitignored in the user's main
  checkout at `/home/hari/Storage/andorracode/DroidVault` and cannot be pushed
  from here — the user's checkout holds them):
  - **`AGENTS.md`**: new "Verified 2026-12-30" intro entry; the stale "No Git
    metadata" note replaced with the current git reality (worktree pattern,
    remote, gitignored local docs); **invariant 81** added (a vault mutation
    ACQUIRES the gate — the `migrateFolder` check-then-act race, AUDIT §2.117);
    source map refreshed (104 main / 82 test Kotlin files, 17 Rust modules,
    947 Kotlin `@Test`s) with the motion layer (`DvMotion`/`DvHaptics`/
    `DvTransitions`) and pre-restore-backup files added; doc list now includes
    this log.
  - **`AUDIT.md`**: findings **§2.117** (vault-move gate race), **§2.118**
    (onboarding permission re-ask), **§2.119** (motion audit: shipped phases
    1–3, parked phase 4); §1 open-findings row for the parked phase 4; §3
    resolution section "Unreleased — after 4.0.1 (2026-12-30)" summarising
    §2.116–§2.119 and the device verification.
- `master` (docs commit) pushed to GitHub again — see §2.8 below.

### 2.8 Final push

- The docs work (`e508b8a` plus this log update) was pushed to
  `github.com/phoenix-1708/DroidVault`; `master` fast-forwarded from `57d022a`,
  no force-push. Verify the exact tip with `git ls-remote origin master` —
  remote state is authoritative, not this file.

---

## 3. Environment notes for agents working here

- **Restricted sandboxes have no network.** Use `cargo test --offline`,
  `sh gradlew --offline …`. Kotlin unit tests fail to resolve junit offline —
  that is the environment, not the code. `assembleDebug` works from cache.
- **No rustfmt installed**; `cargo fmt --check` cannot run here.
- **Use `sh gradlew`**, never `./gradlew` (wrapper is not executable in-repo).
- **Android SDK/NDK and adb are available** in the full-privilege environment;
  a test device may be attached.
- Gradle 9.7 config cache misbehaves in this environment — bypass it, don't
  debug it.
- The worktree pattern: development happens in agent worktrees branched from
  `master`; the user's own checkout is elsewhere and must not be touched.

## 4. Remaining backlog (deliberately deferred, with reasons)

| Item | Status | Why |
|---|---|---|
| Backup **encryption** (engine-side AEAD, ChaCha20-Poly1305) | Deferred | Decision 2026-09-12 in STABILITY.md — revisit if backups start leaving the device routinely. |
| **Retention / rotation** ("keep last N") | Deferred | The engine overwrites each app folder in place, so scheduled runs don't accumulate per-run copies (see AUTOMATION.md "Determinism rules"). |
| Preferences repository **split** | In progress | `AppPrefs` covers shared keys; deliberate remainders listed in STABILITY.md. |
| Coil 2 → 3 migration | Deferred | Separate UI-regression task (STABILITY checklist). |
| Gradle dependency verification (`verification-metadata.xml`) | Open | Last step for a hardened release beyond libsu SHA pinning. |
| Motion plan **phase 4** (shared-element transitions, count-ups, extra pull-to-refresh) | Parked | Optional polish; phases 1–3 shipped. |
| Multi-device field testing | Open | Everything is verified on exactly one device. |