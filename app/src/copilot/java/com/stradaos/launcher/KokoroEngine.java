package com.stradaos.launcher;

import com.k2fsa.sherpa.onnx.GeneratedAudio;
import com.k2fsa.sherpa.onnx.OfflineTts;
import com.k2fsa.sherpa.onnx.OfflineTtsConfig;
import com.k2fsa.sherpa.onnx.OfflineTtsKokoroModelConfig;
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig;

/** Kokoro (Apache-2.0) through sherpa-onnx: our co-pilot voice is speaker 0 of voices.bin (a blend made at build time). */
final class KokoroEngine extends VoiceEngine {
    private OfflineTts tts;
    private int sr = 24000;

    @Override void load(String dir, String lexicon, String dict, String lang, int threads) {
        OfflineTtsKokoroModelConfig k = new OfflineTtsKokoroModelConfig();
        k.setModel(dir + "/model.int8.onnx");
        k.setVoices(dir + "/voices.bin");
        k.setTokens(dir + "/tokens.txt");
        k.setDataDir(dir + "/espeak-ng-data");
        StringBuilder lx = new StringBuilder();
        for (String f : lexicon.split(",")) if (f.trim().length() > 0) lx.append(lx.length() > 0 ? "," : "").append(dir).append('/').append(f.trim());
        k.setLexicon(lx.toString());
        k.setDictDir(dict.length() > 0 ? dir + "/" + dict : "");
        if (lang.length() > 0) k.setLang(lang);
        OfflineTtsModelConfig m = new OfflineTtsModelConfig();
        m.setKokoro(k);
        m.setNumThreads(threads);
        m.setDebug(false);
        m.setProvider("cpu");
        OfflineTtsConfig c = new OfflineTtsConfig();
        c.setModel(m);
        c.setMaxNumSentences(1);
        tts = new OfflineTts(null, c);
        sr = tts.sampleRate();
    }

    @Override float[] synth(String text, float speed) {
        GeneratedAudio a = tts.generate(text, 0, speed);
        sr = a.getSampleRate();
        return a.getSamples();
    }

    @Override int sampleRate() { return sr; }
}
