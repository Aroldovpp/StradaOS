import sys, os, time, subprocess, re, numpy as np, soundfile as sf
D = sys.argv[1].rstrip("/")
names = np.load("voices-v1.0.bin")               # kokoro-onnx file: named voices
raw = np.fromfile(f"{D}/voices.bin", dtype=np.float32)
n = raw.size // (510 * 256); slots = raw.reshape(n, 510, 256)
print("sherpa slots:", n)
mapping = {}
for i in range(n):
    for nm in names.files:
        v = names[nm].reshape(510, 256)
        if np.allclose(v, slots[i], atol=1e-5): mapping[i] = nm
print("mapping:", mapping)
blend = (0.55 * names["am_onyx"] + 0.45 * names["am_fenrir"]).reshape(510, 256).astype(np.float32)
slots[0] = blend; slots.astype(np.float32).tofile(f"{D}/voices-copilot.bin")
import sherpa_onnx as so
files = os.listdir(D); print("files:", files)
lex = ",".join(f"{D}/{f}" for f in ["lexicon-us-en.txt", "lexicon-zh.txt"] if f in files)
cfg = so.OfflineTtsConfig(model=so.OfflineTtsModelConfig(kokoro=so.OfflineTtsKokoroModelConfig(
    model=f"{D}/" + [f for f in files if f.endswith(".onnx")][0], voices=f"{D}/voices-copilot.bin", tokens=f"{D}/tokens.txt",
    data_dir=f"{D}/espeak-ng-data", dict_dir=f"{D}/dict" if "dict" in files else "", lexicon=lex), num_threads=2), max_num_sentences=1)
tts = so.OfflineTts(cfg); print("sample rate", tts.sample_rate, "speakers", tts.num_speakers)
DEPTH = 0.86
lines = {"turn": ["Route locked. Moving out.", "In a quarter mile, turn right onto North Washington Street."],
         "reroute": ["Missed it. New route plotted.", "In five hundred feet, turn left onto Dover Street."],
         "arrival": ["Talbot Health Center, on your right.", "Objective reached. Good work."]}
os.makedirs("probe/clips", exist_ok=True)
for k, ls in lines.items():
    parts = []
    for i, t in enumerate(ls):
        t0 = time.time(); a = tts.generate(t, sid=0, speed=(0.86 if i == 0 and k != "arrival" else 0.95) / DEPTH)
        s = np.array(a.samples, dtype=np.float32); el = time.time() - t0
        print(f"{k}: '{t}' {len(s)/a.sample_rate:.2f}s audio in {el:.2f}s")
        parts += [s, np.zeros(int(a.sample_rate * 0.42 * DEPTH), np.float32)]
    sf.write(f"probe/clips/{k}-raw.wav", np.concatenate(parts), a.sample_rate)
    subprocess.run(["ffmpeg", "-loglevel", "error", "-y", "-i", f"probe/clips/{k}-raw.wav", "-af",
                    f"asetrate={int(a.sample_rate*DEPTH)},aresample=44100,highpass=f=150,lowpass=f=5200,loudnorm=I=-16",
                    f"probe/clips/{k}.mp3"], check=True)
