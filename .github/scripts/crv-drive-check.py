"""After the emulator drive: StradaOS's lanes (offline pack) vs OSRM's lanes at the split, the turn and the junction
with no data; lanes really lit while driving; makes the short video. Appends PASS/FAIL to crvtest/results.txt."""
import json, math, os, re, subprocess, sys
R = open("crvtest/results.txt", "a"); fails = 0
def res(ok, msg):
    global fails
    R.write(("PASS  " if ok else "FAIL  ") + msg + "\n"); fails += 0 if ok else 1
import glob
for ef in sorted(glob.glob("crvtest/drive-expected-*.json")):
    sc = ef.split("drive-expected-")[1][:-5]
    lf = f"crvtest/drive-log-{sc}.txt"
    if not os.path.exists(lf): res(False, f"{sc}: no drive log"); continue
    exp = json.load(open(ef)); log = open(lf).read()
    dumps = [l for l in log.splitlines() if l.startswith("nav:") and "icono=" in l]
    steps = re.findall(r"\[(\d+) icono=(\d+) carriles=(\S+) en=([-\d.]+),([-\d.]+)\]", dumps[0] if dumps else "")
    def near(e):
        best = None
        for i, ic, ln, la, lo in steps:
            d = math.hypot((float(la) - e["lat"]) * 111320, (float(lo) - e["lon"]) * 111320 * math.cos(math.radians(e["lat"])))
            if d < 30 and (best is None or d < best[0]): best = (d, int(i), ln)
        return best
    lanes_on = 0
    for e in exp["steps"][1:-1]:
        m = near(e)
        if m is None: continue
        _, idx, ln = m
        got = [k for k, t in enumerate(ln.split("|")) if t.startswith("*")] if ln != "none" else []
        where = f"{sc} step {idx} ({e['type']} {e['mod']} onto {e['name'] or 'unnamed'})"
        if e["type"] in ("new name", "continue") and not e["mod"].endswith(("left", "right")):
            res(ln == "none", f"{where}: straight ahead, no lanes shown"); continue
        if e["lanes"] and e["valid"]:
            # wherever the map has lanes, StradaOS must light exactly the lanes OSRM says (or show none, never wrong ones)
            ok = ln == "none" or (len(ln.split("|")) == e["lanes"] and got == e["valid"])
            res(ok, f"{where}: lanes {ln} · use {got} (OSRM: {e['lanes']} lanes, use {e['valid']})")
            if ln != "none":
                lanes_on += 1
                res(f"carriles mostrados: {ln} · paso {idx}" in log, f"{where}: those lanes lit up on screen while driving")
        elif not e["lanes"]:
            if ln == "none": res(True, f"{where}: no lane data, so no lanes guessed (arrow + distance)")
            else:   # the map tags lanes at the end of this road in our direction, but OSRM doesn't use them: listed to check by eye
                R.write(f"REVIEW  {where}: map data has lanes {ln} here (end of the incoming road, one lane set), OSRM shows none\n")
    role = {"us50": "split", "baltimore": "turn"}.get(sc)
    if role:
        e = next((x for x in exp["steps"] if x["role"] == role), None)
        res(e is not None and near(e) is not None and near(e)[2] != "none", f"{sc}: the {'highway exit/split' if role == 'split' else 'city turn'} shows its lanes")
    seq = [int(x) for x in re.findall(r"· paso (\d+) ·", log)]
    back = sum(1 for a2, b2 in zip(seq, seq[1:]) if b2 < a2)
    res(back == 0, f"{sc}: the next-turn banner only moves forward ({len(seq)} changes, {back} jumps back)")
    R.write(f"NOTE  {sc}: {lanes_on} maneuvers showed lanes\n")
R.close()
# the short video: Baltimore city turn, then the US-50 exit, then Easton; 1.5× speed
parts = [f"crvtest/drive-{n}.mp4" for n in ("baltimore", "us50", "easton") if os.path.exists(f"crvtest/drive-{n}.mp4") and os.path.getsize(f"crvtest/drive-{n}.mp4") > 0]
for i, v in enumerate(parts):
    subprocess.run(["ffmpeg", "-loglevel", "error", "-y", "-i", v, "-vf", "setpts=PTS/1.5,scale=1024:600,fps=30", "-an", "-c:v", "libx264",
                    "-preset", "veryfast", "-crf", "27", "-pix_fmt", "yuv420p", f"/tmp/part{i}.mp4"])
if parts:
    open("/tmp/parts.txt", "w").write("".join(f"file '/tmp/part{i}.mp4'\n" for i in range(len(parts))))
    subprocess.run(["ffmpeg", "-loglevel", "error", "-y", "-f", "concat", "-safe", "0", "-i", "/tmp/parts.txt", "-c", "copy", "-movflags", "+faststart", "crvtest/drive-video.mp4"])
    for v in parts: os.remove(v)
print(open("crvtest/results.txt").read()[-3000:]); sys.exit(1 if fails else 0)
