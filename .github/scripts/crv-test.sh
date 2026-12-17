#!/bin/bash
# CR-V release test on the Android emulator (1024x600, Android 11). Everything that can be checked without the real
# stereo, the Samsung, X-Car, Bluetooth or real GPS. Writes crvtest/results.txt (PASS/FAIL per check), screenshots,
# the sample backup, and fails (exit 1) if any check fails, so crv-apk.yml doesn't publish.
#
# Inputs (current folder): new.apk (this build), companion.apk, fakespotify.apk, marker.png, carphoto.png,
#   prev.apk (the release now published, for the upgrade test; optional), sample-prev.json (the saved test backup; optional)
PKG=com.stradaos.launcher.debug
ACT=$PKG/com.stradaos.launcher.Main
COMP=com.stradaos.crv.companion
OUT=crvtest; mkdir -p $OUT
R=$OUT/results.txt; : > $R
FAILS=0
pass() { echo "PASS  $1" | tee -a $R; }
fail() { echo "FAIL  $1" | tee -a $R; FAILS=$((FAILS+1)); }
check() { if eval "$2"; then pass "$1"; else fail "$1"; fi; }
note() { echo "NOTE  $1" | tee -a $R; }

adb wait-for-device
for i in $(seq 1 120); do [ "$(adb shell getprop sys.boot_completed | tr -d '\r')" = "1" ] && break; sleep 3; done
sleep 10
adb shell input keyevent 82 || true
adb shell settings put global window_animation_scale 0; adb shell settings put global transition_animation_scale 0

# the value is quoted for the device's shell too (texts with spaces, «|», «&»)
go() { adb shell "am start -n $ACT --es prueba '$1'" >/dev/null 2>&1; sleep "${2:-4}"; }
shot() { adb shell screencap -p /data/local/tmp/s.png && adb pull /data/local/tmp/s.png "$OUT/$1.png" >/dev/null; }
prefs() { adb shell run-as $PKG cat shared_prefs/launcher.xml 2>/dev/null; }
pref() { prefs | grep -o "name=\"$1\"[^>]*>[^<]*<\|name=\"$1\" value=\"[^\"]*\"" | head -1; }
logs() { adb shell run-as $PKG cat files/fallos.txt 2>/dev/null; }
state() { : ; go crv-dump 3; logs | grep "PRUEBA crv-estado" | tail -1; }
dumpui() { adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1; adb shell cat /sdcard/ui.xml > $OUT/ui.xml 2>/dev/null; }
# bounds center of the first node whose text is exactly $1
find_text() { python3 - "$1" <<'P'
import re,sys
t=sys.argv[1]
x=open('crvtest/ui.xml',encoding='utf-8',errors='ignore').read()
for m in re.finditer(r'<node [^>]*>', x):
    n=m.group(0)
    tm=re.search(r' text="([^"]*)"', n); bm=re.search(r'bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', n)
    if tm and bm and tm.group(1).replace('&amp;','&').replace('&#8230;','…').strip().lower()==t.lower():
        a,b,c,d=map(int,bm.groups()); print((a+c)//2,(b+d)//2); break
P
}
# scroll the settings page down until the text shows; 0 = found
top() { local k; for k in 1 2 3 4 5 6 7 8 9 10; do adb shell input swipe 640 150 640 580 120; done; sleep 1; }
seek() { local k; top; for k in $(seq 1 16); do dumpui; [ -n "$(find_text "$1")" ] && return 0; adb shell input swipe 640 500 640 170 350; sleep 1; done; return 1; }
tap_text() { seek "$1" || return 1; xy=$(find_text "$1"); adb shell input tap $xy; sleep 2; return 0; }
crashed() { adb logcat -d -b crash 2>/dev/null | grep -q "FATAL EXCEPTION"; }

adb push marker.png /data/local/tmp/marker.png >/dev/null
adb push carphoto.png /data/local/tmp/carphoto.png >/dev/null
adb shell chmod 644 /data/local/tmp/marker.png /data/local/tmp/carphoto.png

# ───────── 1. previous release → sample layout ─────────
UPGRADE=0
if [ -f prev.apk ]; then
  adb install -g prev.apk | tail -1 && UPGRADE=1
fi
[ $UPGRADE = 1 ] || adb install -g new.apk | tail -1
go saltar 15; go idioma:en 6
# sample dashboard: vehicle left / map center / Spotify right is the classic layout; a few shortcuts; a car photo;
# a name; Prefer Spotify (phone first); Co-pilot voice style (if that build has it)
go demo-barra 4
adb shell run-as $PKG cp /data/local/tmp/carphoto.png files/car_custom.png
adb shell am force-stop $PKG; sleep 1
cat > sample.sed <<'SED'
s#</map>#<string name="user_name">Aroldo test</string><boolean name="prefer_spotify" value="true" /><string name="spotify_from">phone</string><string name="nav_voice_style">copilot</string><boolean name="panel_glow" value="true" /></map>#
SED
adb push sample.sed /data/local/tmp/sample.sed >/dev/null; adb shell chmod 644 /data/local/tmp/sample.sed
adb shell run-as $PKG sed -i -f /data/local/tmp/sample.sed shared_prefs/launcher.xml
go crv-home 8
shot 01-sample-dashboard-before
prefs > $OUT/prefs-before.xml
note "previous build installed first: $([ $UPGRADE = 1 ] && echo yes || echo 'no (first run)')"

# ───────── 2. upgrade to this build over it ─────────
adb install -r -g new.apk | tail -1
go crv-home 10
prefs > $OUT/prefs-after-upgrade.xml
for k in user_name prefer_spotify spotify_from nav_voice_style dock_2 dock_3; do
  b=$(grep -o "name=\"$k\"[^/]*" $OUT/prefs-before.xml | head -1); a=$(grep -o "name=\"$k\"[^/]*" $OUT/prefs-after-upgrade.xml | head -1)
  check "upgrade keeps setting $k" '[ -n "$b" ] && [ "$b" = "$a" ]'
done
check "upgrade keeps the car photo" 'adb shell run-as $PKG ls files/car_custom.png >/dev/null 2>&1'
shot 02-dashboard-after-upgrade

# ───────── 3. Settings → Map & weather: Navigation voice ─────────
go ajustes:7 5
for t in "Navigation voice" "Voice style" "Normal" "Co-pilot" "Muted" "Preview voice"; do
  check "Map & weather shows «$t»" 'seek "$t"'
done
shot 03-settings-voice
tap_text "Co-pilot" && check "tapping Co-pilot saves it" 'pref nav_voice_style | grep -q copilot'
adb logcat -c
tap_text "Preview voice"; sleep 4
check "Preview voice runs without a crash" '! crashed'
adb shell dumpsys audio > $OUT/audio-after-preview.txt
note "TTS engines on the emulator: $(adb shell cmd package query-services -a android.intent.action.TTS_SERVICE 2>/dev/null | grep -o 'packageName=[^ ]*' | sort -u | tr '\n' ' ')"
tap_text "Muted" && check "Muted turns the voice off" 'pref nav_voice | grep -q false'
tap_text "Co-pilot"

# ───────── 4. colored borders toggle ─────────
go ajustes:7 5
check "Map & weather shows «Colored borders»" 'seek "Colored borders"'
tap_text "Colored borders"; check "Colored borders can be turned off" 'pref panel_glow | grep -q false'
go crv-home 5; shot 04-borders-off
go ajustes:7 5; tap_text "Colored borders"; check "Colored borders can be turned back on" 'pref panel_glow | grep -q true'
go crv-home 5; shot 05-borders-on

# ───────── 5. vehicle marker PNG ─────────
go ajustes:7 5
for t in "Vehicle marker" "Default arrow" "My PNG" "Choose PNG…"; do check "Map & weather shows «$t»" 'seek "$t"'; done
go crv-home 3
go crv-marker:/data/local/tmp/marker.png 6
dumpui; shot 06-marker-preview
check "PNG import opens the preview" '[ -n "$(find_text "Preview")" ]'
check "transparent PNG detected" 'logs | grep "PRUEBA marcador" | tail -1 | grep -q "transparente=true"'
adb shell input keyevent 4; sleep 1
check "PNG imported and active" 'state | grep -q "marcador=png/true"'
go crv-marker-size:2 3
check "marker size saved (L)" 'state | grep -q "marcador=png/true/1.35"'
# GPS: two fixes heading north-east, then the map
adb emu geo fix -76.0790 38.7720 >/dev/null; sleep 3; adb emu geo fix -76.0770 38.7735 >/dev/null; sleep 3
adb emu geo fix -76.0750 38.7750 >/dev/null; sleep 4
go crv-home 6; shot 07-map-with-marker
adb shell am force-stop $PKG; sleep 1; go crv-home 8
check "marker survives an app restart" 'state | grep -q "marcador=png/true/1.35"'
adb shell run-as $PKG cp files/marker_custom.png files/marker_custom.bak
adb shell "run-as $PKG sh -c 'echo broken > files/marker_custom.png'"
adb shell am force-stop $PKG; sleep 1; go crv-home 8
check "broken PNG falls back to the arrow (no crash)" 'state | grep -q "marcador=png/false" && ! crashed'
adb shell run-as $PKG cp files/marker_custom.bak files/marker_custom.png
adb shell am force-stop $PKG; sleep 1; go crv-home 8
check "marker back after the file is repaired" 'state | grep -q "marcador=png/true"'
go ajustes:7 5
if tap_text "Reset to arrow"; then
  check "«Reset to arrow» goes back to the default arrow" 'state | grep -q "marcador=arrow/false"'
  go crv-home 4; shot 07b-map-default-arrow
  go crv-marker:/data/local/tmp/marker.png 6; adb shell input keyevent 4; go crv-marker-size:2 3
else fail "Map & weather shows «Reset to arrow» after choosing a PNG"; fi

# ───────── 6. backup: normal export flow + sample backup + restore into a clean install ─────────
adb logcat -c
go copia-guardar 8
check "normal «Save a backup» runs without a crash" '! crashed'
shot 08-normal-backup
adb shell input keyevent 4; sleep 1
go crv-backup-save:StradaOS-backup-crv-sample.json 5
SAMPLE=$(logs | grep "PRUEBA crv-copia guardada" | tail -1 | sed 's/.*guardada: //')
# Android 11 hides Android/data from the shell: read it as the app
adb exec-out run-as $PKG cat files/crv-test-sample.json > $OUT/StradaOS-backup-crv-sample.json 2>/dev/null
check "sample backup written ($SAMPLE)" '[ -n "$SAMPLE" ] && [ -s $OUT/StradaOS-backup-crv-sample.json ] && grep -q "\"app\"" $OUT/StradaOS-backup-crv-sample.json'
check "sample backup contains the marker PNG" 'grep -q "\"marker\"" $OUT/StradaOS-backup-crv-sample.json'
check "sample backup contains the car photo" 'grep -q "\"photo\"" $OUT/StradaOS-backup-crv-sample.json'
BEFORE=$(state)
adb uninstall $PKG >/dev/null; adb install -g new.apk | tail -1
go saltar 15; go idioma:en 5
adb push $OUT/StradaOS-backup-crv-sample.json /data/local/tmp/restore-test.json >/dev/null; adb shell chmod 644 /data/local/tmp/restore-test.json
adb shell run-as $PKG cp /data/local/tmp/restore-test.json files/restore-test.json
go crv-backup-restore:/data/data/$PKG/files/restore-test.json 8
check "restore into a clean install reports no error" 'logs | grep "PRUEBA crv-copia restaurada" | tail -1 | grep -q "error=null"'
AFTER=$(state)
for f in voz= marcador= bordes= spotify= nombre=; do
  check "restore brings back ${f%=}" '[ "$(echo "$BEFORE" | grep -o "$f[^ ]*")" = "$(echo "$AFTER" | grep -o "$f[^ ]*")" ]'
done
check "restore brings back the car photo" 'adb shell run-as $PKG ls files/car_custom.png >/dev/null 2>&1'
go crv-home 6; shot 09-after-restore
if [ -f sample-prev.json ]; then
  adb push sample-prev.json /data/local/tmp/restore-prev.json >/dev/null; adb shell chmod 644 /data/local/tmp/restore-prev.json
  adb shell run-as $PKG cp /data/local/tmp/restore-prev.json files/restore-prev.json
  go crv-backup-restore:/data/data/$PKG/files/restore-prev.json 8
  check "the test backup saved by the previous release restores" 'logs | grep "PRUEBA crv-copia restaurada" | tail -1 | grep -q "error=null"'
  go crv-backup-restore:/data/data/$PKG/files/restore-test.json 6
else note "no saved test backup from a previous release yet (first run)"; fi

# ───────── 7. Spotify card with a stand-in Spotify (title, square cover, controls, late cover) ─────────
adb install -g fakespotify.apk | tail -1
adb install -g companion.apk | tail -1
adb shell cmd notification allow_listener $PKG/com.stradaos.launcher.MediaListener
adb shell cmd notification allow_listener $COMP/$COMP.PhoneListener
adb shell am start-foreground-service -n com.spotify.music/com.crv.fakespotify.Player -a start >/dev/null; sleep 4
go crv-home 8
S=$(state); echo "$S" > $OUT/state-spotify.txt
check "card shows the Spotify title" 'echo "$S" | grep -q "titulo=Sky Walker"'
check "card shows the right cover (red)" 'echo "$S" | grep -q "#ffe53935"'
check "square cover is on" 'echo "$S" | grep -q "cuadrada=true"'
shot 10-spotify-card
go crv-media:next 4
check "card ⏭ skips the same session" 'state | grep -q "titulo=Song Two .*#ff43a047"'
go crv-media:play 3
check "card ⏯ pauses" 'state | grep -q "sonando=false"'
go crv-media:play 3
check "card ⏯ resumes" 'state | grep -q "sonando=true"'
adb shell am start-foreground-service -n com.spotify.music/com.crv.fakespotify.Player -a artlate >/dev/null; sleep 4
check "late cover: new song gets its own cover (blue), not the previous one" 'state | grep -q "titulo=Song Three .*#ff1e88e5"'
adb shell am start-foreground-service -n com.spotify.music/com.crv.fakespotify.Player -a next >/dev/null; sleep 4
check "skipping from the phone side: card follows (yellow)" 'state | grep -q "titulo=Song Four .*#fffdd835"'
shot 11-spotify-after-skips

# ───────── 8. Companion on the same emulator (Wi-Fi link to StradaOS, share, interruption) ─────────
# phone and stereo app share this one test device, so the Companion is pointed at 127.0.0.1 (test-only setting)
printf '<?xml version="1.0" encoding="utf-8" standalone="yes" ?>\n<map>\n<string name="test_host">127.0.0.1</string>\n<string name="share_mode">stereo</string>\n</map>\n' > relay.xml
adb push relay.xml /data/local/tmp/relay.xml >/dev/null; adb shell chmod 644 /data/local/tmp/relay.xml
adb shell am start -n $COMP/$COMP.MainActivity >/dev/null; sleep 2; adb shell am force-stop $COMP
for t in 1 2 3; do
  adb shell am force-stop $COMP
  adb shell run-as $COMP mkdir -p shared_prefs; adb shell run-as $COMP cp /data/local/tmp/relay.xml shared_prefs/relay.xml
  adb shell run-as $COMP cat shared_prefs/relay.xml | grep -q '"share_mode">stereo' && break; sleep 2
done
adb shell am start -n $COMP/$COMP.MainActivity --ez crv_test_start true >/dev/null; sleep 25; shot 12-companion
check "Companion test setup: share to the stereo" 'adb shell run-as $COMP cat shared_prefs/relay.xml | grep -q "\"share_mode\">stereo"'
go crv-home 3
go crv-dump 3
LINK=$(state | grep -o "companion=[^ ]*")
note "Companion link on the emulator: $LINK (Bluetooth can't be tested here; Wi-Fi uses the emulator's own network)"
if echo "$LINK" | grep -q "Wi-Fi"; then
  pass "Companion connects to StradaOS by itself (Wi-Fi)"
  adb shell am start-foreground-service -n com.spotify.music/com.crv.fakespotify.Player -a drop >/dev/null; sleep 3
  D=$(state); echo "$D" > $OUT/state-during-drop.txt
  check "interruption: card keeps the song (not «X-Car» or empty)" 'echo "$D" | grep -q "titulo=Song Four"'
  sleep 8
  check "after the interruption: right song and cover" 'state | grep -q "titulo=Song Four .*#fffdd835"'
  # share from Google Maps (send to stereo mode) → preview on the stereo. On one test device StradaOS has to be
  # in front (in the car it's the stereo's own screen)
  go crv-home 3
  adb shell am start -n $COMP/$COMP.ShareActivity -a android.intent.action.SEND -t text/plain --es crv_share_mode stereo \
    --es android.intent.extra.TEXT "'Talbot Health Center
219 S Washington St, Easton, MD 21601
https://www.google.com/maps/place/x/@38.77,-76.08,17z/data=!3d38.7741!4d-76.0765'" >/dev/null
  sleep 6; shot 13-share-preview
  check "StradaOS receives the shared place with its coordinates" 'logs | grep "PRUEBA crv-lugar:" | tail -1 | grep -q "nombre=Talbot Health Center dir=219 S Washington St, Easton, MD 21601 lat=38.7741 lon=-76.0765 celular=false"'
  check "Google Maps share opens the preview on StradaOS (name + full address)" 'logs | grep "PRUEBA crv-lugar-vista:" | tail -1 | grep -q "Talbot Health Center | 219 S Washington St, Easton, MD 21601"'
  adb shell input keyevent 4
else
  note "Companion didn't connect over the emulator's Wi-Fi: interruption and share-preview checks need the car"
fi
adb shell run-as $COMP cat shared_prefs/relay.xml > $OUT/companion-prefs.xml 2>/dev/null

# ───────── 9. co-pilot voice (bundled, offline) ─────────
mkdir -p $OUT/voice
# what the co-pilot said (its own file); read again if the read comes back empty (run-as is sometimes flaky)
saidfile() { local t; for t in 1 2 3 4 5; do adb shell run-as $PKG cat files/copilot-said.txt </dev/null 2>/dev/null > $OUT/said.tmp; [ -s $OUT/said.tmp ] && break; sleep 1; done; cat $OUT/said.tmp; }
said() { saidfile | grep -c "ms="; }
wait_said() { local n0=$1 w; for w in $(seq 1 90); do [ "$(said)" -gt "$n0" ] && return 0; sleep 2; done; return 1; }
go crv-home 3
go ajustes:7 5
tap_text "Co-pilot"
go crv-copilot-warm 2
for k in $(seq 1 120); do logs | grep -q "PRUEBA copiloto listo\|PRUEBA copiloto no disponible" && break; sleep 2; done
check "co-pilot voice loads from the APK, offline" 'logs | grep -q "PRUEBA copiloto listo"'
note "co-pilot voice load on the emulator (first time includes unpacking): $(logs | grep -o "PRUEBA copiloto listo.*" | tail -1)"
logs | grep "copiloto no disponible" | tail -2 | while read l; do note "$l"; done
go ajustes:7 5
for t in "Co-pilot sound" "Helmet radio" "Clean" "Read the phone's turns" "Co-pilot voice" "Ready, offline" "Preview voice"; do
  check "Map & weather shows «$t»" 'seek "$t"'
done
shot 14-settings-copilot
# the three samples, recorded as the app plays them (helmet radio)
for smp in turn reroute arrival; do
  n0=$(said); go crv-copilot-sample:$smp 1
  check "sample «$smp» is spoken" 'wait_said $n0'
  adb exec-out run-as $PKG cat files/copilot-$smp.wav > $OUT/voice/radio-$smp.wav
  check "sample «$smp» audio saved" '[ $(stat -c %s $OUT/voice/radio-$smp.wav) -gt 40000 ]'
done
logs | grep "PRUEBA copiloto dijo:" | tail -3 | while read l; do note "${l#*PRUEBA }"; done
# clean sound + a street name made live on the stereo (not pre-recorded)
go ajustes:7 5; tap_text "Clean"
check "«Clean» saves" 'pref copilot_sound | grep -q clean'
n0=$(said); go "crv-copilot-say:In 900 feet, turn left onto Dover Rd & 3rd St" 1
check "a new street name is made on the stereo and spoken" 'wait_said $n0'
adb exec-out run-as $PKG cat files/copilot-say.wav > $OUT/voice/clean-live.wav
note "live line: $(saidfile | tail -1)"
go ajustes:7 5; tap_text "Helmet radio"
check "«Helmet radio» saves" 'pref copilot_sound | grep -q radio'
# Preview voice → Turn / Reroute / Arrival
go ajustes:7 5
if tap_text "Preview voice"; then
  dumpui; shot 15-preview-samples
  check "Preview voice offers «Turn»" '[ -n "$(find_text "Turn")" ]'
  check "Preview voice offers «Reroute»" '[ -n "$(find_text "Reroute")" ]'
  check "Preview voice offers «Arrival»" '[ -n "$(find_text "Arrival")" ]'
  n0=$(said); xy=$(find_text "Reroute"); [ -n "$xy" ] && adb shell input tap $xy
  check "tapping «Reroute» plays the reroute sample" 'wait_said $n0 && saidfile | tail -1 | grep -q "Missed it. New route plotted. In five hundred feet, turn left onto Dover Street."'
  adb shell input keyevent 4
else fail "Map & weather shows «Preview voice» (co-pilot)"; fi
# phone turns (what the Companion relays from Google Maps / Waze)
go crv-home 3
# like in the car: an update every few seconds; the ones that call out a turn are waited for
pn() { local n0=$(said); go "crv-phone-nav:$1" 1; if [ "$2" = say ]; then wait_said $n0 || note "no call after «$1»"; else sleep 3; fi; }
N0=$(said)
pn "0.5 mi|Turn right onto N Washington St" say
pn "0.3 mi|Turn right onto N Washington St"
pn "900 ft|Turn right onto N Washington St" say
pn "200 ft|Turn right onto N Washington St" say
pn "Rerouting…|" say
pn "Take exit 41 toward Easton|in 1.2 mi" say
pn "Talbot Health Center|Arrive on the right · 300 ft" say
pn "||end"
saidfile | grep "ms=" > $OUT/voice/said-all.txt
note "co-pilot said-file: $(wc -l < $OUT/voice/said-all.txt) lines, $N0 before the phone turns"
tail -n +$(( N0 + 1 )) $OUT/voice/said-all.txt > $OUT/voice/phone-raw.txt
sed 's/ | ms=.*//' $OUT/voice/phone-raw.txt > $OUT/voice/phone-turns.txt
sed -n 's/.*| ms=\([0-9]*\).*/\1 ms/p' $OUT/voice/phone-raw.txt | paste -sd ' ' > $OUT/voice/phone-turns-ms.txt
note "time to make each phone call on the emulator: $(cat $OUT/voice/phone-turns-ms.txt)"
cat $OUT/voice/phone-turns.txt | while read l; do note "phone turn → $l"; done
check "phone: first turn starts with a personality line" 'grep -qx "Route locked. Moving out. In half a mile, turn right onto North Washington Street." $OUT/voice/phone-turns.txt'
check "phone: 900 ft call" 'grep -qx "In nine hundred feet, turn right onto North Washington Street." $OUT/voice/phone-turns.txt'
check "phone: no call at 0.3 mi (no chatter)" '! grep -q "Zero point\|point three" $OUT/voice/phone-turns.txt'
check "phone: call at the turn" 'grep -qx "Turn right onto North Washington Street." $OUT/voice/phone-turns.txt'
check "phone: reroute line (one of the three)" 'grep -qx "Missed it. New route plotted.\|Change of plans. I.ve got another way.\|Detour. Adjusting course." $OUT/voice/phone-turns.txt'
check "phone: exit" 'grep -qx "In a mile, take exit forty one toward Easton. Stay sharp." $OUT/voice/phone-turns.txt'
check "phone: arrival" 'grep -q "^Talbot Health Center, on your right. \(Objective reached. Good work.\|We.re here. Stand down.\|Destination secured.\)$" $OUT/voice/phone-turns.txt'
# smoothness numbers (software-rendered emulator: for comparison between builds only)
adb shell dumpsys gfxinfo $PKG reset >/dev/null
go ajustes:7 4; for k in 1 2 3; do adb shell input swipe 640 500 640 170 300; done; go crv-home 3
go ajustes:4 4; go crv-home 3
note "frames: $(adb shell dumpsys gfxinfo $PKG | grep -E "Total frames rendered|Janky frames" | tr -s ' ' | tr '\n' ' ')"

# ───────── 10. 3D drive view + lane guidance: three simulated Maryland drives at 1024×600 ─────────
dlog() { adb shell run-as $PKG cat files/drive-log.txt </dev/null 2>/dev/null; }
if [ -f maryland.map ] && [ -f route-baltimore.json ]; then
  adb push maryland.map /data/local/tmp/maryland.map >/dev/null && adb shell chmod 644 /data/local/tmp/maryland.map
  adb shell run-as $PKG cp /data/local/tmp/maryland.map files/maryland.map; adb shell rm /data/local/tmp/maryland.map
  go "mapa-archivo:/data/data/$PKG/files/maryland.map" 8
  go ajustes:7 5
  tap_text "3D"; tap_text "Direction of travel"
  check "Map & weather shows «3D buildings»" 'seek "3D buildings"'
  check "Map & weather shows «Lane guidance»" 'seek "Lane guidance"'
  check "3D view is on" 'pref map_tilt | grep -q true'
  go crv-home 3
  adb shell am force-stop $COMP   # only the simulated car moves (the Companion relays this same device's GPS)
  for SC in easton us50 baltimore; do
    [ -f route-$SC.json ] || { note "no $SC route"; continue; }
    adb shell run-as $PKG rm -f files/drive-log.txt
    START=$(python3 -c "import json;s=json.load(open('expected-$SC.json'))['steps'][0];print(s['lon'],s['lat'])")
    adb emu geo fix $START >/dev/null; sleep 2
    adb push route-$SC.json /data/local/tmp/route.json >/dev/null; adb shell chmod 644 /data/local/tmp/route.json
    adb shell run-as $PKG cp /data/local/tmp/route.json files/route.json
    go "crv-sim-route:/data/data/$PKG/files/route.json" 6
    for k in $(seq 1 40); do dlog | grep -q "carriles: ruta con" && break; sleep 2; done
    note "$SC: $(dlog | grep "carriles: ruta con" | tail -1)"
    go crv-nav-dump 3
    go "mapa-zoom:17" 2
    MPS=$(python3 -c "import json;d=json.load(open('expected-$SC.json'))['distance'];b=30 if '$SC'=='us50' else 16;print(round(max(b, min(45, d/150)),1))")
    note "$SC drive: $(python3 -c "import json;print(round(json.load(open('expected-$SC.json'))['distance']))") m at $MPS m/s"
    adb shell "screenrecord --time-limit 170 --bit-rate 6000000 /sdcard/drive.mp4" </dev/null & REC=$!
    sleep 2; adb shell dumpsys gfxinfo $PKG reset >/dev/null; go "crv-sim-drive:$MPS" 1
    for k in $(seq 1 120); do
      sleep 2
      [ $((k % 6)) = 0 ] && adb shell screencap -p /sdcard/f.png </dev/null && adb pull /sdcard/f.png $OUT/drive-$SC-$(printf %03d $k).png >/dev/null
      [ $((k % 8)) = 0 ] && go crv-nav-dump 0
      logs | tail -3 | grep -q "simulación: llegó" && break
    done
    note "$SC frames: $(adb shell dumpsys gfxinfo $PKG | grep -E "Total frames rendered|Janky frames|90th percentile" | tr -s ' ' | tr '\n' ' ')"
    go crv-nav-dump 2
    sleep 2; adb shell pkill -INT screenrecord </dev/null; sleep 4; kill $REC 2>/dev/null
    adb pull /sdcard/drive.mp4 $OUT/drive-$SC.mp4 >/dev/null 2>&1
    dlog > $OUT/drive-log-$SC.txt
    cp expected-$SC.json $OUT/drive-expected-$SC.json
    check "$SC: the simulated drive reached the end of the route" 'logs | tail -40 | grep -q "simulación: llegó"'
    check "$SC: map drew 3D buildings" 'grep -o "edificios=[0-9]*" $OUT/drive-log-$SC.txt | grep -qv "edificios=0$"'
    note "$SC buildings per frame: $(grep -o "edificios=[0-9]*" $OUT/drive-log-$SC.txt | tr '\n' ' ')"
    go crv-sim-stop 1; go crv-nav-stop 2
  done
  # phone-first mode: 3D map + the phone's turn banner; no lanes or route line (the phone doesn't send them)
  go crv-nav-app:phone 4
  go "crv-phone-nav:800 ft|Turn right onto Dover St" 4
  go crv-nav-dump 2; shot 16-phone-first-3d
  check "phone-first: StradaOS's own route is off" 'dlog | tail -1 | grep -q "ruta=no"'
  check "phone-first: the phone's turn banner shows" 'dlog | tail -1 | grep -q "telefono=si"'
  check "phone-first: no lane arrows (the phone sends none)" 'dlog | tail -1 | grep -q "carrilesVisibles=no"'
  check "phone-first: map stays in 3D" 'dlog | tail -1 | grep -q "3d=true"'
  go "crv-phone-nav:||end" 2; go crv-nav-app:internal 2
else fail "drive test inputs missing (map or routes)"; fi

adb logcat -d -b crash 2>/dev/null | grep -A 25 "FATAL EXCEPTION" | head -120 > $OUT/crashes.txt
check "no crashes during the whole test" '[ ! -s $OUT/crashes.txt ]'
logs > $OUT/stradaos-log.txt
echo "---"; echo "failures: $FAILS"
[ $FAILS = 0 ]
