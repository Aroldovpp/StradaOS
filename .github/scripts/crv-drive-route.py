"""Picks real Maryland drives for the emulator test (OSRM, same OpenStreetMap data as the lane pack):
easton (a route in Easton), us50 (a US-50 exit or split with lane data; I-97/I-95 if none qualifies),
baltimore (a city turn with lanes). For each: route-<name>.json (every lane removed, so StradaOS must use its offline
lane pack) and expected-<name>.json (OSRM's lanes at each maneuver, to compare with what StradaOS shows)."""
import json, sys, time, urllib.request
SC = {
  "easton": [((-76.0950, 38.7600), (-76.0765, 38.7741)), ((-76.0800, 38.7740), (-76.0600, 38.7850)), ((-76.1000, 38.7800), (-76.0700, 38.7650))],
  "us50": [((-76.5960, 38.9930), (-76.6120, 39.0100)), ((-76.6480, 39.2450), (-76.6300, 39.2700)), ((-76.5900, 38.9940), (-76.6150, 39.0120)),
           ((-76.2000, 38.9900), (-76.1600, 39.0200)), ((-76.5650, 38.9890), (-76.6200, 39.0150)), ((-76.5780, 38.9925), (-76.5530, 38.9700)),
           ((-76.7700, 38.9600), (-76.7300, 38.9000)), ((-76.7600, 38.9650), (-76.7400, 38.9900)), ((-76.0950, 38.9400), (-76.0700, 38.9450)),
           ((-76.6550, 39.2550), (-76.6200, 39.2800)), ((-76.5800, 38.9950), (-76.6420, 39.0200)), ((-76.6000, 38.9920), (-76.5440, 38.9895)), ((-76.5300, 38.9900), (-76.5000, 38.9780)),
           ((-76.3300, 38.9720), (-76.2700, 38.9690)), ((-76.1150, 38.7350), (-76.0920, 38.7700)), ((-76.4600, 38.9950), (-76.3650, 38.9750)),
           ((-76.6600, 39.2300), (-76.6300, 39.2700)), ((-76.6500, 39.1000), (-76.6300, 39.1500))],
  "baltimore": [((-76.6120, 39.2850), (-76.6350, 39.2700)), ((-76.6200, 39.2900), (-76.5800, 39.3100)), ((-76.6150, 39.2950), (-76.6000, 39.2800))]}
def get(a, b):
    url = f"https://router.project-osrm.org/route/v1/driving/{a[0]},{a[1]};{b[0]},{b[1]}?overview=full&geometries=polyline&steps=true"
    for t in range(3):
        try: return json.load(urllib.request.urlopen(url, timeout=40))
        except Exception as e: print("retry", e); time.sleep(3)
def roles(d):
    st = d["routes"][0]["legs"][0]["steps"]; split = turn = miss = None
    for i, s in enumerate(st[1:-1], 1):
        t = s["maneuver"]["type"]; lanes = s["intersections"][0].get("lanes") or []
        has = any(l.get("valid") for l in lanes) and len(lanes) >= 2
        if t in ("fork", "off ramp") and has and split is None: split = i
        elif t in ("turn", "end of road") and has and turn is None: turn = i
        elif t in ("turn", "end of road", "fork", "off ramp") and not lanes and miss is None: miss = i
    return split, turn, miss
summary = {}
for name, cands in SC.items():
    best = None
    for a, b in cands:
        d = get(a, b)
        if not d or d.get("code") != "Ok": continue
        split, turn, miss = roles(d); dist = d["routes"][0]["distance"]
        want = {"us50": split, "baltimore": turn, "easton": 0}[name]
        score = (want is not None) * 2 + (miss is not None) + (split is not None) + (turn is not None)
        print(f"{name} {a}->{b}: {dist:.0f} m split={split} turn={turn} missing={miss} score={score}")
        if 900 < dist < (10000 if name == "us50" else 9000) and (best is None or score > best[0]): best = (score, d, split, turn, miss)
        time.sleep(1.2)
    if not best: print("no route for", name); continue
    _, d, split, turn, miss = best
    exp = []
    for i, s in enumerate(d["routes"][0]["legs"][0]["steps"]):
        m = s["maneuver"]; lanes = s["intersections"][0].get("lanes") or []
        exp.append({"i": i, "type": m["type"], "mod": m.get("modifier", ""), "name": s.get("name", ""), "lat": m["location"][1],
                    "lon": m["location"][0], "lanes": len(lanes), "valid": [k for k, l in enumerate(lanes) if l.get("valid")],
                    "role": "split" if i == split else "turn" if i == turn else "missing" if i == miss else ""})
    for s in d["routes"][0]["legs"][0]["steps"]:
        for x in s["intersections"]: x.pop("lanes", None)
    json.dump(d, open(f"route-{name}.json", "w"))
    json.dump({"name": name, "distance": d["routes"][0]["distance"], "steps": exp}, open(f"expected-{name}.json", "w"), indent=1)
    summary[name] = {"m": round(d["routes"][0]["distance"]), "split": split, "turn": turn, "missing": miss}
print("picked:", json.dumps(summary))
if "us50" not in summary or "baltimore" not in summary: sys.exit("missing a scenario")
