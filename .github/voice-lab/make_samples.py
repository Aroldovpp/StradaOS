"""CR-V co-pilot voice lab. Renders candidate voices with Kokoro (Apache-2.0, runs offline on-device through ONNX),
applies the co-pilot treatment the stereo will use, and checks every clip: speech-to-text (are the street, distance
and maneuver understood?), pitch, loudness, clipping, speed. Output: out/*.mp3, out/*.png spectrograms, out/report.md"""
import json, os, re, subprocess, sys, time
import numpy as np, soundfile as sf
from kokoro_onnx import Kokoro

OUT = "out"; os.makedirs(OUT, exist_ok=True)
k = Kokoro("kokoro-v1.0.int8.onnx", "voices-v1.0.bin")

def vec(name): return k.get_voice_style(name)
CLEAN = ("highpass=f=70,bass=g=3:f=140,equalizer=f=3000:t=q:w=1.2:g=2.5,"
         "acompressor=threshold=-20dB:ratio=3:attack=5:release=120:makeup=2,aecho=0.85:0.6:14|27:0.10|0.06,loudnorm=I=-16:TP=-1.5:LRA=7")
COMMS = ("highpass=f=150,lowpass=f=5200,bass=g=2:f=180,equalizer=f=1700:t=q:w=1:g=3,equalizer=f=3200:t=q:w=1.4:g=2,"
         "acompressor=threshold=-24dB:ratio=5:attack=3:release=90:makeup=4,volume=3dB,asoftclip=type=tanh,"
         "aecho=0.9:0.5:7|13:0.18|0.10,loudnorm=I=-16:TP=-1.5:LRA=6")
BLEND = lambda: 0.55 * vec("am_onyx") + 0.45 * vec("am_fenrir")
VOICES = [  # id, label, lang, style, depth, fx
    ("F", "Soldier co-pilot, helmet radio", "en-us", BLEND, 0.86, COMMS),
    ("G", "Soldier co-pilot, clean", "en-us", BLEND, 0.86, CLEAN),
    ("H", "Soldier co-pilot, extra gravel + radio", "en-us", lambda: 0.7 * vec("am_fenrir") + 0.3 * vec("am_onyx"), 0.84, COMMS),
]
# (text, kind) — kind "say" = personality line (slower), "nav" = instruction (clear, normal pace)
SAMPLES = {
    "1-turn": [("Route locked. Moving out.", "say"), ("In a quarter mile, turn right onto North Washington Street.", "nav")],
    "2-reroute": [("Missed it. New route plotted.", "say"), ("In five hundred feet, turn left onto Dover Street.", "nav")],
    "3-arrival": [("Talbot Health Center, on your right.", "nav"), ("Objective reached. Good work.", "say")],
}
MUST = {"1-turn": ["route locked", "quarter mile", "turn right", "north washington street"],
        "2-reroute": ["new route", "five hundred feet", "turn left", "dover street"],
        "3-arrival": ["talbot health center", "on your right", "objective"]}
DEPTH = 0.92          # play 8% slower after synthesizing 8% faster: ~1.4 semitones deeper, same timing (same trick on the stereo)
SPEED = {"say": 0.86, "nav": 0.95}
GAP = 0.42            # seconds between sentences
FX = ("highpass=f=70,bass=g=3:f=140,equalizer=f=3000:t=q:w=1.2:g=2.5,"
      "acompressor=threshold=-20dB:ratio=3:attack=5:release=120:makeup=2,"
      "aecho=0.85:0.6:14|27:0.10|0.06,loudnorm=I=-16:TP=-1.5:LRA=7")

def ff(args): subprocess.run(["ffmpeg", "-hide_banner", "-loglevel", "error", "-y"] + args, check=True)

def render(style, lang, lines, raw, DEPTH):
    parts, sr, t0, dur = [], 24000, time.time(), 0.0
    for text, kind in lines:
        a, sr = k.create(text, voice=style, speed=SPEED[kind] / DEPTH, lang=lang)
        a = np.asarray(a, dtype=np.float32)
        nz = np.where(np.abs(a) > 0.01)[0]                      # trim engine silence so our gaps set the timing
        if len(nz): a = a[max(0, nz[0] - 600): nz[-1] + 1200]
        parts += [a, np.zeros(int(sr * GAP * DEPTH), np.float32)]
    a = np.concatenate(parts[:-1]); sf.write(raw, a, sr)
    return sr, time.time() - t0, len(a) / sr / DEPTH

def treat(raw, sr, wav, DEPTH, FX):
    ff(["-i", raw, "-af", f"asetrate={int(sr * DEPTH)},aresample=44100," + FX, "-ar", "44100", wav])

def f0_median(wav):
    a, sr = sf.read(wav); a = a if a.ndim == 1 else a.mean(1)
    n, hop, out = int(0.04 * sr), int(0.01 * sr), []
    for i in range(0, len(a) - n, hop):
        fr = a[i:i + n] * np.hanning(n)
        if np.sqrt(np.mean(fr ** 2)) < 0.03: continue
        ac = np.correlate(fr, fr, "full")[n - 1:]
        lo, hi = int(sr / 300), int(sr / 60)
        j = lo + int(np.argmax(ac[lo:hi]))
        if ac[j] > 0.45 * ac[0]: out.append(sr / j)
    return float(np.median(out)) if out else 0.0

def loudness(wav):
    r = subprocess.run(["ffmpeg", "-hide_banner", "-i", wav, "-af", "ebur128=peak=true", "-f", "null", "-"],
                       capture_output=True, text=True).stderr
    I = re.findall(r"I:\s+(-?[\d.]+) LUFS", r); P = re.findall(r"Peak:\s+(-?[\d.]+) dBFS", r)
    return float(I[-1]) if I else None, float(P[-1]) if P else None

from faster_whisper import WhisperModel
asr = WhisperModel("base.en", device="cpu", compute_type="int8")
def hear(wav):
    segs, _ = asr.transcribe(wav, beam_size=5, language="en")
    return " ".join(s.text.strip() for s in segs)
def norm(t):
    t = t.lower().replace("500", "five hundred").replace("1/4", "quarter").replace("st.", "street")
    return re.sub(r"[^a-z ]+", " ", re.sub(r"\s+", " ", t))

report, results = [], {}
for vid, label, lang, mk, depth, fx in VOICES:
    style = mk(); clips = []
    for sid, lines in SAMPLES.items():
        raw, wav = f"{OUT}/raw-{vid}-{sid}.wav", f"{OUT}/{vid}-{sid}.wav"
        sr, secs, dur = render(style, lang, lines, raw, depth); treat(raw, sr, wav, depth, fx)
        heard = hear(wav); miss = [w for w in MUST[sid] if w not in " ".join(norm(heard).split())]
        I, P = loudness(wav); f0 = f0_median(wav)
        results[f"{vid}-{sid}"] = dict(heard=heard, missing=miss, lufs=I, peak=P, f0=round(f0), secs=round(dur, 2),
                                       synth_rtf=round(secs / dur, 3))
        clips.append(wav)
        ff(["-i", wav, "-codec:a", "libmp3lame", "-b:a", "160k", f"{OUT}/{vid}-{sid}.mp3"])
    # one file per voice: the three samples back to back
    ff(["-f", "lavfi", "-t", "1.0", "-i", "anullsrc=r=44100:cl=mono"] + sum([["-i", c] for c in clips], []) +
       ["-filter_complex", "[1][0][2][0][3]concat=n=5:v=0:a=1", "-codec:a", "libmp3lame", "-b:a", "160k",
        f"{OUT}/Copilot-{vid}.mp3"])
    ff(["-i", f"{OUT}/Copilot-{vid}.mp3", "-lavfi", "showspectrumpic=s=1000x300:legend=0:scale=log", f"{OUT}/Copilot-{vid}.png"])
    report.append(f"## {vid} — {label}")
    for sid in SAMPLES:
        r = results[f"{vid}-{sid}"]
        report.append(f"- {sid}: heard «{r['heard']}» · missing {r['missing'] or 'nothing'} · pitch {r['f0']} Hz · "
                      f"{r['lufs']} LUFS, peak {r['peak']} dBFS · {r['secs']} s · synth {r['synth_rtf']}× real time")
    report.append("")
for f in os.listdir(OUT):
    if f.startswith("raw-") or f.endswith(".wav"): os.remove(os.path.join(OUT, f))
open(f"{OUT}/report.md", "w").write("# Co-pilot voice samples\n\n" + "\n".join(report))
json.dump(results, open(f"{OUT}/results.json", "w"), indent=1)
print("\n".join(report))
bad = [k2 for k2, r in results.items() if r["missing"] or (r["peak"] or 0) > -1.0]
print("PROBLEMS:", bad or "none")
