# Android builds and automatic releases

The CI workflow verifies the debug build, unit tests and lint on every push and pull request. A manual Actions run is also available. Pull requests never receive production signing secrets or publish releases.

## Branches and versioning

Work follows `feat/*`/`fix/*` -> `development` -> `main` (hotfixes: `hotfix/*` -> `main`); see `AGENTS.md`. The version (`versionName` in `app/build.gradle.kts`) is bumped automatically by `.github/workflows/version.yml`: a merge into `development` bumps the patch, a release PR from `development` to `main` bumps the minor, and every bump on `main` is tagged `vX.Y.Z`. Do not edit the version in PRs.

## Branch outputs

| Event | Output after checks pass |
| --- | --- |
| Push to `development` | `app-debug.apk` uploaded as `navframe-debug-COMMIT_SHA`, retained for 14 days. |
| Tag `vX.Y.Z` (every bump on `main`) | `release.yml` builds the signed production APK and publishes it with `SHA256SUMS.txt` and `build-info.json` in a GitHub Release tagged `app-vX.Y.Z-build-N-<sha12>`. |
| Any push / pull request | `CI` (`ci.yml`): debug build, unit tests and lint; no release publication. |

The build number N is `100 + github.run_number` of the release run (the offset keeps it above build 79, the last one published by the previous workflow) and the APK versionCode is `1000000 + N`, so successive production builds can update each other. Never lower the offset. Only the APK, `SHA256SUMS.txt` and `build-info.json` are attached.

Release notes are read from `docs/releases/X.Y.Z.md`, written in English. Add the file in the PR that will produce that version (the release PR into `main` produces the next minor, a hotfix the next patch); without it the workflow falls back to GitHub's generated notes. Offline-region release/catalog workflows are separate.

## In-app updates

Release builds check GitHub Releases for a newer app build when the phone UI is visible, at most every 6 hours, and never while guidance is active. The **☰ → Buscar actualizaciones** menu entry checks on demand. Debug builds never check automatically: their signature cannot update a release install.

The check (`AppUpdater.kt`) reads `https://api.github.com/repos/Dasemu/NavFrame/releases` unauthenticated, ignores offline-data, draft and pre-release entries, and picks the `app-v…-build-N-…` release with the highest build number that carries an APK, `build-info.json` and `SHA256SUMS.txt`. It offers the update when `build-info.json`'s `versionCode` is above the installed one. **Más tarde** postpones that version for 24 hours.

**Actualizar** downloads the APK into the app cache and requires its SHA-256 to match `SHA256SUMS.txt`. It then hands the APK to Android's `PackageInstaller`, which asks the rider to confirm. The first time, Android asks to allow NavFrame to install apps (`REQUEST_INSTALL_PACKAGES`). Android itself rejects an APK signed with a different key. Keep the asset names and `build-info.json` fields produced by `release.yml` stable, or update the checker with them.

## Production signing secrets

Create these repository Actions secrets under **Settings → Secrets and variables → Actions**:

| Secret | Contents |
| --- | --- |
| `ANDROID_RELEASE_KEYSTORE_BASE64` | Base64-encoded production `.p12`/keystore file. |
| `ANDROID_RELEASE_KEYSTORE_PASSWORD` | Keystore password. |
| `ANDROID_RELEASE_KEY_ALIAS` | Alias of the production signing key. |
| `ANDROID_RELEASE_KEY_PASSWORD` | Key password; for a PKCS12 key it normally matches the keystore password. |

Use a permanent production key and keep a secure offline backup of the keystore and passwords. The newly prepared NavFrame key uses RSA-4096, PKCS12, alias `navframe-release`, and a 10,000-day certificate validity. Its private backup is supplied separately from the repository; neither keys nor password values belong in Git, Actions artifacts, release assets or this document. A replacement key normally cannot update an app signed by the old key. A production key also cannot update an earlier APK signed with a debug key; preserve/export app data before any uninstall required by a signature mismatch.

The workflow restores the keystore to a private temporary runner file, checks that all four secrets exist, builds with environment-only signing parameters, verifies the APK signature, and removes the temporary key even if the job fails. The CI job is read-only; only the tag-triggered release job has `contents: write`. The normal repository `GITHUB_TOKEN` publishes releases, with no separate personal token required. Repository/org policies must permit the release job's requested permission.

Development artifacts use Android's default debug signing. Fresh GitHub runners can generate different debug keys, so debug artifacts are not a stable production update channel. They do not contain the production private key.

## Local production validation

Provide these values securely in the process environment (never commit a shell script containing their values):

- `NAVFRAME_KEYSTORE_PATH`
- `NAVFRAME_KEYSTORE_PASSWORD`
- `NAVFRAME_KEY_ALIAS`
- `NAVFRAME_KEY_PASSWORD`

From the repository root, using JDK 17 and Android SDK 36:

```sh
./gradlew --no-daemon --max-workers=4 :app:assembleRelease :app:lintRelease -PnavframeVersionCode=1000042
"$ANDROID_HOME/build-tools/35.0.0/apksigner" verify --verbose app/build/outputs/apk/release/app-release.apk
```

The version-code override is optional for local builds; ordinary debug builds retain the manifest's normal version code and need no signing variables. An unsigned production build is rejected instead of producing a publishable release. Partially specified signing configuration is rejected with variable names only.

Publication is active only after the release workflow lands on `main` and the production secrets are configured. A successful local production build does not establish a GitHub Release was published.
