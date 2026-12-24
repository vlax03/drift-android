#!/usr/bin/env bash
set -euo pipefail

REPO_NAME="${REPO_NAME:-drift-android}"
REPO_VISIBILITY="${REPO_VISIBILITY:---public}" # Public allows unauthenticated APK/model downloads on phones
KEYSTORE_FILE="${HOME}/.android-keystores/drift-release.jks"
KEY_ALIAS="drift"

command -v gh >/dev/null 2>&1 || { echo "Install GitHub CLI first: https://cli.github.com/"; exit 1; }
command -v keytool >/dev/null 2>&1 || { echo "Install JDK (keytool) first."; exit 1; }

# 1. Verify GitHub CLI auth (needs 'project' scope for GitHub Projects)
gh auth status >/dev/null 2>&1 || gh auth login
gh auth refresh -s project

GH_USER="$(gh api user --jq '.login')"
FULL_REPO="${GH_USER}/${REPO_NAME}"

# 2. Generate permanent release keystore outside the repo (never commit this!)
mkdir -p "$(dirname "$KEYSTORE_FILE")"
if [[ ! -f "$KEYSTORE_FILE" ]]; then
  echo "Generating permanent release keystore at $KEYSTORE_FILE"
  read -r -s -p "Enter new Keystore password (min 6 chars): " STORE_PASS; echo
  read -r -s -p "Enter new Key password (can match keystore password): " KEY_PASS; echo
  keytool -genkeypair -v \
    -keystore "$KEYSTORE_FILE" \
    -storepass "$STORE_PASS" \
    -keypass "$KEY_PASS" \
    -alias "$KEY_ALIAS" \
    -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=Drift Android, O=Drift, C=US"
  echo "BACK UP $KEYSTORE_FILE AND YOUR PASSWORDS IN A PASSWORD MANAGER NOW."
else
  echo "Using existing keystore at $KEYSTORE_FILE"
  read -r -s -p "Enter existing Keystore password: " STORE_PASS; echo
  read -r -s -p "Enter existing Key password: " KEY_PASS; echo
fi

# 3. Reuse current directory if already inside drift-android
if [[ ! -f "settings.gradle.kts" ]]; then
  mkdir -p "$REPO_NAME" && cd "$REPO_NAME"
fi

if [[ ! -d ".git" ]]; then
  git init -b main
fi

if ! git rev-parse HEAD >/dev/null 2>&1; then
  git add .
  git commit -m "Initial Drift Android starter project"
fi

# 4. Create GitHub repository & push
if ! gh repo view "$FULL_REPO" >/dev/null 2>&1; then
  gh repo create "$REPO_NAME" $REPO_VISIBILITY --source=. --remote=origin --push \
    --description "Local-first Android audio recorder, live transcriber, and offline translator"
else
  echo "Repo $FULL_REPO already exists; ensuring origin remote is wired."
  git remote get-url origin >/dev/null 2>&1 || git remote add origin "https://github.com/${FULL_REPO}.git"
  git push -u origin main
fi

# 5. Upload Android signing secrets directly (no temp file left on disk)
base64 < "$KEYSTORE_FILE" | tr -d '\r\n' | gh secret set KEYSTORE_BASE64 --repo "$FULL_REPO"
printf '%s' "$STORE_PASS" | gh secret set KEYSTORE_PASSWORD --repo "$FULL_REPO"
printf '%s' "$KEY_ALIAS"  | gh secret set KEY_ALIAS --repo "$FULL_REPO"
printf '%s' "$KEY_PASS"   | gh secret set KEY_PASSWORD --repo "$FULL_REPO"

# Optional Cloudflare secrets prompt (press Enter to skip and add later)
read -r -p "Cloudflare Account ID (or press Enter to skip for now): " CF_ACC
if [[ -n "$CF_ACC" ]]; then
  read -r -s -p "Cloudflare Pages API Token: " CF_TOK; echo
  printf '%s' "$CF_ACC" | gh secret set CLOUDFLARE_ACCOUNT_ID --repo "$FULL_REPO"
  printf '%s' "$CF_TOK" | gh secret set CLOUDFLARE_API_TOKEN --repo "$FULL_REPO"
fi

# 6. Create Labels & Milestones
for lbl in "audio-routing:#0E8A16" "local-ai:#1D76DB" "security:#B60205" "ui:#7CC4FA" "distribution:#5319E7"; do
  NAME="${lbl%%:*}"
  COLOR="${lbl##*:}"
  gh label create "$NAME" --color "${COLOR#\#}" --repo "$FULL_REPO" --force
done

ensure_milestone() {
  local title="$1" desc="$2"
  local exists
  exists="$(gh api "repos/${FULL_REPO}/milestones?state=all" --jq ".[] | select(.title==\"${title}\") | .title")"
  if [[ -z "$exists" ]]; then
    gh api "repos/${FULL_REPO}/milestones" -f title="$title" -f description="$desc" >/dev/null
  fi
}

ensure_milestone "v0.1 Prototype" "Core local recording + VAD + STT"
ensure_milestone "v1.0 Public Beta" "Encrypted vault, playback, updater & Cloudflare Pages"
ensure_milestone "v1.1 Polish" "Language switcher pill and offline transcript export"

# 7. Create GitHub Project Board & link to repo, then seed Phase 1-7 issues
PROJECT_NUM="$(gh project create --owner "@me" --title "Drift Android" --format json --jq '.number')"
echo "Created GitHub Project #${PROJECT_NUM}"
gh project link "$PROJECT_NUM" --owner "@me" --repo "$FULL_REPO" >/dev/null 2>&1 || true

add_task() {
  local title="$1" body="$2" label="$3" milestone="$4"
  local url
  url="$(gh issue create --repo "$FULL_REPO" --title "$title" --body "$body" --label "$label" --milestone "$milestone")"
  gh project item-add "$PROJECT_NUM" --owner "@me" --url "$url" >/dev/null
  echo "Added to board: $title"
}

add_task "Phase 1: Android project scaffold & Gradle config" \
  "Verify Compose + Kotlin config (minSdk 29, targetSdk 35), generate Gradle wrapper, confirm sherpa-onnx AAR version, and verify manifest/icon/test resources." \
  "distribution" "v0.1 Prototype"

add_task "Phase 2: Tink encrypted audio vault & Room database" \
  "Verify CryptoAudioStore (AES256-GCM-HKDF-4KB + Keystore + seekable decrypt channel) and DriftDatabase crash-safe segment inserts." \
  "security" "v0.1 Prototype"

add_task "Phase 3: AudioInputRouter & foreground CaptureService" \
  "Test USB-C/Wired/BLE/HFP priority routing, AudioFocus pause/resume on calls, 16kHz PCM loop, and hot-swap phone mic fallback on physical hardware." \
  "audio-routing" "v0.1 Prototype"

add_task "Phase 4: On-demand ModelDownloader & LocalSpeechEngine" \
  "Publish models-v1 release via scripts/pack-models.sh, patch SHA-256 hashes into ModelDownloader.kt, and benchmark Silero VAD + Moonshine/Whisper." \
  "local-ai" "v0.1 Prototype"

add_task "Phase 5: Minimalist Compose UI & EncryptedPcmPlayer" \
  "Verify CaptureScreen (white/light-blue/black palette + AcousticHorizonWave), LibraryScreen search, and sentence-tap seekable AudioTrack playback." \
  "ui" "v1.0 Public Beta"

add_task "Phase 6: Cloudflare Pages distribution & AppUpdater" \
  "Deploy web-dist/index.html + version.json, wire SHA-256 self-updater + FileProvider, and register Limited Distribution account in Android Developer Console." \
  "distribution" "v1.0 Public Beta"

add_task "Phase 7: Language selector pill & offline transcript export" \
  "Add quick target language switcher on CaptureScreen and Android Share Sheet .txt/.md export out of the encrypted vault." \
  "ui" "v1.1 Polish"

echo ""
echo "Done! Repo: https://github.com/${FULL_REPO}"
echo "Next:"
echo "  1. Run ./scripts/pack-models.sh ${FULL_REPO} and patch SHA-256 hashes into ModelDownloader.kt"
echo "  2. Update YOUR_DOMAIN.com in AppUpdater.kt and web-dist/version.json"
echo "  3. Confirm gradlew exists, push to main, verify CI, then tag v1.0.0"
