# STABILITY — gates, consents, and what remains

## Consents (`droidvault_consent_prefs`)

The two RESTORE-side consents default **ON** so a fresh install restores a
migration faithfully out of the box (`InstallerPolicy.kt`); the INSTALL-side
consent and the pre-restore backup default **OFF**. The backend still fails
closed if the env prefix is omitted.

| Key | Default | Effect when ON | Backend gate |
|---|---|---|---|
| `allow_fast_install` | OFF | verifier-disable + Play-source spoof + dexopt assume-verified | Rust engine `ALLOW_VERIFIER_DISABLE` in `--install-apps`/`--restore` |
| `allow_ssaid_restore` | ON | Android ID cloning via `settings_ssaid.xml` | Rust SSAID writer requires `ALLOW_SSAID=1`; Kotlin strips comp 5 |
| `allow_perm_restore` | ON | silent `grant`/`appops set` restore | Rust permission writer requires `ALLOW_PERM=1`; Kotlin strips comp 3 |
| `pre_restore_backup` | OFF | back up the live state before restoring over it | off = restore reads the vault's existing archive |

Kotlin passes `InstallerPolicy.shellEnv(ctx)` as env prefix to every
`--backup/--restore/--install-apps` invocation. UI must expose three explicit
switches calling `MainViewModel.setFastInstallAllowed/setSsaidRestoreAllowed/setPermRestoreAllowed`.

## Platform kill on SMS role handoff (verified on-device 2026-09-08)
- Returning the default-SMS role revokes our role-granted permissions and the
  system kills our process (`Killing ...: permissions revoked`) — even in the
  foreground. Only the Messages restore path takes the SMS role, hence only it
  "closes".
- Mitigations: `closeForSmsHandoff` finishes the task first (kill lands
  invisibly); the handoff is ONE atomic root invocation
  (`DeviceManager.releaseSmsRoleTo`, survives our death); `pending_sms_restore`
  pref + `healPendingSmsHandoff()` on launch completes/verifies via
  `Settings.Secure` (Telephony API throws without READ_SMS after the kill).
  Verified: stuck-as-default → cold start → default restored, flag cleared.

## P0 done
- `ShellQuote` everywhere, `dd` allowlist, manifest narrowed, SHA-256 backend, bounded parallelism, cancellable `ShellEngine`.
- Staging rule (learned on-device): anything `install-write` (UID 1000) must read is **755/711 dirs + 644 files**. 700/600 staging = "Unable to open file" = silent failed installs. Private-only data (targets, caches) stays 600/700.
- Phase A: `DeviceManager` quoting + perm allowlist, installer zip-slip guard + `while read` loops + quote-escaping, guarded `rm -rf`, `SETPERM`/`CHANID` pkg validation (sync, tracked).

## Phase B done
- Dead deps removed: `graphics-path`, `ksp`/`serialization` plugin aliases. `icons-extended` KEPT — compiler-verified: most `Icons.Default.*` used (Storage, Palette, SystemUpdate, DeleteSweep, …) resolve from the extended artifact in this BOM. Coil 2.7.0 kept intentionally (see below).
- `versionCode`: static bump per release, verified against the engine version gate in `BackendInstaller`. Releases are built by GitHub Actions on a `v*` tag — see [SETUP.md](SETUP.md).

## Split in progress
- `FlashOps` created — a validated facade over `FlashManager` and the shell.
- Preferences: `AppPrefs` (`utils/AppPrefs.kt`) is now the repository for the shared settings files (`droidvault_prefs`: vault path, state-offer marker; `droidvault_transfer_prefs`: split choice). Every cross-class reader/writer of `base_path` and the state markers goes through it. Deliberate remainders: `SettingsManager.migrateFolder`/`autoDetectFolder` (receive the prefs handle as a parameter from onboarding), `LegacyMigration` (one-shot upgrade code), and the view-state keys only `MainViewModel` reads (theme, accent, last tab). Domain stores (`AutomationStore`, `BackupFolderStore`, `VaultVerdictStore`, …) own their own files and stay repositories for their slices.

## Pre-restore backup (invariant 80, merged 2026-12-30)
- Opt-in (Settings → `AppState.preRestoreBackup`): a live backup of each app is
  taken immediately BEFORE its restore, so a failed or unwanted restore can
  never destroy the only good copy. Wired through `PreRestoreBackup` model,
  `InstallerPolicy`, `MigratorManager` (`RunOutcome` + part-size helpers) and
  the device-data restore plumbing in `MainViewModel`.
- Scheduled runs tell the truth too: `AutomationRunner` records CANCELLED /
  FAILED when the engine never started, instead of marking the plan as success.

## Vault folder portability (2026-12-31)
- A backup folder is the single portable name every reader/writer resolves via
  `AppInfo.vaultFolder` / `VaultFolders.folderFor`; `ShellQuote.safeLabel`
  strips/replaces storage- and Windows-invalid characters, control chars,
  trailing dots/spaces, and reserved DOS device names, and caps names at 255
  UTF-8 bytes (128 UTF-16 units). Two apps that collide case-insensitively get a
  deterministic `<base> (<package>)` folder rather than sharing an archive.
- Startup migration (and the pass after a vault import) renames non-portable
  and case-collision folders one single-line shell call at a time, never over an
  occupied destination. Pending moves persist across a kill; index repair follows
  the disk and moves read-back markers with the paths. A folder with both source and destination present is
  replanned, never overwritten. Legacy colon-named folders remain restorable.
- The engine target protocol carries the display label in an optional 11th
  field, separate from the folder (legacy 10-field lines use label=folder), so
  restores show the app's real name even for a disambiguated folder. Folder
  validation rejects empty/`.`/`..`/separators/control chars/>512 bytes.

## Known gaps (accepted)
- Backups are stored **unencrypted** on disk (SHA-256 sidecars are integrity, not confidentiality). Decision 2026-09-12: passphrase-based at-rest encryption (engine-side AEAD) is deferred — revisit if backups start leaving the device routinely. If added later: engine-side ChaCha20-Poly1305 with an RFC-vector-verified KDF, passphrase held only for the run, and a documented no-recovery story.

## Release checklist
- [ ] Tests pass: `sh gradlew testDebugUnitTest --no-configuration-cache -Pdroidvault.skipRustEngine=true` and `cd engine && cargo test --offline && cargo fmt --check && cargo clippy --offline --all-targets -- -D warnings`
- [ ] Bump `versionCode` in `app/build.gradle.kts` on every release (backend engine version gate in `BackendInstaller` compares it).
- [ ] Coil2 (`io.coil-kt:coil-compose:2.7.0`) kept intentionally; Coil3 migration (`io.coil-kt.coil3:coil-compose:3.6.x`, `coil.compose` -> `coil3.compose`) is a separate UI-regression task.
- [x] `libsu 6.0.0` — pinned to the tag's commit SHA (`8c3e80ffe466b89ff875471e542d77e6a1b480c5`) in `gradle/libs.versions.toml` instead of the floating tag name; JitPack resolves it identically. Remaining step for a hardened release: enable Gradle dependency verification (`gradle/verification-metadata.xml`).

## Recent verified state (2026-12-31; 4.1.0 published 2027-01-01)
- Engine crate versioned `1.0.0`; `cargo test --offline` **146 passed, 0 failed**;
  `cargo fmt --check` clean; `cargo clippy --offline --all-targets -- -D warnings` clean.
- Kotlin suite: **1,002 `@Test`s across 95 XML suites (87 test files), 0 failed / 0 errors /
  0 skipped** with `--rerun-tasks -Pdroidvault.skipRustEngine=true`; 112 main
  Kotlin files, 87 test files, 17 Rust files; `compileDebugKotlin` + `assembleDebug` green.
- Release **4.1.0 (600002)** published 2027-01-01 from tag `v4.1.0` (`b9831c9`),
  strictly above the published 4.0.1 (600001); release notes at
  `.github/release-notes/v4.1.0.md` match the published release body. Release
  workflow run `53117416469` succeeded (build job 5m35s, run 5m38s) and published
  `arm64-v8a-release.apk` (25,380,133 bytes) and `armeabi-v7a-release.apk`
  (25,119,935 bytes) after signing and ABI checks.
- On-device (POCO F6, HyperOS, KernelSU, `d663af57`, debug build): installed and
  launched; after forcing a Device Info repack, `--verify-apps` returned
  `OK:7 CORRUPT:0` in 808 ms; a full `FOR RESTORE TESTING` restore (7 apps,
  ~700 MB) returned `ok=7 fail=0 skip=0` in 4 s with the restore journal cleared
  and ownership correct; deployed engine hash matched the bundled engine.
  The 4.1.0 release APK itself has not been driven on device (no device attached
  to this release session).
- See [DEVELOPMENT-LOG.md](DEVELOPMENT-LOG.md) for the full record.
