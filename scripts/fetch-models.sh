#!/bin/bash
# Downloads the speaker-verification runtime and models (not stored in git).
#  - sherpa-onnx Android library (Apache-2.0): https://github.com/k2-fsa/sherpa-onnx
#  - silero VAD (MIT), WeSpeaker ResNet34 speaker embedding model (Apache-2.0)
#  - test recordings from the sherpa-onnx speaker-recognition release (androidTest only)
set -euo pipefail
cd "$(dirname "$0")/.."
V=2.0.3
B=https://github.com/k2-fsa/sherpa-onnx/releases/download
get() { [ -s "$2" ] || { echo "download $1"; curl -fsSL --retry 3 -o "$2" "$1"; }; }
mkdir -p app/libs app/src/main/assets app/src/androidTest/assets
get "$B/v$V/sherpa-onnx-static-link-onnxruntime-$V.aar" app/libs/sherpa-onnx.aar
get "$B/asr-models/silero_vad.onnx" app/src/main/assets/silero_vad.onnx
get "$B/speaker-recongition-models/3dspeaker_speech_campplus_sv_zh_en_16k-common_advanced.onnx" app/src/main/assets/3dspeaker_speech_campplus_sv_zh_en_16k-common_advanced.onnx
for w in fangjun-sr-1 fangjun-sr-2 fangjun-sr-3 fangjun-test-sr-1 fangjun-test-sr-2 leijun-sr-1 leijun-test-sr-1 leijun-test-sr-2 liudehua-test-sr-1; do
  get "$B/speaker-recongition-models/$w.wav" "app/src/androidTest/assets/$w.wav"
done
# Candidate models, compared by the androidTest ModelBenchmark (test APK only).
if [ "${BENCH_MODELS:-0}" = 1 ]; then
  for m in wespeaker_en_voxceleb_resnet34 wespeaker_en_voxceleb_CAM++ 3dspeaker_speech_campplus_sv_en_voxceleb_16k \
           3dspeaker_speech_eres2net_sv_en_voxceleb_16k nemo_en_titanet_small 3dspeaker_speech_campplus_sv_zh_en_16k-common_advanced; do
    get "$B/speaker-recongition-models/$m.onnx" "app/src/androidTest/assets/bench-$m.onnx"
  done
fi
# If the AAR doesn't ship the Kotlin API classes, add the matching sources.
if ! unzip -p app/libs/sherpa-onnx.aar classes.jar 2>/dev/null | python3 -c "import sys,zipfile,io; z=zipfile.ZipFile(io.BytesIO(sys.stdin.buffer.read())); sys.exit(0 if any(n.startswith('com/k2fsa/sherpa/onnx/Vad') for n in z.namelist()) else 1)"; then
  echo "AAR has no Kotlin API classes: fetching sources"
  D=app/src/main/java/com/k2fsa/sherpa/onnx
  mkdir -p $D
  for f in Speaker.kt SpeakerEmbeddingExtractorConfig.kt Vad.kt OnlineStream.kt; do
    get "https://raw.githubusercontent.com/k2-fsa/sherpa-onnx/v$V/sherpa-onnx/kotlin-api/$f" "$D/$f"
  done
fi
unzip -l app/libs/sherpa-onnx.aar | grep -E "\.so|classes.jar" | head -20
