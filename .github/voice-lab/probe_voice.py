# which slim setups does sherpa accept? (1-voice voices.bin, no Chinese dict/lexicon); each in its own process
import sys, os, subprocess, numpy as np
D = sys.argv[1]
names = np.load("voices-v1.0.bin")
blend = (0.55 * names["am_onyx"] + 0.45 * names["am_fenrir"]).reshape(1, 510, 256).astype(np.float32)
blend.tofile(f"{D}/voices-one.bin")
full = np.fromfile(f"{D}/voices.bin", np.float32).reshape(-1, 510, 256).copy(); full[0] = blend[0]; full.tofile(f"{D}/voices-full.bin")
code = '''
import sys, time, sherpa_onnx as so, numpy as np
D, voices, dictdir, lex = sys.argv[1:5]
cfg = so.OfflineTtsConfig(model=so.OfflineTtsModelConfig(kokoro=so.OfflineTtsKokoroModelConfig(
  model=D+"/model.int8.onnx", voices=D+"/"+voices, tokens=D+"/tokens.txt", data_dir=D+"/espeak-ng-data",
  dict_dir=dictdir, lexicon=lex), num_threads=2))
t = so.OfflineTts(cfg); t0 = time.time(); a = t.generate("In a quarter mile, turn right onto North Washington Street.", sid=0, speed=1.1)
print("OK", t.num_speakers, len(a.samples)/a.sample_rate, round(time.time()-t0, 2))
'''
open("/tmp/one.py", "w").write(code)
for label, args in [("full+zh", ["voices-full.bin", f"{D}/dict", f"{D}/lexicon-us-en.txt,{D}/lexicon-zh.txt"]),
                    ("one-voice+zh", ["voices-one.bin", f"{D}/dict", f"{D}/lexicon-us-en.txt,{D}/lexicon-zh.txt"]),
                    ("one-voice, en only", ["voices-one.bin", "", f"{D}/lexicon-us-en.txt"]),
                    ("one-voice, en only, no lexicon", ["voices-one.bin", "", ""])]:
    r = subprocess.run([sys.executable, "/tmp/one.py", D] + args, capture_output=True, text=True, timeout=300)
    print(label, "→", (r.stdout.strip() or "FAILED") , "|", r.stderr.strip()[-300:].replace("\n", " "))
