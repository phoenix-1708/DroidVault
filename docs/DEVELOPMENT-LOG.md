# Development Log — state of the project and everything done in the recent audit/polish sessions

> **Audience:** agents and developers picking this project up. This log records
> *what was done, why, and what was verified* — not just what the code is.
> For the architecture itself, start with `README.md` and
> [`STABILITY.md`](STABILITY.md); for the automation subsystem,
> [`AUTOMATION.md`](AUTOMATION.md).

**Snapshot:** release `4.1.0` (600002) published on 2027-01-01 from tag
`v4.1.0` (`b9831c9`) by the GitHub Actions Release workflow, run `53117416469`
(succeeded: build job 5m35s, workflow run 5m38s), with code baseline `bd12139` on `master`; Rust engine
crate versioned `1.0.0`. Published releases: 4.0.0 (600000), 4.0.1 (600001)
and 4.1.0 (600002).

---

## 1. Current verified state

| Check | Result |
|---|---|
| `cd engine && cargo test --offline` | **146 passed, 0 failed** (17 Rust modules, ~10.6k lines) |
| Rust formatting / lints | `cargo fmt --check` clean; `cargo clippy --offline --all-targets -- -D warnings` clean |
| Kotlin unit tests (`app/src/test`) | **1,002 passed, 0 failed / 0 errors / 0 skipped** via `sh gradlew testDebugUnitTest --no-configuration-cache --rerun-tasks -Pdroidvault.skipRustEngine=true` (87 test files; 95 XML suites; 112 main Kotlin files, ~53.8k lines) |
| `sh gradlew compileDebugKotlin` / `assembleDebug` | **BUILD SUCCESSFUL** (offline, `--no-configuration-cache`) |
| On-device (2026-12-31) | Debug APK installed and launched on **Xiaomi POCO F6 (HyperOS, KernelSU, Android 17/API 37, `d663af57`)**; forced Device Info repack then `--verify-apps` **OK:7 CORRUPT:0** in 808 ms; full `FOR RESTORE TESTING` run (7 apps, ~700 MB) **ok=7 fail=0 skip=0** in 4 s, restore journal cleared and ownership correct; deployed engine hash matched bundled (`56b01bc65c5412b43bc4313df92b7c89`) |
| `ConventionGuardTest` invariants | intact; strict guards made structural (not count-pinned) and mutation-checked |
| Release workflow `v4.1.0` | **success** (run `53117416469`, build job 5m35s / run 5m38s): Kotlin + Rust tests, split release APKs signed and ABI-checked, artifacts uploaded, GitHub Release published with notes from `.github/release-notes/v4.1.0.md` (tag `v4.1.0` on commit `b9831c9`) |

The 2026-12-30 device pass on the same reference device also verified the debug build's launch, root grant, onboarding, dashboard, migrator and pre-restore backup switch (off and on paths), with 0 crashes in the crash buffer. Counts before this pass were 947 Kotlin + 136 Rust; the 2026-12-31 portability/speed additions brought them to 1,002 + 146.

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

### 2.9 Post-4.0.1 correctness and build fixes (`1f29091`–`a49d7b8`)

Landed between the 4.0.1 tag and the portability/speed pass:

- **CI + local test docs (`1f29091`)** — `.github/workflows/ci.yml` runs Rust
  tests/formatting and Kotlin `testDebugUnitTest` with the Rust tasks excluded;
  SETUP documents `--no-configuration-cache` and the task exclusions.
- **MMS restore/backup honesty (`5456427`, `5ba7489`, `108f2ea`)** — restore
  counts failed headers/parts/attachments/addresses, reads the store back with
  the same signature as dedupe, stages the signature only after the header lands,
  treats a failed signature query as unverified (not empty), and reports backup
  failures through `onItemFailure`. Content `--bind` values go through one
  backslash/colon escaping helper (`SmsViaRoot.cliEscape`).
- **Wi-Fi fail-closed cleanup (`96510bb`)** — removed the dead open-network
  restore arm (`classify_key_mgmt` has no `Some(open)`; empty mask is
  OWNER_ABUNDONED and skipped) and pinned `encode(0) -> None`.
- **Targets file + diagnostics (`3914cf5`)** — staging replaces the live targets
  file via rename without `rm -f`; device failures that had only reached logcat
  (contacts import, SMS/MMS read+restore, RCS backup, call-log dedupe) now write
  diagnostics lines.
- **Transfer safety (`0ef82b3`)** — export/import take `RunCoordinator` unless
  `gateHeld`; a failed split warning returns the good single archive as
  `Result.Exported`; `Merge.REPLACE` replaces device files and reports failures;
  KEEP import counts already-present bytes for progress.
- **Guards structural, not count-pinned (`d2076cf`)** — STABILITY consent
  defaults corrected; duplicate sidecar helper removed; count-pinned guards
  rewritten as property checks and mutation-checked.
- **Portable Rust build / Kotlin-only option (`06a36c1`)** — NDK prebuilt path
  derives from host OS; `-Pdroidvault.skipRustEngine=true` skips cross-compile
  and uses the present engine libraries.
- **State extraction (`1f2db03`)** — `ThemePreferences`, `TabSelection` and
  `HomeShortcuts` extracted from `MainViewModel` without changing public API.
- **Contacts restore (`105ce48`)** — quoted-printable soft wraps unfolded,
  valid hex decoded, pure `ContactVCard` helper, existing name+phone pairs
  skipped, `written` counted only after batch success; repeat restores idempotent.
- **Trash sidecars (`5e34d2b`)** — `.sha256` sidecars travel with quarantined
  single-file archives and return on undo; `deleteArchivedFolders` refreshes the
  trash card immediately; guards mutation-checked, including a real-span guard.
- **Space probes (`5a16d25`, `037175d`)** — export free space walks to the
  nearest existing ancestor (`VaultTransferManager.freeSpaceKb`, null when
  unknown); a failed `df` (`-1`) passes the scheduled-run space gate instead of
  being read as 0 KB.
- **Device health detail (`016d691`)** — the healthy check names only the rows
  the engine actually reported, so a deleted Folders archive is not promised.
- **UI/UX truthfulness (`a49d7b8`)** — expanded device/export rows no longer
  overlap; import progress/size/labels/errors and installer headings/durations
  report the real work; settings titles, navigation wording and plurals fixed.

### 2.10 Vault portability, allocation and speed pass (`2484f63`)

**Portable folder names and allocation (`VaultFolders.kt`, `ShellQuote.kt`).**
`ShellQuote.safeLabel` now produces names safe to copy through Android storage,
MTP, FAT32 and Windows: it replaces path separators and `: * ? < >` with `_`/`-`,
removes pipe, quote, dollar, backtick and apostrophe characters, strips control
characters, trims leading dots and trailing dots/spaces, prefixes reserved DOS
device names with `_`, rejects dot-only results, caps to 255 UTF-8 bytes / 128
UTF-16 units on code-point boundaries, and leaves already-portable names
byte-identical. A
single `VaultFolders.Allocator` per area (`Apps/User`, `Apps/System`) assigns
each app a folder before the parallel app-list fetch: an app keeps any folder it
already owns (preferring the current label's portable match), a free portable
name is used unchanged, and collisions (same label, same sanitised result,
case-only) get deterministic `<base> (<package>)` names with ` 2`, ` 3` suffixes,
sorted by package name so results are stable. `AppInfo.vaultFolder` carries the
resolved folder through every reader/writer/availability probe/restore target;
`AppDetailLoader` falls back to `safeLabel` only for entries built before
resolution.

**Migration, pending moves and index repair (`VaultExtensionMigration.kt`).**
Startup (and after import) renames non-portable folders and case-collision
losers, one single-line shell call per folder, never overwriting an occupied
destination. Pending moves persist in prefs before any rename; a move is kept
only when exactly one of source/destination exists, both-present means the
destination is occupied and the move is replanned rather than applied, and
confirmation comes from the vault's own state (destination present, source
gone) rather than exit status. Index repair asks which entry paths name missing
folders whose resolved/portable name exists on disk, so stale entries from
earlier launches are fixed; rewritten index is copied through the root shell,
size-verified, and read-back markers travel with the paths. Legacy
colon-named folders stay restorable until migration completes.

**Target protocol and display labels (`engine/src/targets.rs`,
`MigratorManager.kt`).** The pipe-delimited target's 11th optional field carries
the display label separately from the folder. The engine uses the folder for
`Apps/<area>/<folder>`, label for progress/`Meta.txt`/installer output, and a
legacy 10-field line falls back to `label = folder`. `valid_folder_name` rejects
empty, `.`, `..`, `/`, `\`, `|`, control chars and >512 bytes while accepting
legacy colon names for restore.

**Engine performance (preserving safety).** `archive::PIPELINE_POLL` drops from
1 s to 25 ms, paired with `command::CancelWatch`: the cancel flag is read every
poll while the expensive `pidof` owner check is spent at most once per second
(first check included). `JOURNAL_LOCK` serialises bundle journal updates so
concurrent packs cannot drop a registered child. SSAID XML is decoded once per
engine run and cached, invalidated on failed write; restore reads an app's UID
with `fs::metadata` instead of `stat -c %u`; system `SysPath` is derived from the
partition APK path before falling back to `dumpsys`; clippy-driven cleanups.
`archive_valid` stays after `pack_files`. Remaining per-app spawns
(`get_permissions` dumpsys/appops, `stat -c %C`, `tree_kb`, `du -sk`) are
recorded as the next target.

**Verification (2026-12-31, debug build, reference POCO F6 `d663af57`).**
Kotlin suite: 1,002 tests, 0 failed/errors/skipped; Rust: 146 tests. Device:
bundled/deployed engine hashes matched (`56b01bc65c5412b43bc4313df92b7c89`), app
installed/launched; forced repack of Device Info followed by `--verify-apps`
returned `OK:7 CORRUPT:0` in 808 ms; full `FOR RESTORE TESTING` restore of 7
apps (~700 MB) returned `ok=7 fail=0 skip=0` in 4 s, restore journal cleared and
ownership correct. This was a debug build, not the release APK.

### 2.11 Documentation and local-only records (2026-12-31)

Tracked docs (`README.md`, `docs/STABILITY.md`, `docs/AUTOMATION.md`,
`docs/SETUP.md`, `docs/DEVELOPMENT-LOG.md`) updated to current counts, 4.0.1
release and post-4.0.1 work, `.vault` archive names, portable folder rules,
engine protocol and performance changes, and test commands. Local-only
`AGENTS.md`/`AUDIT.md` (gitignored) got the 2026-12-31 verification entry,
extended invariant 79, new invariant 82, refreshed source map, AUDIT findings
§2.120–§2.128 and §3 resolution log. No code changed in this docs commit.

### 2.12 Release 4.1.0 (600002) — 2027-01-01

The next incremental release after 4.0.1: `versionName 4.1.0`, `versionCode
600002` (strictly above the published 4.0.1 / 600001). Release notes live at
`.github/release-notes/v4.1.0.md`, the file the release workflow publishes
verbatim.

What is in the release, for a user coming from 4.0.1:

- **Pre-restore backup** (Settings → "Back up before restoring", off by
  default) captures a live backup of the selected apps or device data before a
  restore; a failed or cancelled app capture stops the restore, while a failed
  device item is named and the older archive is used (§2.116, invariant 80).
- **Portable, collision-free vault folders** with safe migration and separate
  display labels (§2.115, §2.120–§2.122, invariant 79).
- **Speed pass**: 25 ms archive polling with a one-second owner check, journal
  locking, one SSAID decode per run, direct UID metadata, and partition-derived
  system `SysPath` (§2.123–§2.126, invariant 82).
- **Correctness/UI fixes**: Contacts quoted-printable parsing and idempotence,
  MMS restore verification and backup failure reporting, Wi-Fi classifier
  cleanup (fail-closed contract pinned), transfer gate/replace/progress fixes,
  export free-space measurement, trash sidecar travel and refresh, accurate UI
  copy and rows, onboarding permission re-ask, vault-move gate acquisition, and
  scheduled-run CANCELLED/FAILED verdicts.

Verification before tagging: Kotlin **1,002 tests, 0 failed/errors/skipped**
(`sh gradlew testDebugUnitTest --no-configuration-cache --rerun-tasks
-Pdroidvault.skipRustEngine=true`); Rust **146 passed, 0 failed** plus
`cargo fmt --check` and `cargo clippy --offline --all-targets -- -D warnings`
clean; `sh gradlew assembleDebug --no-configuration-cache` green. The release
APKs are built, checked and published by the `Release` workflow on the `v4.1.0`
tag.

Published 2027-01-01 09:15:31Z: [release v4.1.0](https://github.com/phoenix-1708/DroidVault/releases/tag/v4.1.0),
workflow run [53117416469](https://github.com/phoenix-1708/DroidVault/actions/runs/53117416469)
succeeded (build job 5m35s; run 5m38s). Assets: `arm64-v8a-release.apk` (25,380,133 bytes) and
`armeabi-v7a-release.apk` (25,119,935 bytes), release body matches
`.github/release-notes/v4.1.0.md`. The release APK has not been driven on the
reference device (no adb device was attached during this release session); the
2026-12-31 debug-build verification remains the device evidence.

---

## 3. Environment notes for agents working here

- **The environment used for this pass has network and a full Rust toolchain.**
  Use `cargo test --offline` when cache-only is desired; `cargo fmt --check` and
  `cargo clippy --offline --all-targets -- -D warnings` both run cleanly now.
  Kotlin unit tests run offline from the Gradle cache — the old claim that
  junit 4.13.2 was missing is stale.
- **Kotlin test command that actually executes:**
  `sh gradlew testDebugUnitTest --no-configuration-cache --rerun-tasks -Pdroidvault.skipRustEngine=true`.
  `--rerun-tasks` is required because incremental tasks can report success while
  a source file is broken. Read test XMLs under
  `app/build/test-results/testDebugUnitTest/` for counts; do not trust a cached
  green task.
- **Use `sh gradlew`**, never `./gradlew` (wrapper is not executable in-repo).
- **Android SDK/NDK and adb are available** in the full-privilege environment;
  the reference device is POCO F6 `d663af57` (Android 17/API 37, KernelSU, root
  shell `su -c '...'`, vault `/storage/emulated/0/DroidVault`). Use only
  `TEST LABEL` apps and `FOR BACKUP TESTING` / `FOR RESTORE TESTING` configs.
- Gradle 9.7 config cache misbehaves in this environment — pass
  `--no-configuration-cache`, and delete `.gradle/configuration-cache/` if
  warning paths point at an old directory.
- The worktree pattern: development happens in agent worktrees branched from
  `master`; the user's own checkout is elsewhere and must not be touched.
- Device UI: dump the current screen before tapping; dumps do not report
  Compose enabled state; inspect frames with `tools/capture.sh`.

## 4. Remaining backlog (deliberately deferred, with reasons)

| Item | Status | Why |
|---|---|---|
| Backup **encryption** (engine-side AEAD, ChaCha20-Poly1305) | Deferred | Decision 2026-09-12 in STABILITY.md — revisit if backups start leaving the device routinely. |
| **Retention / rotation** ("keep last N") | Deferred | The engine overwrites each app folder in place, so scheduled runs don't accumulate per-run copies (see AUTOMATION.md "Determinism rules"). |
| Preferences repository **split** | In progress | `AppPrefs` covers shared keys; deliberate remainders listed in STABILITY.md. |
| Coil 2 → 3 migration | Deferred | Separate UI-regression task (STABILITY checklist). |
| Gradle dependency verification (`verification-metadata.xml`) | Open | Last step for a hardened release beyond libsu SHA pinning. |
| Motion plan **phase 4** (shared-element transitions, count-ups, extra pull-to-refresh) | Parked | Optional polish; phases 1–3 shipped. |
| Remaining per-app engine spawns (`get_permissions` dumpsys/appops, `stat -c %C`, `tree_kb`, `du -sk`) | Open | Measured as the next fixed-cost target after the 2026-12-31 speed pass; `archive_valid` remains after `pack_files` by design. |
| Release-APK verification of the post-4.0.1 portability/speed work | Open | Verified on the debug build only; the release build has not been run on device for these changes. |
| Multi-device field testing | Open | Everything is verified on exactly one device. |