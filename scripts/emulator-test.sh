#!/usr/bin/env bash
# Installs the client in an emulator and passes real traffic through a local VLESS server.
set -euo pipefail
PKG=com.panksvpn.client
ID=b831381d-6324-4d53-ad4f-8cda48b30811
OUT="${OUT:-emulator-results}"; mkdir -p "$OUT"
adb logcat -c
cat > /tmp/server.json <<JSON
{"log":{"loglevel":"info"},"inbounds":[{"listen":"0.0.0.0","port":18443,"protocol":"vless","settings":{"clients":[{"id":"$ID"}],"decryption":"none"},"streamSettings":{"network":"tcp"}}],"outbounds":[{"protocol":"freedom"}]}
JSON
./xray-host run -c /tmp/server.json > "$OUT/xray-server.log" 2>&1 & SERVER=$!
finish() { adb exec-out screencap -p > "$OUT/last.png" || true; adb logcat -d > "$OUT/logcat.txt" || true; kill $SERVER || true; }
trap finish EXIT

ui() { adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1 || true; adb exec-out cat /sdcard/ui.xml 2>/dev/null > "$OUT/ui.xml" || true; }
wait_text() { for _ in $(seq 1 "${2:-30}"); do ui; grep -q "$1" "$OUT/ui.xml" && return 0; sleep 2; done; echo "Not found: $1" >&2; return 1; }
# Taps the centre of the first element whose text or description is exactly $1.
tap() { ui; python3 - "$OUT/ui.xml" "$1" <<'PY' | xargs adb shell input tap
import re,sys,xml.etree.ElementTree as E
for n in E.parse(sys.argv[1]).iter('node'):
    if sys.argv[2] in (n.get('text'),n.get('content-desc')):
        a=list(map(int,re.findall(r'\d+',n.get('bounds')))); print((a[0]+a[2])//2,(a[1]+a[3])//2); break
else: sys.exit('No element: '+sys.argv[2])
PY
}

adb install -r "$1"
adb shell pm grant $PKG android.permission.POST_NOTIFICATIONS
adb shell am start -W -n $PKG/com.panksvpn.client.ClientActivity
wait_text "Отключено"; adb exec-out screencap -p > "$OUT/1-start.png"
adb shell "am start -a android.intent.action.VIEW -d 'vless://$ID@10.0.2.2:18443?type=tcp#Test' $PKG"
wait_text "Добавить подключение?"; tap "Добавить"
wait_text "Добавленные вручную"; adb exec-out screencap -p > "$OUT/2-server.png"
tap "Подключить"
for _ in $(seq 1 10); do ui; if grep -q 'text="OK"' "$OUT/ui.xml"; then tap OK; break; fi; sleep 1; done
wait_text "Подключено" 45; adb exec-out screencap -p > "$OUT/3-connected.png"
grep -q "gstatic.com" "$OUT/xray-server.log"
adb shell dumpsys connectivity | grep -q "VPN"
# Traffic of another app must go through the server too.
adb shell am start -a android.intent.action.VIEW -d http://example.com >/dev/null; sleep 12
grep -q "example.com\|tcp:.*:80\|1.1.1.1:53" "$OUT/xray-server.log"
adb shell am start -W -n $PKG/com.panksvpn.client.ClientActivity
wait_text "Подключено"; tap "Отключить"; wait_text "Отключено"
! adb logcat -d -b crash | grep -q "$PKG"
echo "Emulator test passed"
