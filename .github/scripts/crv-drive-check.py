"""After the emulator drive: StradaOS's lanes (offline pack) vs OSRM's lanes at the split, the turn and the junction
with no data; lanes really lit while driving; makes the short video. Appends PASS/FAIL to crvtest/results.txt."""
import json, math, os, re, subprocess, sys
R = open("crvtest/results.txt", "a"); fails = 0
def res(ok, msg):
    global fails
    R.write(("PASS  " if ok else "FAIL  ") + msg + "\n"); fails += 0 if ok else 1
if not os.path.exists("crvtest/drive-log.txt") or not os.path.exists("crvtest/drive-expected.json"):
    res(False, "drive: no drive log"); R.close(); sys.exit(1)
exp = json.load(open("crvtest/drive-expected.json")); log = open("crvtest/drive-log.txt").read()
dumps = [l for l in log.splitlines() if l.startswith("nav:")]
steps = re.findall(r"\[(\d+) icono=(\d+) carriles=(\S+) en=([-\d.]+),([-\d.]+)\]", dumps[0] if dumps else "")
def near(e):
    best = None
    for i, ic, ln, la, lo in steps:
        d = math.hypot((float(la) - e["lat"]) * 111320, (float(lo) - e["lon"]) * 111320 * math.cos(math.radians(e["lat"])))
        if d < 30 and (best is None or d < best[0]): best = (d, int(i), ln)
    return best
for role, name in (("split", "highway split / exit"), ("turn", "normal turn"), ("missing", "junction with no lane data")):
    e = next((s for s in exp["steps"] if s["role"] == role), None)
    if e is None: R.write(f"NOTE  drive: this route has no {name}\n"); continue
    m = near(e)
    if m is None: res(False, f"drive {name}: StradaOS has no step at that junction"); continue
    _, idx, ln = m
    if role == "missing":
        shown = f"sin datos de carriles: flecha y distancia · paso {idx}" in log
        res(ln == "none" and shown, f"drive {name} ({e['type']} {e['mod']}): no lanes guessed, arrow + distance shown")
        continue
    got = [k for k, t in enumerate(ln.split("|")) if t.startswith("*")] if ln != "none" else []
    res(ln != "none" and len(ln.split("|")) == e["lanes"] and got == e["valid"],
        f"drive {name} ({e['type']} {e['mod']}): lanes {ln} · lanes to use {got} (OSRM: {e['lanes']} lanes, use {e['valid']})")
    res(f"carriles mostrados: {ln} · paso {idx}" in log, f"drive {name}: those lanes lit up on screen while driving")
# the step tracker must move forward only (no jumping back and forth between steps)
seq = [int(x) for x in re.findall(r"· paso (\d+) ·", log)]
back = sum(1 for a, b in zip(seq, seq[1:]) if b < a)
res(back == 0, f"drive: the next-turn banner only moves forward ({len(seq)} changes, {back} jumps back)")
R.close()
# the short video: 1024×600, H.264, a bit faster than real time
v = "crvtest/drive.mp4"
if os.path.exists(v) and os.path.getsize(v) > 0:
    subprocess.run(["ffmpeg", "-loglevel", "error", "-y", "-i", v, "-vf", "setpts=PTS/1.5,scale=1024:600", "-an", "-c:v", "libx264",
                    "-preset", "veryfast", "-crf", "27", "-pix_fmt", "yuv420p", "-movflags", "+faststart", "crvtest/drive-video.mp4"])
    os.remove(v)
print(open("crvtest/results.txt").read()[-3000:]); sys.exit(1 if fails else 0)
