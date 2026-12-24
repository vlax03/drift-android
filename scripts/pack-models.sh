#!/usr/bin/env bash
set -euo pipefail

REPO="${1:?Usage: ./scripts/pack-models.sh OWNER/REPO}"
TAG="models-v1"
WORK_DIR="$(mktemp -d)"
trap 'rm -rf "$WORK_DIR"' EXIT

hash_file() {
  if command -v sha256sum >/dev/null 2>&1; then
    sha256sum "$1" | awk '{print $1}'
  else
    shasum -a 256 "$1" | awk '{print $1}'
  fi
}

echo "Downloading Silero VAD & Moonshine Tiny EN (INT8)..."
curl -fsSL "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/silero_vad.onnx" \
  -o "$WORK_DIR/silero_vad.onnx"

curl -fsSL "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/sherpa-onnx-moonshine-tiny-en-int8.tar.bz2" \
  -o "$WORK_DIR/moonshine.tar.bz2"

tar -xjf "$WORK_DIR/moonshine.tar.bz2" -C "$WORK_DIR"
MOON_DIR="$WORK_DIR/sherpa-onnx-moonshine-tiny-en-int8"

ASSETS=(
  "$WORK_DIR/silero_vad.onnx"
  "$MOON_DIR/preprocess.onnx"
  "$MOON_DIR/encode.int8.onnx"
  "$MOON_DIR/uncached_decode.int8.onnx"
  "$MOON_DIR/cached_decode.int8.onnx"
  "$MOON_DIR/tokens.txt"
)

echo "Publishing ${TAG} release on ${REPO}..."
gh release create "$TAG" "${ASSETS[@]}" \
  --repo "$REPO" \
  --title "Drift Local Speech Models (v1)" \
  --notes "Silero VAD + Moonshine Tiny EN INT8 weights for on-demand offline download."

echo ""
echo "=== Paste these SHA-256 hashes into ModelDownloader.kt ==="
for f in "${ASSETS[@]}"; do
  NAME="$(basename "$f")"
  HASH="$(hash_file "$f")"
  echo "${NAME} -> ${HASH}"
done
