#!/bin/bash
set -x
mkdir -p probe && cd probe
# 1) the downloadable offline map for Maryland: which way tags does it carry? (the header lists them all)
curl -fsSL --retry 3 -o md.map https://download.mapsforge.org/maps/v5/north-america/us/maryland.map && ls -la md.map > info.txt
python3 - <<'P' >> info.txt
import struct
d=open('md.map','rb').read(1<<20)
def vbe(b,i):
    v=0;s=0
    while True:
        x=b[i];i+=1;v|=(x&0x7f)<<s;s+=7
        if not x&0x80: return v,i
def vs(b,i):
    n,i=vbe(b,i); return b[i:i+n].decode('utf8','replace'), i+n
i=20+4+4+8+8+16+2   # magic, header size, version, file size, date, bbox, tile size
proj,i=vs(d,i); flags=d[i]; i+=1
if flags&0x40: i+=8
if flags&0x20: i+=1
if flags&0x10: _,i=vs(d,i)
if flags&0x08: _,i=vs(d,i)
if flags&0x04: _,i=vs(d,i)
if flags&0x02: _,i=vs(d,i)
n=struct.unpack('>H',d[i:i+2])[0]; i+=2
poi=[]
for _ in range(n): t,i=vs(d,i); poi.append(t)
n=struct.unpack('>H',d[i:i+2])[0]; i+=2
way=[]
for _ in range(n): t,i=vs(d,i); way.append(t)
print("way tags:",len(way)); print("height/levels/lanes tags:",[t for t in way if any(k in t for k in ("height","level","lane","turn"))])
print("building tags:",[t for t in way if t.startswith("building")][:20])
P
# 2) OSM data around Easton, MD (Overpass): buildings with heights, roads with lane arrows
Q='[out:json][timeout:60];area["name"="Talbot County"]["admin_level"="6"]->.a;(way["building"](area.a);)->.b;way.b["height"]->.h;way.b["building:levels"]->.l;way["turn:lanes"](area.a)->.t;way["turn:lanes:forward"](area.a)->.tf;way["highway"~"motorway|trunk|primary"](area.a)->.m;out count;.h out count;.l out count;.t out count;.tf out count;.m out count;'
Q='[out:json][timeout:90];area["name"="Talbot County"]["admin_level"="6"]->.a;way["building"](area.a);out count;way["building"]["height"](area.a);out count;way["building"]["building:levels"](area.a);out count;way["turn:lanes"](area.a);out count;way["turn:lanes:forward"](area.a);out count;way["highway"~"motorway|trunk|primary"](area.a);out count;'
curl -fsS --retry 3 -m 120 --data-urlencode "data=$Q" https://overpass-api.de/api/interpreter > overpass.json; python3 -c "
import json;d=json.load(open('overpass.json'))
names=['buildings','with height','with levels','roads with turn:lanes','with turn:lanes:forward','major roads']
for n,e in zip(names,d['elements']): print(n, e['tags'].get('ways'))" >> info.txt
# 3) OSRM route through Easton: lane data on the steps?
curl -fsS -m 60 "https://router.project-osrm.org/route/v1/driving/-76.0950,38.7600;-76.0765,38.7741?steps=true&overview=false" > osrm.json
python3 -c "
import json;d=json.load(open('osrm.json'));st=d['routes'][0]['legs'][0]['steps']
w=sum(1 for s in st for x in s['intersections'] if x.get('lanes'))
print('osrm steps',len(st),'intersections with lanes',w)" >> info.txt
rm -f md.map
