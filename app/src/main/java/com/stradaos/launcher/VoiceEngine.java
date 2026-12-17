package com.stradaos.launcher;

/**
 * CR-V co-pilot: the offline voice engine behind {@link CoPilot}. The real one (KokoroEngine, src/copilot/java) is only
 * compiled when the build has the sherpa-onnx library, and is loaded by name, so builds without it still work and
 * simply use the system voice.
 */
abstract class VoiceEngine {
    /** Loads the model from a folder on disk. Throws if anything is missing. */
    abstract void load(String dir, String lexicon, String dict, String lang, int threads) throws Exception;

    /** Synthesizes one line. Returns mono float samples at {@link #sampleRate()}. */
    abstract float[] synth(String text, float speed);

    abstract int sampleRate();

    static VoiceEngine create() {
        try {
            return (VoiceEngine) Class.forName("com.stradaos.launcher.KokoroEngine").newInstance();
        } catch (Throwable e) {
            return null;
        }
    }
}
