#!/usr/bin/env bash
set -euo pipefail

# Single source of truth for bundling the verified Standard offline speech models into APK assets.
# Kept in lockstep with ModelDownloader.STANDARD_ASSETS (verified automatically by DriftReleaseGuardTest).

BASE="https://github.com/vlax03/drift-android/releases/download/models-v3"
DEST="app/src/main/assets/models_v3"

mkdir -p "$DEST/parakeet" "$DEST/voxlock"

curl -fsSL "$BASE/silero_vad.onnx" -o "$DEST/silero_vad.onnx"
curl -fsSL "$BASE/encoder.int8.onnx" -o "$DEST/parakeet/encoder.int8.onnx"
curl -fsSL "$BASE/decoder.int8.onnx" -o "$DEST/parakeet/decoder.int8.onnx"
curl -fsSL "$BASE/joiner.int8.onnx" -o "$DEST/parakeet/joiner.int8.onnx"
curl -fsSL "$BASE/tokens.txt" -o "$DEST/parakeet/tokens.txt"
curl -fsSL "$BASE/pyannote_segmentation.int8.onnx" -o "$DEST/pyannote_segmentation.int8.onnx"
curl -fsSL "$BASE/speaker_en_eres2net.onnx" -o "$DEST/speaker_en_eres2net.onnx"
curl -fsSL "$BASE/enroll.onnx" -o "$DEST/voxlock/enroll.onnx"
curl -fsSL "$BASE/chunk_int8.onnx" -o "$DEST/voxlock/chunk_int8.onnx"

cat <<'EOF' > /tmp/bundled_std.sha256
9e2449e1087496d8d4caba907f23e0bd3f78d91fa552479bb9c23ac09cbb1fd6  app/src/main/assets/models_v3/silero_vad.onnx
928beda4b0aeebed5f577a60d7047a798228073fc3d32782ed3e7526f5760353  app/src/main/assets/models_v3/parakeet/encoder.int8.onnx
4d097bae3bac5c96018d5293ba39f1b657296102b142affda40378f38b020f41  app/src/main/assets/models_v3/parakeet/decoder.int8.onnx
77a29f3e5ac7d37074e0af465391b80f314015d5b97f0f90c6c7767f1d56f428  app/src/main/assets/models_v3/parakeet/joiner.int8.onnx
ec182b70dd42113aff6c5372c75cac58c952443eb22322f57bbd7f53977d497d  app/src/main/assets/models_v3/parakeet/tokens.txt
d582f4b4c6b48205de7e0643c57df0df5615a3c176189be3fc461e9d18827b5d  app/src/main/assets/models_v3/pyannote_segmentation.int8.onnx
c4947caf150b8502fdd75bbe4089b971ab1ec42e90ee3ba547faca2cde44d9ee  app/src/main/assets/models_v3/speaker_en_eres2net.onnx
5d06048c156bb8cd422d29848e6d38fb26a7b39f6f7fd92eccf2a6ed1ce003c6  app/src/main/assets/models_v3/voxlock/enroll.onnx
df61a9d0062b0adbcf1182302b1eb8b815f15ac47ea4923e8e164c1aff64121d  app/src/main/assets/models_v3/voxlock/chunk_int8.onnx
EOF

sha256sum -c /tmp/bundled_std.sha256
rm -f /tmp/bundled_std.sha256
du -sh "$DEST"
