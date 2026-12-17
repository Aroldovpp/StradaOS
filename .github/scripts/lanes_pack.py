"""CR-V offline lane pack: roads with lane arrows (OSM turn:lanes, ODbL) for the states in ~/lanes-dl/*.osm.pbf.
Out: app/src/main/assets/lanes/lanes.txt — «forward<TAB>backward<TAB>lat,lon;dlat,dlon;…» (1e-5 degrees, deltas)."""
import glob, json, os, subprocess
OUT = "app/src/main/assets/lanes"; os.makedirs(OUT, exist_ok=True)
lines, n = [], 0
for pbf in sorted(glob.glob(os.path.expanduser("~/lanes-dl/*.osm.pbf"))):
    f = "/tmp/lanes-" + os.path.basename(pbf)
    subprocess.run(["osmium", "tags-filter", pbf, "w/turn:lanes", "w/turn:lanes:forward", "w/turn:lanes:backward", "-o", f, "--overwrite"], check=True)
    g = f + ".geojsonseq"
    subprocess.run(["osmium", "export", f, "-f", "geojsonseq", "-o", g, "--overwrite", "--geometry-types=linestring"], check=True)
    for raw in open(g, encoding="utf-8"):
        raw = raw.strip().lstrip("\x1e")
        if not raw: continue
        o = json.loads(raw); p = o.get("properties", {}); geo = o.get("geometry", {})
        if geo.get("type") != "LineString" or "highway" not in p: continue
        ow = p.get("oneway", ""); hw = p.get("highway", "")
        one = ow in ("yes", "1", "true") or hw in ("motorway", "motorway_link", "trunk_link") or p.get("junction") == "roundabout"
        fwd = p.get("turn:lanes:forward") or (p.get("turn:lanes") if one or "turn:lanes:backward" not in p else "") or ""
        bwd = p.get("turn:lanes:backward", "")
        if ow == "-1": fwd, bwd = bwd, p.get("turn:lanes", fwd)
        if not fwd and not bwd: continue
        pts, la0, lo0 = [], 0, 0
        for lo, la in geo["coordinates"]:
            a, b = round(la * 1e5), round(lo * 1e5)
            pts.append(f"{a - la0},{b - lo0}"); la0, lo0 = a, b
        if len(pts) < 2: continue
        lines.append(f"{fwd}\t{bwd}\t{';'.join(pts)}"); n += 1
open(f"{OUT}/lanes.txt", "w", encoding="utf-8").write("\n".join(lines) + "\n")
print(f"lane pack: {n} roads, {os.path.getsize(OUT + '/lanes.txt') // 1024} KB")
