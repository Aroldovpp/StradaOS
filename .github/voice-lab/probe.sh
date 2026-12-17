#!/bin/bash
# Finds the sherpa-onnx Android library + Kokoro model, checks the API, builds our co-pilot voice slot, renders with
# the same engine the stereo will run. Everything goes to probe/.
set -x
mkdir -p probe && cd probe
TAG=$(gh api repos/k2-fsa/sherpa-onnx/releases/latest -q .tag_name); echo "TAG=$TAG" > info.txt
gh api repos/k2-fsa/sherpa-onnx/releases/latest -q '.assets[] | .name+" "+(.size|tostring)' | grep -i -E "\.aar|android" >> info.txt
AAR=$(gh api repos/k2-fsa/sherpa-onnx/releases/latest -q '.assets[] | select(.name|test("^sherpa-onnx-[0-9.]+\\.aar$")) | .browser_download_url' | head -1)
echo "AAR=$AAR" >> info.txt
curl -fsSL -o sherpa.aar "$AAR" && mkdir aar && (cd aar && unzip -q ../sherpa.aar) && find aar -type f | xargs ls -la >> info.txt
grep -o 'minSdkVersion="[0-9]*"' aar/AndroidManifest.xml >> info.txt
mkdir cls && (cd cls && unzip -q ../aar/classes.jar)
for c in OfflineTts OfflineTtsConfig OfflineTtsModelConfig OfflineTtsKokoroModelConfig GeneratedAudio; do javap -p -cp cls com.k2fsa.sherpa.onnx.$c >> api.txt 2>&1; done
gh api repos/k2-fsa/sherpa-onnx/releases/tags/tts-models -q '.assets[] | select(.name|test("kokoro")) | .name+" "+(.size|tostring)' > models.txt
M=$(grep -o "^kokoro-int8-multi-lang-v1_0.tar.bz2" models.txt || true); [ -z "$M" ] && M=kokoro-multi-lang-v1_0.tar.bz2
echo "MODEL=$M" >> info.txt
curl -fsSL -o m.tar.bz2 "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/$M" && tar xjf m.tar.bz2
D=$(ls -d kokoro*/ | head -1); echo "DIR=$D" >> info.txt
du -sh $D $D/* >> info.txt
cd ..
python .github/voice-lab/probe_voice.py probe/$D 2>&1 | tee probe/voice.txt
