#!/bin/bash
set -x
mkdir -p probe && cd probe
gh api "repos/k2-fsa/sherpa-onnx/releases?per_page=30" -q '.[] | .tag_name+" "+([.assets[].name|select(test("\\.aar$"))]|join(","))' > releases.txt
REL=$(grep -E "^v[0-9.]+ .*sherpa-onnx-[0-9.]+\.aar" releases.txt | head -1)
TAG=${REL%% *}; AARN=$(echo "$REL" | grep -oE "sherpa-onnx-[0-9.]+\.aar" | head -1)
echo "TAG=$TAG AAR=$AARN" > info.txt
curl -fsSL -o sherpa.aar "https://github.com/k2-fsa/sherpa-onnx/releases/download/$TAG/$AARN"; ls -la sherpa.aar >> info.txt
mkdir aar && (cd aar && unzip -q ../sherpa.aar) && (cd aar && find . -type f -exec ls -la {} \;) >> info.txt
grep -o 'minSdkVersion="[0-9]*"' aar/AndroidManifest.xml >> info.txt; cat aar/AndroidManifest.xml >> info.txt
mkdir cls && (cd cls && unzip -q ../aar/classes.jar) && find cls -name "*Tts*" >> info.txt
for c in OfflineTts OfflineTtsConfig OfflineTtsModelConfig OfflineTtsKokoroModelConfig GeneratedAudio; do javap -p -cp cls com.k2fsa.sherpa.onnx.$c >> api.txt 2>&1; done
javap -v -cp cls com.k2fsa.sherpa.onnx.OfflineTts | grep -i "kotlin\|Metadata" | head -3 >> api.txt
curl -fsSL -o m.tar.bz2 https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/kokoro-int8-multi-lang-v1_0.tar.bz2 && tar xjf m.tar.bz2
D=kokoro-int8-multi-lang-v1_0; du -sh $D/* $D/espeak-ng-data/* 2>/dev/null | sort -h | tail -25 >> info.txt
cd .. && python .github/voice-lab/probe_voice.py probe/$D 2>&1 | tee probe/voice.txt
