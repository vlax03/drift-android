# Drift

Lightweight, 100% local Android audio recorder, live transcriber, and offline translator.

- **Stack:** Kotlin, Jetpack Compose, `sherpa-onnx` (Silero VAD + Moonshine v2 / Whisper INT8), ML Kit On-Device Translation, Google Tink (`StreamingAead`), Room
- **Design:** Minimalist white (`#FFFFFF`), light blue (`#DFF0FF` / `#7CC4FA` / `#2B6CB0`), and black (`#0A0A0A`)
- **Distribution:** Signed `arm64-v8a` APK via GitHub Releases + Cloudflare Pages (`web-dist/`) + SHA-256 verified self-updater

## Quick Start
1. Hand `DRIFT_AGY_CONTINUE.md` to `agy` and say `continue`.
2. Lock your permanent `applicationId` in `app/build.gradle.kts`, update `YOUR_USER` / `YOUR_DOMAIN.com` placeholders, and verify upstream dependency versions.
3. Generate the Gradle wrapper (`gradle wrapper`) or open once in Android Studio so `gradlew` exists before CI runs.
4. Run `scripts/bootstrap-github.sh` (creates permanent keystore outside repo, GitHub repo, Actions secrets, labels, milestones, project board, and Phase 1-7 issues).
5. Run `scripts/pack-models.sh <OWNER>/<RELEASE_REPO>` to publish `models-v1` and patch SHA-256 hashes into `ModelDownloader.kt`.
6. Tag a release: `git tag v1.0.0 && git push origin v1.0.0`.
