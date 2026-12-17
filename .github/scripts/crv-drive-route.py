"""Picks a real Maryland drive for the emulator test: a highway split/exit with lanes, a normal turn with lanes and a
junction with no lane data. Writes route.json (OSRM answer with every lane removed, so StradaOS must use its own
offline lane pack) and expected.json (OSRM's lanes at each maneuver, to compare with what StradaOS shows)."""
import json, sys, time, urllib.request
C = [  # (from lon,lat) → (to lon,lat)
    ((-76.5440, 38.9895), (-76.4922, 38.9784)), ((-76.5960, 39.0005), (-76.6400, 39.0400)),
    ((-76.6120, 39.2850), (-76.6350, 39.2700)), ((-76.6250, 39.1630), (-76.6684, 39.1774)),
    ((-76.6019, 39.4015), (-76.6300, 39.4050)), ((-76.8620, 39.2150), (-76.8350, 39.2050)),
    ((-77.4105, 39.4143), (-77.4300, 39.4000)), ((-76.0950, 38.7600), (-76.0765, 38.7741)),
    ((-76.4900, 38.9800), (-76.5600, 38.9950)), ((-76.7300, 39.1600), (-76.6700, 39.1800)),
    ((-76.6200, 39.2900), (-76.5800, 39.3100)), ((-77.0300, 39.0000), (-77.0700, 39.0200))]
best = None
for a, b in C:
    url = f"https://router.project-osrm.org/route/v1/driving/{a[0]},{a[1]};{b[0]},{b[1]}?overview=full&geometries=polyline&steps=true"
    try: d = json.load(urllib.request.urlopen(url, timeout=40))
    except Exception as e: print("skip", e); time.sleep(2); continue
    r = d["routes"][0]; steps = r["legs"][0]["steps"]
    split = turn = miss = None
    for i, s in enumerate(steps[1:-1], 1):
        m = s["maneuver"]; t = m["type"]; lanes = (s["intersections"][0].get("lanes") or [])
        has = any(l.get("valid") for l in lanes) and len(lanes) >= 2
        if t in ("fork", "off ramp", "on ramp") and has and split is None: split = i
        elif t in ("turn", "end of road") and has and turn is None: turn = i
        elif t in ("turn", "end of road", "fork") and not lanes and miss is None: miss = i
    score = (split is not None) + (turn is not None) + (miss is not None)
    dist = r["distance"]
    print(f"{a}->{b}: {dist:.0f} m split={split} turn={turn} missing={miss}")
    if 1200 < dist < 9000 and (best is None or score > best[0]): best = (score, d, split, turn, miss)
    if best and best[0] == 3: break
    time.sleep(1.5)
if not best: sys.exit("no usable route")
score, d, split, turn, miss = best
exp = []
for i, s in enumerate(d["routes"][0]["legs"][0]["steps"]):
    m = s["maneuver"]; lanes = s["intersections"][0].get("lanes") or []
    exp.append({"i": i, "type": m["type"], "mod": m.get("modifier", ""), "lat": m["location"][1], "lon": m["location"][0],
                "lanes": len(lanes), "valid": [k for k, l in enumerate(lanes) if l.get("valid")],
                "role": "split" if i == split else "turn" if i == turn else "missing" if i == miss else ""})
for s in d["routes"][0]["legs"][0]["steps"]:
    for x in s["intersections"]: x.pop("lanes", None)
json.dump(d, open("route.json", "w")); json.dump({"score": score, "distance": d["routes"][0]["distance"], "steps": exp}, open("expected.json", "w"), indent=1)
print("picked:", score, "of 3 ·", round(d["routes"][0]["distance"]), "m")
