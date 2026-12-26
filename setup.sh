#!/usr/bin/env bash
# Fetches what the build needs but git does not hold: the sherpa-onnx AAR and the speech models (~330 MB, one per
# spoken language), checked by
# size + SHA-256. The models go into ./models (the Mac app and tools/mac-e2e take them from there) and are copied into
# app/src/main/assets/models, so the APK carries them.
#   ./setup.sh
# Set HTTPS_PROXY if GitHub / Hugging Face need a proxy.
set -euo pipefail
cd "$(dirname "$0")"

SHERPA=1.13.8
GH=https://github.com/k2-fsa/sherpa-onnx/releases/download
# one model per spoken language, so a session hears only the one the user chose (ReazonSpeech ja-en drifts into the
# other language on a stretch it misheard, see docs/asr.md)
ASR_EN=https://huggingface.co/csukuangfj/reazonspeech-k2-v2-ja-en/resolve/12b44671ff48b9aed622551d64e02fea9a2cf870
ASR_JA=https://huggingface.co/csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17/resolve/2365baeacb507f821a0c8120fcee3d484dba7a07
ASR_WHISPER_EN=https://huggingface.co/csukuangfj/sherpa-onnx-whisper-base.en/resolve/59eea950fc76df2453efb57e6c0fd334548e8ffe
ASR_ZH=https://huggingface.co/csukuangfj/sherpa-onnx-paraformer-zh-small-2024-03-09/resolve/63ddc3cd0f2810b68289a7b3876e62ef5d53d6df
ASR_KO=https://huggingface.co/k2-fsa/sherpa-onnx-zipformer-korean-2024-06-24/resolve/4eecf29bd7799383116985ee57ec79239dbab8b4

fetch() { [ -s "$2" ] || { echo "↓ $2"; curl -fL --retry 3 -o "$2.part" "$1" && mv "$2.part" "$2"; }; }

# path in models/, official URL, size, SHA-256
MODELS=(
  "asr/ja-en/encoder.int8.onnx $ASR_EN/encoder-epoch-35-avg-1.int8.onnx 70876409 ead1579e118b821a767242a8eb9272634b0e63ba16f8dfc4d126732406eae268"
  "asr/ja-en/decoder.onnx $ASR_EN/decoder-epoch-35-avg-1.onnx 5165084 90b60985672df5023e187e9d25aa2dc93abc4286bfacf71a35a78a6b76d88df5"
  "asr/ja-en/joiner.int8.onnx $ASR_EN/joiner-epoch-35-avg-1.int8.onnx 1033417 c7f4ba40a8ae307a6c30b5c06e2570add04466bcb45bab62699f0ec5d00ed495"
  "asr/ja-en/tokens.txt $ASR_EN/tokens.txt 26631 144f8a4f639373a1bdf7eabb2437482ef64b0cc5db24ad27cce65f293e4faa24"
  "asr/ja/model.int8.onnx $ASR_JA/model.int8.onnx 239233841 c71f0ce00bec95b07744e116345e33d8cbbe08cef896382cf907bf4b51a2cd51"
  "asr/ja/tokens.txt $ASR_JA/tokens.txt 315894 f449eb28dc567533d7fa59be34e2abca8784f771850c78a47fb731a31429a1dc"
  "asr/en/encoder.int8.onnx $ASR_WHISPER_EN/base.en-encoder.int8.onnx 29120534 ef6b936f4c9b1d90a3b68634b60c4ed8576b26172b33c2535ec0e933c9edb823"
  "asr/en/decoder.int8.onnx $ASR_WHISPER_EN/base.en-decoder.int8.onnx 130669978 f7162ad6db2dbef16cfaeaa7f945b9d7dd9c1b8d472f6aca82f2273d185e4d41"
  "asr/en/tokens.txt $ASR_WHISPER_EN/base.en-tokens.txt 835554 306cd27f03c1a714eca7108e03d66b7dc042abe8c258b44c199a7ed9838dd930"
  "asr/zh/model.int8.onnx $ASR_ZH/model.int8.onnx 81828675 3ef6c19369b912f7caf3cef8e545c5ccd1a33d9d7ec792a46668dc41c4b229ec"
  "asr/zh/tokens.txt $ASR_ZH/tokens.txt 75352 4b2d964e18b9cf139b473003b6698fb2ed9a2a5ec55b93daa677b28f578897aa"
  "asr/ko/encoder.int8.onnx $ASR_KO/encoder-epoch-99-avg-1.int8.onnx 70784728 8b196d723421a0513c98ec25da2c43420c029e817f5e4a90b29ff80291c0af2b"
  "asr/ko/decoder.int8.onnx $ASR_KO/decoder-epoch-99-avg-1.int8.onnx 2844692 2cc8c04ea080a657c18ebc59702e6b049cef08163eba5d68ac5bf707925cb0fb"
  "asr/ko/joiner.int8.onnx $ASR_KO/joiner-epoch-99-avg-1.int8.onnx 2581421 eb654db1ea2cc9d63474855f65958b6059084692a9f2eb4f3812aceb1e416a20"
  "asr/ko/tokens.txt $ASR_KO/tokens.txt 60246 016bdf0965029263b7ad01b742366ee542ef0bef38261510e8176ff6f2e9e668"
  "vad/silero_vad.onnx $GH/asr-models/silero_vad.onnx 643854 9e2449e1087496d8d4caba907f23e0bd3f78d91fa552479bb9c23ac09cbb1fd6"
)
# shasum on the Mac, sha256sum in Git Bash on Windows (tools/win-app)
sha() { if command -v shasum >/dev/null; then shasum -a 256 "$1"; else sha256sum "$1"; fi; }
ok() { [ "$(wc -c < "$1" | tr -d ' ')" = "$2" ] && [ "$(sha "$1" | cut -d' ' -f1)" = "$3" ]; }

mkdir -p app/libs models/asr/ja-en models/asr/ja models/asr/en models/asr/zh models/asr/ko models/vad
# the build that links onnxruntime into libsherpa-onnx-jni.so: one 24 MB library instead of 22 + 4.8 MB
fetch "$GH/v$SHERPA/sherpa-onnx-static-link-onnxruntime-$SHERPA.aar" "app/libs/sherpa-onnx-static-link-onnxruntime-$SHERPA.aar"

for m in "${MODELS[@]}"; do
  read -r path url size sha <<< "$m"
  f="models/$path"
  if [ -s "$f" ] && ok "$f" "$size" "$sha"; then continue; fi
  echo "↓ $f"
  curl -fL --retry 3 -o "$f.part" "$url"
  ok "$f.part" "$size" "$sha" || { echo "✗ $f: wrong size or checksum" >&2; exit 1; }
  mv "$f.part" "$f"
done

# the models' licences travel with them (ReazonSpeech and Whisper: Apache-2.0, Silero VAD: MIT)
fetch https://www.apache.org/licenses/LICENSE-2.0.txt models/asr/LICENSE
fetch https://raw.githubusercontent.com/snakers4/silero-vad/1e261b036686cd0017d500ee96acd1c4ba572a9d/LICENSE models/vad/LICENSE

A=app/src/main/assets/models
mkdir -p "$A/asr/ja-en" "$A/asr/ja" "$A/asr/en" "$A/asr/zh" "$A/asr/ko" "$A/vad"
for path in $(for m in "${MODELS[@]}"; do echo "${m%% *}"; done) asr/LICENSE vad/LICENSE; do
  cmp -s "models/$path" "$A/$path" || cp "models/$path" "$A/$path"
done
echo "models ready: models/ and $A"
