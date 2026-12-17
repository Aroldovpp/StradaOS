"""After the emulator run: listens to the co-pilot audio the app itself produced (speech-to-text), checks level and
clipping, appends PASS/FAIL to crvtest/results.txt and makes mp3 copies to hear. Exit 1 if anything fails."""
import os, re, sys, subprocess, numpy as np, soundfile as sf
from faster_whisper import WhisperModel
V = "crvtest/voice"; R = open("crvtest/results.txt", "a"); fails = 0
EXPECT = {"radio-turn": ["route locked", "quarter mile", "turn right", "washington street"],
          "radio-reroute": ["new route", "five hundred feet", "turn left", "dover street"],
          "radio-arrival": ["health center", "on your right", "objective"],
          "clean-live": ["nine hundred feet", "turn left", "dover road", "third street"]}
def norm(t):
    t = t.lower().replace("500", "five hundred").replace("900", "nine hundred").replace("3rd", "third").replace("1/4", "quarter")
    return re.sub(r"\s+", " ", re.sub(r"[^a-z ]+", " ", t)).strip()
asr = WhisperModel("base.en", device="cpu", compute_type="int8")
for name, words in EXPECT.items():
    f = f"{V}/{name}.wav"
    if not os.path.exists(f) or os.path.getsize(f) < 40000:
        R.write(f"FAIL  voice «{name}»: no audio recorded\n"); fails += 1; continue
    a, sr = sf.read(f)
    peak = 20 * np.log10(max(1e-9, np.abs(a).max())); act = a[np.abs(a) > 0.01]
    rms = 20 * np.log10(max(1e-9, np.sqrt(np.mean(act ** 2)))) if len(act) else -99
    heard = " ".join(s.text.strip() for s in asr.transcribe(f, beam_size=5, language="en")[0])
    miss = [w for w in words if w not in norm(heard)]
    ok = not miss and peak <= -1.0 and -24 <= rms <= -12
    R.write(f"{'PASS' if ok else 'FAIL'}  voice «{name}» understood: «{heard}»" + (f" missing {miss}" if miss else "")
            + f" · {len(a)/sr:.1f} s · peak {peak:.1f} dBFS · speech level {rms:.1f} dBFS\n")
    fails += 0 if ok else 1
    subprocess.run(["ffmpeg", "-loglevel", "error", "-y", "-i", f, "-ar", "44100", "-codec:a", "libmp3lame", "-b:a", "160k", f"{V}/{name}.mp3"])
R.close(); print(open("crvtest/results.txt").read()); sys.exit(1 if fails else 0)
