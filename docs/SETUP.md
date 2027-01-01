# Setting up an automated release

The release workflow builds and publishes the APKs when you push a `v*` tag.
This page covers the one-time setup it needs, and the commands for running the
unit suites locally. The current release is **4.1.0** (`versionCode 600002`,
tag `v4.1.0`); its user-facing notes are in
`.github/release-notes/v4.1.0.md`.

## Running the tests locally

```sh
# Rust engine — no Android toolchain needed
cd engine && cargo test --offline && cargo fmt --check && \
    cargo clippy --offline --all-targets -- -D warnings && cd ..

# Kotlin unit tests — needs JDK 21+ to run Gradle; no NDK required because
# -Pdroidvault.skipRustEngine=true skips the cross-compilation and uses the
# already-present engine libraries (the tests are pure logic, planners, parsers,
# theme and the ConventionGuardTest guards).
sh gradlew testDebugUnitTest --no-configuration-cache \
    -Pdroidvault.skipRustEngine=true
```

`--no-configuration-cache` is deliberate: the project disables the Gradle
configuration cache (`gradle.properties`) and the Rust `Exec` tasks are not
configuration-cache compatible. CI excludes the three `buildRustEngine*`
tasks instead; `-Pdroidvault.skipRustEngine=true` is the local shortcut for the
same no-NDK check. `--rerun-tasks` forces incremental Kotlin tasks to actually
execute when verifying a green suite.

The first run needs network access once to resolve `libsu` (JitPack); after that
`--offline` works from the local Gradle cache.

Both suites also run on every push and pull request via
`.github/workflows/ci.yml`.

## 1. Repository secrets

The signing key is **not** in the repository, and must never be: anyone with the
repo could then sign a build the platform accepts as an update to every real
install. Add four secrets under
**Settings → Secrets and variables → Actions → New repository secret**:

| Secret | Value |
|---|---|
| `KEYSTORE_BASE64` | `base64 -w0 keystore/droidvault-release.jks` |
| `KEYSTORE_PASSWORD` | your keystore password |
| `KEYSTORE_ALIAS` | the key alias (`droidvault`) |
| `KEY_PASSWORD` | the key password |

The workflow refuses to run if `KEYSTORE_BASE64` is missing, rather than falling
back to the debug key and publishing an APK that cannot update a real install.

### Verifying the secrets before you rely on them

```sh
base64 -w0 keystore/droidvault-release.jks > /tmp/k.b64
# copy that into KEYSTORE_BASE64, then check it round-trips:
base64 -d /tmp/k.b64 | sha256sum
sha256sum keystore/droidvault-release.jks
```

The two hashes must match. A secret that was pasted with a line break in it
decodes to a corrupt keystore and fails at signing, which is a confusing way to
discover a copy-paste problem.

## 2. Publishing a release

Two things must be right before you tag, and only one of them fails loudly.

**1. The `versionCode` must be higher than every code ever published.**
`pm install -r` refuses a downgrade with `INSTALL_FAILED_VERSION_DOWNGRADE`, and
the only way past that is for the user to uninstall first — dropping their
preferences, their scheduled jobs and their root grant. Check the highest code in
`app/build.gradle.kts` and any existing release, and go above both. This is not
theoretical: a major-version "series" convention put 2.0.0 *below* the band 1.x
had already published, and nobody could install it (historical audit log
§2.64 — the audit file itself is not shipped in this repository).

**2. Write the release notes.** They live in `.github/release-notes/<tag>.md` —
one file per release, and the workflow publishes that file verbatim as the
release body. Write it for the person installing the app, not for whoever has to
read the diff: what changed for them, which APK to pick, and what to do before
upgrading. A missing file is not an error — the workflow falls back to a minimal
body — which means forgetting it ships a near-empty release page.

```sh
git tag v2.0.0
git push origin v2.0.0
```

The tag is the single source of truth for what gets built, so a release cannot
end up built from a different commit than the tag says. You can also run the
workflow manually from the Actions tab and give it an existing tag.

**3. Verify the artifact you published, not the one you tested.** The APK built
on your machine and the APK GitHub Actions builds are not the same bytes — for
the Rust engine they differ substantially, because Rust binaries are not
reproducible across toolchains, and the source can be identical. Download the
file from the release page, install it, and drive it. Until then you have tested
a build nobody receives (historical audit log §2.66).

```sh
gh release download v2.0.0 -R phoenix-1708/DroidVault -p arm64-v8a-release.apk
adb install -r arm64-v8a-release.apk
# then exercise the vault — a verification is the heaviest thing there is
```

## 3. What gets published

Two APKs, one per architecture, each carrying only its own native engine:

- `arm64-v8a-release.apk` — most modern phones
- `armeabi-v7a-release.apk` — older 32-bit devices

The build also asserts, before publishing, that each APK is signed with the
release key and contains the `zapdos` and `droidvault_engine` libraries for its
own ABI. A split that lost its native library would install fine and then fail
on first run, as root, on someone's phone.

## 4. Re-running a failed release

Push a new tag, or run the workflow manually with the same tag. Assets are
replaced rather than duplicated.

Note that a release build is unsigned-per-run but **version-specific**: Android
refuses to install a build whose `versionCode` is lower than the one installed.
Bump it in `app/build.gradle.kts` for every release.