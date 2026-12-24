# Antigravity CLI (`agy`) Handoff Guide

Inside this repo, the single master blueprint is `DRIFT_AGY_CONTINUE.md` (if present alongside this repo). To run setup cleanly inside `agy`:

1. Confirm `git`, `gh` (with `repo` and `project` scopes), `keytool` (JDK 21), `curl`, `tar`, `jq`, `base64`, `sha256sum` (or `shasum -a 256`), and Cloudflare plugin auth.
2. Confirm permanent `applicationId` (`com.drift.recorder`), repo visibility (`public` vs private source + public `drift-releases` mirror), and Cloudflare Pages project/domain (`drift-android` / `YOUR_DOMAIN.com`).
3. Replace `YOUR_USER` and `YOUR_DOMAIN.com` in `ModelDownloader.kt`, `AppUpdater.kt`, `.github/workflows/release.yml`, and `web-dist/version.json`.
4. Verify current upstream versions/signatures for `k2-fsa/sherpa-onnx`, ONNX URLs in `scripts/pack-models.sh`, Gradle plugins/dependencies, and GitHub Actions tags.
5. Generate Gradle wrapper (`gradle wrapper`) or open once in Android Studio so `gradlew` exists before CI runs.
6. Run `./scripts/bootstrap-github.sh` to create/reuse `~/.android-keystores/drift-release.jks` (back it up in a password manager for both PCs!), push repo, upload secrets, create labels/milestones/Project board, and seed Phase 1–7 issues.
7. Run `./scripts/pack-models.sh <OWNER>/<RELEASE_REPO>` and patch exact SHA-256 hashes into `ModelDownloader.kt`.
8. Create/confirm Cloudflare Pages Direct Upload project `drift-android`, deploy `web-dist/`, and set `CLOUDFLARE_ACCOUNT_ID` + `CLOUDFLARE_API_TOKEN` secrets.
9. Verify `ci.yml` passes on `main`, then get explicit user approval before tagging `v1.0.0`.
