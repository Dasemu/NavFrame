# Lessons

Recurring mistakes and how to avoid them.

- **Release build numbers must never go back.** The in-app updater picks the release with the highest build number and only installs a higher versionCode. Renaming or recreating the release workflow restarts `github.run_number`; keep `BUILD_OFFSET` in `release.yml` above the last published build.
- **`dist/` is tracked** (offline-region packages). Never use it as a scratch output folder in workflows; anything globbed from it gets published.
- **Repository text is English**, release notes included (`docs/releases/X.Y.Z.md`), even when a request asks for another language.
