# NavFrame

## Overview

Experimental Android app (Kotlin; modules `app`, `core`, `navilite`) that renders map navigation for motorcycle TFT displays. See `README.md`, `CONTRIBUTING.md` and `docs/`.

## Commands

- `./gradlew :app:assembleDebug :app:testDebugUnitTest :app:lintDebug :core:test :navilite:testDebugUnitTest` (JDK 17, Android SDK 36): what CI runs.
- Offline builder tests: `python3 -m unittest discover -s tools/offline -p 'test_*.py'`.

## Git workflow

```
feat/* ─┐
fix/*  ─┴─► development ──(release PR)──► main
                            hotfix/* ───► main
```

- `main` holds released code; `development` is the integration branch and the default branch.
  Both are protected: no deletion, no force push, no direct commits. Changes land only through
  PRs with green CI.
- New work: branch from `development` as `feat/<topic>` or `fix/<topic>` and open the PR against
  `development`. This also applies to Claude Code worktrees and cloud sessions: never use
  `claude/*` or other prefixes, and never target `main` from a feature branch.
- Urgent production fix: branch from `main` as `hotfix/<topic>` and open the PR against `main`.
  CI merges `main` back into `development` afterwards.
- Release: PR from `development` to `main`, merged with a merge commit (no squash or rebase).
- Head branches are deleted automatically after the merge.
- CI (`.github/workflows/ci.yml`, job `ci`) runs lint, tests and build on every push to every
  branch and on every PR. It must pass before merging.
- Versioning is automatic (`.github/workflows/version.yml`), `X.Y.Z` starting at `1.0.0`:
  a merge into `development` bumps Z; `development` → `main` bumps Y and resets Z; `hotfix/*` →
  `main` bumps Z. Every bump on `main` is tagged `vX.Y.Z`. X is only bumped by hand, in a PR that
  edits the files listed in `.github/version-files`. Never change the version otherwise, and leave
  `version-bot` commits alone.
- Packages: `.github/workflows/release.yml` builds the signed production APK on every `vX.Y.Z` tag (every merge into `main`) and attaches it (with `SHA256SUMS.txt` and `build-info.json`) to a GitHub release tagged `app-vX.Y.Z-build-N-<sha>`, the format the in-app updater reads. Release notes come from `docs/releases/X.Y.Z.md` (English); add it in the release or hotfix PR.
