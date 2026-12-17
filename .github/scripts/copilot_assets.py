"""CR-V co-pilot voice assets (crv-apk.yml, before Gradle). In: ~/copilot-dl/{kokoro tarball dir, voices-v1.0.bin}.
Out: app/src/main/assets/copilot/ = model/ (Kokoro int8, voices.bin with OUR voice in slot 0, espeak data, lexicon…),
config.txt, bank/ (pre-rendered fixed lines, 16-bit PCM, made with the same engine and voice as the stereo)."""
import os, sys, shutil, subprocess, numpy as np
DL = os.path.expanduser("~/copilot-dl"); SRC = f"{DL}/kokoro-int8-multi-lang-v1_0"
OUT = "app/src/main/assets/copilot"; VERSION = "1"
DEPTH, SPEED_SAY, SPEED_NAV = 0.86, 0.86, 0.95
shutil.rmtree(OUT, ignore_errors=True); os.makedirs(f"{OUT}/model"); os.makedirs(f"{OUT}/bank")
names = np.load(f"{DL}/voices-v1.0.bin")
blend = (0.55 * names["am_onyx"] + 0.45 * names["am_fenrir"]).reshape(510, 256).astype(np.float32)
full = np.fromfile(f"{SRC}/voices.bin", np.float32).reshape(-1, 510, 256).copy()
assert np.allclose(full[17], names["am_onyx"].reshape(510, 256), atol=1e-5), "voices.bin order changed"
full[0] = blend
M = f"{OUT}/model"
full.tofile(f"{M}/voices.bin")
for f in ["model.int8.onnx", "tokens.txt", "lexicon-us-en.txt", "LICENSE"]: shutil.copy(f"{SRC}/{f}", M)
shutil.copytree(f"{SRC}/espeak-ng-data", f"{M}/espeak-ng-data")
test = '''
import sys, sherpa_onnx as so
M, lex, dictdir = sys.argv[1], sys.argv[2], sys.argv[3]
cfg = so.OfflineTtsConfig(model=so.OfflineTtsModelConfig(kokoro=so.OfflineTtsKokoroModelConfig(
  model=M+"/model.int8.onnx", voices=M+"/voices.bin", tokens=M+"/tokens.txt", data_dir=M+"/espeak-ng-data",
  dict_dir=(M+"/"+dictdir) if dictdir else "", lexicon=",".join(M+"/"+x for x in lex.split(",") if x)), num_threads=2))
a = so.OfflineTts(cfg).generate("In a quarter mile, turn right onto North Washington Street.", sid=0, speed=1.1)
assert len(a.samples) > 24000, "too short"; print("OK")
'''
open("/tmp/cp_test.py", "w").write(test)
def works(lex, d): return subprocess.run([sys.executable, "/tmp/cp_test.py", M, lex, d], capture_output=True, text=True).stdout.strip() == "OK"
lex, d = "lexicon-us-en.txt", ""
if not works(lex, d):
    shutil.copytree(f"{SRC}/dict", f"{M}/dict"); shutil.copy(f"{SRC}/lexicon-zh.txt", M)
    for f in os.listdir(SRC):
        if f.endswith(".fst"): shutil.copy(f"{SRC}/{f}", M)
    lex, d = "lexicon-us-en.txt,lexicon-zh.txt", "dict"
    assert works(lex, d), "the co-pilot voice does not load"
print("setup:", lex, d or "(no dict)")
open(f"{OUT}/config.txt", "w").write(f"version={VERSION}\nlexicon={lex}\ndict={d}\nlang=\nvoice=0.55 am_onyx + 0.45 am_fenrir (Kokoro v1.0, Apache-2.0)\n")
# pre-rendered lines: same text as CoPilot.java (personality + the three samples)
import sherpa_onnx as so
tts = so.OfflineTts(so.OfflineTtsConfig(model=so.OfflineTtsModelConfig(kokoro=so.OfflineTtsKokoroModelConfig(
    model=f"{M}/model.int8.onnx", voices=f"{M}/voices.bin", tokens=f"{M}/tokens.txt", data_dir=f"{M}/espeak-ng-data",
    dict_dir=f"{M}/{d}" if d else "", lexicon=",".join(f"{M}/{x}" for x in lex.split(","))), num_threads=2)))
SAY = ["Route locked. Moving out.", "Course set. Eyes forward.", "Systems green. Let's go.",
       "Missed it. New route plotted.", "Change of plans. I've got another way.", "Detour. Adjusting course.",
       "Objective reached. Good work.", "We're here. Stand down.", "Destination secured.",
       "Contact ahead. Slow traffic.", "Ease off. Speed zone.", "Holding course.", "Long stretch ahead. I'll call the next turn.",
       "Copy that.", "Stay sharp."]
NAV = ["In a quarter mile, turn right onto North Washington Street.", "In five hundred feet, turn left onto Dover Street.",
       "Talbot Health Center, on your right."]
# every distance phrase the co-pilot can say (same words as CoPilot.distWords), so only the turn part is made live
ONES = "zero one two three four five six seven eight nine ten eleven twelve thirteen fourteen fifteen sixteen seventeen eighteen nineteen".split()
TENS = ["", "", "twenty", "thirty", "forty", "fifty", "sixty", "seventy", "eighty", "ninety"]
def num(v):
    if v < 20: return ONES[v]
    if v < 100: return TENS[v // 10] + (" " + ONES[v % 10] if v % 10 else "")
    if v < 1000: return ONES[v // 100] + " hundred" + (" " + num(v % 100) if v % 100 else "")
    return num(v // 1000) + " thousand" + (" " + num(v % 1000) if v % 1000 else "")
DIST = [f"{num(f)} feet" for f in [50, 100, 150] + list(range(200, 1001, 100))]
DIST += ["a quarter mile", "half a mile", "three quarters of a mile", "a mile"]
DIST += [f"{num(w)} and a half miles" for w in range(1, 10)] + [f"{num(w)} miles" for w in range(2, 31)]
NAV += [f"In {d}," for d in DIST]
def trim(a):
    nz = np.where(np.abs(a) >= 0.01)[0]
    if not len(nz): return a[:0]
    return a[max(0, nz[0] - 600): min(len(a), nz[-1] + 1201)]
idx = []
for i, (t, sp) in enumerate([(x, SPEED_SAY) for x in SAY] + [(x, SPEED_NAV) for x in NAV]):
    g = tts.generate(t, sid=0, speed=sp / DEPTH)
    a = trim(np.asarray(g.samples, np.float32))
    np.clip(a * 32768, -32767, 32767).astype("<i2").tofile(f"{OUT}/bank/{i:02d}.pcm")
    idx.append(f"{i:02d}.pcm\t{t}")
    print(f"bank {i:02d}: {len(a)/g.sample_rate:.2f}s  {t}")
open(f"{OUT}/bank/index.txt", "w").write(f"rate={tts.sample_rate}\n" + "\n".join(idx) + "\n")
print(subprocess.run(["du", "-sh", OUT], capture_output=True, text=True).stdout)
