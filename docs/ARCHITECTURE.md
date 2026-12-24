# Drift — Technical Architecture & Design Specification

**Version:** 1.1 (Updated for single-file `agy` bootstrap)  
**Target Platform:** Android 10+ (API 29–35 target, compatible through API 36), `arm64-v8a`  
**Operating Cost:** $0 (100% local processing, free static hosting, zero Play Store requirement)

## 1. Overview & Scope
Drift is a lightweight, battery-conscious, local-first Android app for IRL audio recording, live speech-to-text transcription, and offline translation via wired headsets, USB-C mics, Bluetooth earbuds, or the built-in phone mic. Call recording was intentionally dropped because stock Android 10+ restricts call-audio capture at the kernel level, and Google banned Accessibility API workarounds in 2022.

## 2. End-to-End Application Flow
1. **First Launch (~20 MB APK):** `ModelDownloader` checks `filesDir/models/` for `silero_vad.onnx` (~1.8 MB) and Moonshine Tiny EN INT8 weights. Missing files download once from GitHub Releases (`models-v1`), stream through `SHA-256` verification, and rename atomically from `.tmp`.
2. **Hardware Routing (`AudioInputRouter`):** Priority chain: `USB-C Mic` -> `Wired 3.5mm Headset` -> `BLE Audio Headset` -> `Bluetooth HFP Earbuds` -> `Built-in Phone Mic`. Uses `AudioManager.setCommunicationDevice()` only during active recording and releases with `clearCommunicationDevice()` on stop. Hot-swaps seamlessly on disconnect.
3. **Live Capture, Encryption & AI (`CaptureService`):** Runs as `FOREGROUND_SERVICE_MICROPHONE` with `START_NOT_STICKY`. Calls `startForeground()` before `requestAudioFocus()`, acquires a 2-hour capped `PARTIAL_WAKE_LOCK`, and writes 16 kHz mono 16-bit PCM (512-sample / 32 ms frames) into:
   - **Vault Branch:** Google Tink `StreamingAead` (`AES256_GCM_HKDF_4KB`, AAD = `sessionId`) -> `filesDir/drift_vault/<id>.pcm.enc`.
   - **AI & UI Branch:** Partial-read slice -> RMS energy -> Silero VAD (1 thread) -> `sherpa-onnx` STT (Moonshine v2 or Whisper INT8, 3 threads) -> ML Kit On-Device Translation + Language ID -> Room SQLite insert + atomic `_state.update` Compose UI emission.
4. **Zero-Plaintext Playback (`EncryptedPcmPlayer`):** Streams Tink's `newSeekableDecryptingChannel()` directly into `AudioTrack` (`32 bytes/ms`, 2-byte sample aligned). Plaintext audio never writes to temporary disk storage.
5. **Self-Updates (`AppUpdater`):** Checks Cloudflare Pages `version.json` with 10 s connect/read timeouts, downloads signed APK from GitHub Releases, verifies `SHA-256`, and invokes Android's installer via `FileProvider`.

## 3. Minimalist Palette (Strict 3-Color Swiss Aesthetic)
- `CanvasWhite`: `#FFFFFF`
- `InkBlack`: `#0A0A0A`
- `IceWash`: `#DFF0FF`
- `AcousticBlue`: `#7CC4FA`
- `BlueInk`: `#2B6CB0`
- `Hairline`: `#E6E6E6`

## 4. Security, Privacy & Legal Architecture
- Hardware-backed Android Keystore master key (`android-keystore://drift_master_audio_key`) + Tink `StreamingAead` (replaces deprecated `androidx.security:security-crypto`).
- `android:allowBackup="false"` and `data_extraction_rules.xml` exclude cloud backups and device transfers.
- `SHA-256` verification on every model download and self-update APK.
- Optional air-gapped Whisper `base` INT8 swap lets you drop ML Kit dependencies and `android.permission.INTERNET` completely (speech -> English text only).
- Low-storage guard (<150 MB), incoming-call `AUDIOFOCUS_LOSS_TRANSIENT` pause/resume, `NonCancellable` DB duration finalization.
- Consent notice: Florida and several other states require all-party consent for recording private conversations. Keep the foreground notification and active indicator visible.

## 5. Distribution & CI/CD
- **Android Developer Verification (2026–2027):** Google began rollout on September 30, 2026 in initial regions, expanding globally across certified devices in 2027. Lock `applicationId` and back up `drift-release.jks` permanently. Start with the free Limited Distribution account (up to 50 devices) in the Android Developer Console; upgrade to Full Distribution ($25 one-time, still off-Play) later if needed.
- **GitHub Actions:** `ci.yml` tests and builds PRs/`main` on JDK 21. `release.yml` runs on `v*.*.*` tags, computes `versionCode = MAJOR*10000 + MINOR*100 + PATCH`, signs `arm64-v8a` APK, writes `SHA256SUMS.txt`, publishes GitHub Release, generates `web-dist/version.json` (skipped on pre-releases), and deploys `web-dist/` to Cloudflare Pages.
