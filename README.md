<div align="center">

  <img src="app/src/main/res/mipmap-xxxhdpi/ic_launcher_round.webp" alt="Droid Vault" width="96"/>

  # ⚡ Droid Vault

  **Backup, restore and migrate a rooted Android phone — entirely offline.**

  <p>
    Apps <em>with their private data</em> · SMS &amp; calls · contacts · Wi-Fi ·
    partitions · scheduled automation
  </p>

  <p>
    <a href="#-whats-new-in-401">What's new</a> ·
    <a href="#-screenshots">Screenshots</a> ·
    <a href="#-features">Features</a> ·
    <a href="#-architecture">Architecture</a> ·
    <a href="#-building-from-source">Build it</a> ·
    <a href="#-disclaimer">Disclaimer</a>
  </p>

  <p>
    <a href="https://github.com/phoenix-1708/DroidVault/releases/latest">
      <img src="https://img.shields.io/github/v/release/phoenix-1708/DroidVault?label=Release&color=blue" alt="Latest release"/>
    </a>
    <img src="https://img.shields.io/badge/Android-10%2B-3DDC84?style=flat-square&logo=android&logoColor=white" alt="Android 10 and newer"/>
    <img src="https://img.shields.io/badge/root-required-ff5555?style=flat-square" alt="Root required"/>
    <img src="https://img.shields.io/badge/licence-GPL--3.0-8A2BE2?style=flat-square" alt="GPL-3.0"/>
    <img src="https://img.shields.io/badge/no-INTERNET%20permission-success?style=flat-square" alt="No internet permission"/>
  </p>

  <p><b>⚠️ Work in progress.</b> Tested on one device, by one person, on one ROM.</p>
</div>

<br>

Droid Vault backs up what a normal backup app cannot reach: **the private data
inside every app**, the telephony provider's records, and raw partitions. It
does that with a **Rust engine running as root**, a **Kotlin/Compose UI**, and a
single folder on your device that survives a ROM flash.

There is **no cloud account, no telemetry, and no `INTERNET` permission at all.**

---

## 🆕 What's new in 4.0.1

The full list is in the
[release notes](https://github.com/phoenix-1708/DroidVault/releases/tag/v4.0.1).
The short version — 4.0.1 plus the portability and speed work on `master`
since then:

- **Your backup folder can be copied off the phone and put back.** Folders
  named after apps with characters Windows and Android storage refuse — like
  `Tachiyomi: Mangakakalot` — are renamed safely on first launch (and after a
  vault import), without overwriting another app's folder, and the vault's
  verified markers move with them. New folders are portable, unique even when
  two apps share a label, and
  reused when an app's label changes.
- **Restoring messages is much faster.** It used to start a system command per
  message (104 seconds for 96 rows); the provider now writes a batch in-process,
  in about a quarter of a second for the same item. Backup and restore also
  spend less time polling process checks and repeating metadata lookups.
- **A slow run can be explained from its own log.** Every backup and restore
  records how long each app and each part took, so a slow run is diagnosed from
  what it recorded instead of guesswork.
- **A restore can no longer destroy your only copy.** With the opt-in
  *pre-restore backup* (Settings), a live backup of each app is taken right
  before its restore — a failed restore leaves the previous state recoverable.
- **The interface moves.** Press springs on every button, haptic ticks on key
  actions, crossfades when the theme or accent changes, animated empty states
  and progress values — with reduced motion respected.
- **The app is no longer blue.** A muted plum accent, warm greys instead of
  blue-tinted surfaces, and every filled action is a soft plate rather than a
  bright slab. The button that deletes wears the error colour, so the only
  saturated thing on a confirmation screen is the thing that destroys.
- **The colour is yours to choose.** Settings → Theme → Accent colour opens the
  whole Material palette — nineteen families, every shade of each, a hex field
  — plus three contrast steps. Rendered through Google's own tonal-palette
  engine, so every colour in it is legible.
- **A configuration can leave out an individual app**, even when a label covers
  it. Its dry run now shows what it *will* do, not the hundreds of apps it will
  not touch.
- **Restores tell the truth.** The run screen appears whenever a restore is
  live, a restored app goes back into the launcher as soon as its own data is
  back, and the check before a restore reads only the backups that run is about
  to touch — 1.6 seconds instead of 85.

---

## 📸 Screenshots

<div align="center">

| Home | Flash | Migrate |
|:---:|:---:|:---:|
| <a href="docs/images/home.png"><img src="docs/images/home.png" alt="Home — vault health, quick actions and backup location" width="245"/></a> | <a href="docs/images/flash.png"><img src="docs/images/flash.png" alt="Flash — auto flash wizard, batch install, partition backup and flash" width="245"/></a> | <a href="docs/images/migrate.png"><img src="docs/images/migrate.png" alt="Migrate — backup and restore for apps, device data and folders" width="245"/></a> |

| Tools | Auto |
|:---:|:---:|
| <a href="docs/images/tools.png"><img src="docs/images/tools.png" alt="Tools — debloat and systemize" width="245"/></a> | <a href="docs/images/auto.png"><img src="docs/images/auto.png" alt="Auto — labels, configurations, schedules and history" width="245"/></a> |

</div>

<br>

---

## 📑 Contents

| | | |
|:--|:--|:--|
| [What's new](#-whats-new-in-401) | [Tech stack](#-tech-stack) | [The vault](#-the-vault) |
| [Overview](#-overview) | [Architecture](#-architecture) | [Safety](#-safety) |
| [Screenshots](#-screenshots) | [Installation](#-installation) | [Contributing](#-contributing) |
| [Status](#-status) | [Building from source](#-building-from-source) | [Credits](#-credits) · [Disclaimer](#-disclaimer) |
| [Features](#-features) | | |

---

## 💡 Overview

Switching ROM usually means reinstalling everything, and most backup tools only
carry over APKs — leaving you to log back into every app and hope your messages
survived. Droid Vault takes the whole device instead.

**What it does differently**

- **Real app data.** Backups are per app *and* per component — the APK, its
  private `data/` directory, granted permissions, `Android/media` and OBB
  expansion files, and the Android ID. Pick exactly what each app contributes.
- **The telephony provider.** SMS/MMS, call logs and contacts are read from and
  written back to the real providers, so messages restore into the messaging app
  you actually use.
- **Single-flight by design.** Manual runs and scheduled runs share one
  process-wide gate, so a nightly job can never collide with what you just
  tapped.
- **Deleting is a rename.** Destructive operations quarantine into `.trash`
  first; only an explicit "erase for good" is irreversible.
- **Survives the flash.** The vault holds a mirror of the app's own APK and
  engine, so a clean-ROM reinstall can restore itself.

Started as a fork of [ROM Shifter](https://github.com/ShivamXD6/ROM-Shifter) by
[ShivamXD6](https://github.com/ShivamXD6), and developed substantially further —
see [Credits](#-credits).

---

## 🚧 Status

<details>
<summary><b>Read this before you trust it with your device</b></summary>

- **No stable release and no release cadence.** Every build is a preview.
- **The backup format may still change.** Keep your own copy of anything you
  care about.
- **Test coverage is one device** — a Xiaomi POCO F6 on HyperOS, `arm64-v8a`.
  `armeabi-v7a` is built and signed but has not been exercised on hardware.
- **Bugs are expected.** Field reports are the most valuable contribution:
  open an issue with what you did, what you expected, and what happened.

</details>

---

## ✨ Features

### ⚡ Flash

| Feature | Notes |
|---|---|
| **Auto Flash Wizard** | Flashes zip files in recovery |
| **Install Batch Apps** | Installs APK / split APK / XAPK / APKM in parallel |
| **Backup Partitions** | Extracts partition images to local storage |
| **Flash Partitions** | Writes images to a slot, from a backup or a custom `.img` |

> Partition writes touch raw hardware. A wrong image hard-bricks a device.

### 🔄 Migrate

| Feature | Notes |
|---|---|
| **Backup / Restore Apps** | Five components per app, selected independently |
| **Backup / Restore Device Data** | SMS & MMS, call logs, contacts, Wi-Fi, wallpaper, Bluetooth |
| **Backup / Restore Folders** | Any folder you nominate, including `Android/data` |
| **Dry-run preview** | What a configuration *will* do — the apps it covers, the device data it handles, the apps it leaves out |
| **Pre-restore backup** | Opt-in live backup taken immediately before a restore — a failed restore never destroys the only good copy |
| **Manage Backups** | Verify archives and delete them — into the trash first. App and device archives alike, each with its size, date and health |
| **Export / Import** | Move the whole vault to another phone as one file |

> App **caches** are not backed up. Apps rebuild their own.

### 🛠 Tools

- **Debloat / Restore Apps** — uninstall system apps, or bring them back
- **Systemize User Apps** — make a user app uninstall-proof, and back

### 🤖 Auto

Scheduled runs that execute **headlessly**, with the app closed.

- Named **configurations**: a selection of apps, device data, and a schedule
- Triggers: **once · daily · weekly · interval**
- **Labels** group apps so one rule covers many
- **Per-app exclusions** — a configuration can leave one app out, even when a
  label covers it, and the apps it leaves out are named on its card
- **Run history** with per-run outcome
- State survives a reinstall — `automation-state.json` lives in the vault and is
  re-imported automatically
- External triggers for Tasker and friends — see
  [`docs/AUTOMATION.md`](docs/AUTOMATION.md)

### ⚙ Settings

- Size **estimate** that reflects what a run will actually rewrite
- Vault health, and archive verification before any restore
- **Accent colour** — the whole Material palette, nineteen families and every
  shade of each, plus a hex field and three contrast steps
- **Theme** — light, dark and AMOLED, with the accent you choose
- Consent gates and diagnostics

---

## 🧰 Tech stack

| Layer | Technology |
|---|---|
| **UI** | Jetpack Compose (BOM `2026.08.00`), Material 3, single activity |
| **Language** | Kotlin `2.4.10` · Rust `edition 2024`, `panic = "abort"` |
| **Build** | Gradle `9.7.0`, AGP `9.3.2`, JDK 17 bytecode on JDK 21+ |
| **SDK** | `compileSdk`/`targetSdk` **37**, `minSdk` **29** (Android 10) |
| **Root** | [libsu](https://github.com/topjohnwu/libsu) `6.0.0` (pinned to its commit SHA) |
| **Scheduling** | WorkManager `2.10.0` |
| **Compression** | `zapdos` — a zstd fork; see [Credits](#-credits) |
| **Native targets** | Engine cross-compiled for `arm64-v8a`, `armeabi-v7a`, `x86_64`; release APKs are split and ship `arm64-v8a` and `armeabi-v7a` |

Roughly **54k lines of Kotlin**, **11k lines of Rust**, and **1,148 tests**
(1,002 Kotlin + 146 Rust) run on every release.

---

## ⚙ Architecture

```mermaid
flowchart TD
    UI["Jetpack Compose UI<br/>single activity"]
    VM["MainViewModel<br/>AutomationViewModel"]
    COORD["RunCoordinator<br/>process-wide gate"]
    SHELL["ShellEngine<br/>libsu, root shell"]
    ENG["droidvault-engine<br/>Rust, ACTION/INFO protocol"]
    ZSTD["zapdos<br/>zstd streams"]
    VAULT[("DroidVault folder<br/>/storage/emulated/0")]

    UI --> VM --> COORD
    COORD --> SHELL --> ENG
    ENG --> ZSTD
    ENG --> VAULT
    ZSTD --> VAULT
    WM["WorkManager<br/>schedules"] -.headless.-> COORD

    style VAULT fill:#1f6feb22,stroke:#1f6feb
    style COORD fill:#d2992222,stroke:#d29922
```

**How a run reaches the engine**

The engine writes a line-based protocol — `ACTION:PART`, `ACTION:GLOBAL_DONE`,
`ACTION:ERROR`, `ACTION:CANCELLED` — which the app parses into typed events and
turns into progress. Every run holds `RunCoordinator` for its whole duration, so
a second run is refused with a clear message rather than corrupting the first.

Every long operation watches **byte progress**, not elapsed time. A timeout that
cannot tell "hung" from "slow" does not get to kill a slow run — which is why a
30 GB backup is not subject to a flat time limit.

---

## 📋 Requirements

| | |
|---|---|
| **Root** | **Required** — Magisk, KernelSU or APatch, and forks |
| **Android** | 10 (API 29) or newer |
| **Storage** | Room for the backup, plus one working copy during export |
| **Network** | **None.** The app declares no `INTERNET` permission |

> Root is not optional. Reading another app's private data is impossible without
> it. Only install this on a device you own, and only with backups you can lose.

---

## 📥 Installation

1. **Download** from the [releases page](https://github.com/phoenix-1708/DroidVault/releases/latest)
   and pick your architecture:

   | File | Device |
   |---|---|
   | `arm64-v8a-release.apk` | Most modern phones (2017 onward) |
   | `armeabi-v7a-release.apk` | Older 32-bit devices |

   There is no Play Store listing.

2. **Install it**, open the app, and grant root when prompted.

3. **Choose a vault folder** in the setup wizard. The default is
   `/storage/emulated/0/DroidVault`.

> Installing over a build signed with a *different* key requires an uninstall
> first, which deletes app preferences. The vault lives outside app data and is
> untouched — but Magisk's per-UID grant is dropped, so redo the root grant and
> onboarding afterwards.

---

## 🛠 Building from source

You need **JDK 21+** to run Gradle, the **Android SDK (API 37)**, and — for the
native engine only — **Rust** and the **Android NDK**.

<details open>
<summary><b>Quick start</b></summary>

```sh
git clone https://github.com/phoenix-1708/DroidVault.git
cd DroidVault
sh gradlew testDebugUnitTest -Pdroidvault.skipRustEngine=true  # Kotlin suite — no NDK needed
cd engine && cargo test && cd ..                            # engine suite
```

</details>

```sh
git clone https://github.com/phoenix-1708/DroidVault.git
cd DroidVault
```

**1 · Point Gradle at your SDK.** Create `local.properties` (gitignored, never
commit it):

```properties
sdk.dir=/path/to/Android/sdk
```

**2 · Provide the NDK.** The Rust engine is cross-compiled for three ABIs. The
build looks, in order, at:

1. `-Pdroidvault.ndkPath=…`, or `droidvault.ndkPath=` in `gradle.properties`
2. `ANDROID_NDK_HOME` / `ANDROID_NDK_ROOT`
3. `ndk.dir=` in `local.properties`
4. the newest versioned NDK under your SDK root

If it finds none, it says so in words rather than failing on a missing `clang`.

```sh
export ANDROID_NDK_HOME=/path/to/android-ndk
```

> Only the native engine needs the NDK. **The entire Kotlin test suite runs
> without one** — useful for quick contribution checks.

**3 · Build and test.**

```sh
sh gradlew testDebugUnitTest -Pdroidvault.skipRustEngine=true  # Kotlin unit tests
sh gradlew assembleDebug          # debug APK
sh gradlew assembleRelease        # release APKs, one per ABI (R8 + shrinking)

cd engine
cargo test
cargo fmt --check
cargo clippy --all-targets -- -D warnings
cd ..
```

Use `sh gradlew`, not `./gradlew` — the wrapper is not marked executable in the
repository.

| Artifact | Path |
|---|---|
| Debug APK | `app/build/outputs/apk/debug/app-debug.apk` |
| Release APKs | `app/build/outputs/apk/release/app-<abi>-release.apk` |

<details>
<summary><b>Signing a release locally</b></summary>

Release signing reads `keystore.properties` at the repository root, falling back
to environment variables. **Neither is committed, and both are gitignored.**

```properties
storeFile=keystore/droidvault-release.jks
storePassword=...
keyAlias=...
keyPassword=...
```

In CI the key arrives as four repository **secrets** — `KEYSTORE_BASE64`,
`KEYSTORE_PASSWORD`, `KEYSTORE_ALIAS` and `KEY_PASSWORD` — listed in
[`docs/SETUP.md`](docs/SETUP.md). The workflow decodes the base64 blob to a
temporary path and points the build at it with `KEYSTORE_FILE`, which is an
internal variable it sets itself, not a secret you create.

If no key is found, the release build falls back to the **debug key** and prints
a loud warning — such a build **cannot** update a release-signed install and
must not be distributed.

</details>

<details>
<summary><b>Publishing a release</b></summary>

Push a `v*` tag and the [release workflow](.github/workflows/release.yml) builds,
signs, verifies and publishes both APKs:

```sh
git tag v1.1.0
git push origin v1.1.0
```

Before the first run, add the signing secrets to the repository. One-time setup
is documented in [`docs/SETUP.md`](docs/SETUP.md).

> `versionCode` must keep rising — Android refuses to install over a higher one.

</details>

---

## 🗄 The vault

One folder holds everything. **This is what you preserve across a ROM flash.**

```text
/storage/emulated/0/DroidVault/
├── Apps/User/<folder>/       per-app archives (.vault files)
├── Apps/System/<folder>/
├── Device/
│   ├── Messages.vault         SMS & MMS
│   ├── CallLogs.vault         call history
│   ├── Contacts.vault         contacts (.vcf)
│   ├── Wi-Fi.vault            saved networks
│   ├── Wallpaper.vault
│   ├── Bluetooth.vault
│   └── Folders.vault          custom folders, manifest inside
├── DroidVault.apk             this app's own APK — reinstall kit
├── DroidVault.engine          engine + launcher mirrors
├── automation-state.json      durable automation state (chmod 600)
└── .trash/                    quarantine for deleted backups, kept 7 days
```

Every `.vault` file is a **zstd stream**. The engine records each component's
size in `Meta.txt` and skips a part whose recorded size still matches the live
one — so a repeat backup writes only what actually changed.

`<folder>` is the app's portable backup-folder name. It contains no `/`,
`: * ? < > | " \` or control characters, no trailing dot or space, no reserved
Windows device name, and fits in 255 UTF-8 bytes. Two apps that share a label
(or whose labels sanitise to the same name) get deterministic package-suffixed
folders such as `Game (com.example.game)`; the restore list still shows the
app's real name. Existing non-portable folders are renamed on startup (and
after a vault import) without overwriting an occupied destination, existing
folders owned by an app are reused when its label changes, and the vault
index's verified markers follow the renamed paths. A legacy colon-named folder
remains restorable until the rename completes.

---

## 🛡 Safety

The rules the codebase is built around. Where a test can enforce one, it does.

| | |
|---|---|
| **Deleting is a rename** | Destructive actions move archives to `.trash`. Erasing for good is a separate, explicit step. |
| **Never truncate the last good copy** | Every writer streams to a temp path and renames over the destination. |
| **Verdicts describe the work** | A run reports complete only from the engine's own per-part outcome — never from the plan. |
| **Verify before restore** | A damaged archive blocks the restore, and that result survives the dialog being closed. |
| **Absence is not failure** | "No matching rule" is a skip, not an error. |
| **No internet, ever** | There is no `INTERNET` permission; adding one would be a deliberate breaking change. |

---

## 🤝 Contributing

Issues and pull requests are welcome — **field reports especially**, since this
is tested on a single device.

Before opening a pull request:

```sh
sh gradlew testDebugUnitTest -Pdroidvault.skipRustEngine=true
cd engine && cargo fmt --check && cargo test && cargo clippy --all-targets -- -D warnings && cd ..
```

A few conventions the codebase holds to:

- **Comments explain *why***, and cite the failure that motivated them.
- **No `TODO` / `FIXME` markers** — a decision belongs in the code, explained.
- **Destructive paths must be recoverable** — quarantine first, or make the
  irreversible step explicit.
- **Shell interpolation goes through `ShellQuote`**; no raw string building.

There is no `CONTRIBUTING.md` yet — this section is the short version.

---

## 📄 Credits

**Droid Vault is based on
[ROM Shifter](https://github.com/ShivamXD6/ROM-Shifter) by
[ShivamXD6](https://github.com/ShivamXD6) and the
[Build Bytes](https://telegram.me/buildbytes) team, licensed GPL-3.0.**

Full attribution — including the bundled `zapdos` binary and the zstd library
inside it — is in [`CREDITS.md`](CREDITS.md).

| Component | Origin | Licence |
|---|---|---|
| `libzapdos.so` | zstd fork by ShivamXD6, inherited from ROM Shifter | GPL-3.0 |
| zstd (inside it) | Yann Collet & contributors | BSD-3-Clause OR GPL-2.0 |

## 📚 Further reading

| Document | What it covers |
|---|---|
| [Releases](https://github.com/phoenix-1708/DroidVault/releases) | Every version, with its changelog |
| [`docs/AUTOMATION.md`](docs/AUTOMATION.md) | Headless triggers and external automation |
| [`docs/SETUP.md`](docs/SETUP.md) | Release secrets, tagging, publishing |
| [`docs/STABILITY.md`](docs/STABILITY.md) | Crash handling and failure modes |
| [`docs/DEVELOPMENT-LOG.md`](docs/DEVELOPMENT-LOG.md) | What was done recently, verified state, and the deferred backlog |
| [`CREDITS.md`](CREDITS.md) | Attribution chain |

---

## ⚠ Disclaimer

**This project is vibe coded.** It was built iteratively with AI assistance, and
that has consequences worth weighing before trusting it with your data.

- It has **not** been reviewed by a professional cryptographer, security auditor
  or Android engineer.
- It is tested on **one device, by one person, on one ROM**.
- **It is not audited, certified or production-ready.** Treat it as a preview.
- It performs privileged, destructive-capable operations **as root**. Root
  access is the premise; bugs here have real consequences.
- **Keep an independent backup.** Do not make Droid Vault your only copy of
  anything.
- Provided **"as is", without warranty of any kind**, to the maximum extent
  permitted by law. The authors are not liable for damage arising from its use.

**You are responsible for what you do with your device.** Flash at your own
risk, back up first, and read what you are signing.

---

<div align="center">

**[⬆ Back to top](#-droid-vault)**

Developed by [**phoenix-1708**](https://github.com/phoenix-1708) ·
Based on ROM Shifter by [ShivamXD6](https://github.com/ShivamXD6) ·
[GPL-3.0](LICENSE)

</div>