#!/usr/bin/env bash
# Installs the client in an emulator and passes real traffic through a local VLESS server.
set -euo pipefail
PKG=com.panksvpn.client
ID=b831381d-6324-4d53-ad4f-8cda48b30811
OUT="${OUT:-emulator-results}"; mkdir -p "$OUT"
adb logcat -c
server() { cat > "/tmp/server$1.json" <<JSON
{"log":{"loglevel":"info"},"inbounds":[{"listen":"0.0.0.0","port":$1,"protocol":"vless","settings":{"clients":[{"id":"$ID"}],"decryption":"none"},"streamSettings":{"network":"tcp"}}],"outbounds":[{"protocol":"freedom"}]}
JSON
./xray-host run -c "/tmp/server$1.json" > "$OUT/server-$1.log" 2>&1 & }
server 18443; FIRST=$!
server 18444; SECOND=$!
finish() { adb exec-out screencap -p > "$OUT/last.png" || true; adb logcat -d > "$OUT/logcat.txt" || true; kill $FIRST $SECOND 2>/dev/null || true; }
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
wait_text "Добавленные вручную"
# The server added last is the selected one.
adb shell "am start -a android.intent.action.VIEW -d 'vless://$ID@10.0.2.2:18444?type=tcp#Second' $PKG"
wait_text "Добавить подключение?"; tap "Добавить"; wait_text "Second"; adb exec-out screencap -p > "$OUT/2-server.png"
tap "Подключить"
for _ in $(seq 1 10); do ui; if grep -q 'text="OK"' "$OUT/ui.xml"; then tap OK; break; fi; sleep 1; done
wait_text 'text="Подключено"' 45; adb exec-out screencap -p > "$OUT/3-connected.png"
no_crash() { if adb logcat -d -b crash | grep -E "$1"; then echo "AssertionError: $1 crashed" >&2; exit 1; fi; }
adb shell dumpsys connectivity | grep -q "VPN CONNECTED\|Transports: .*VPN"
# The command line is not our app, so its request proves that other programs go through the server.
if grep -q "tcp:1.1.1.1:80" "$OUT/server-18444.log"; then echo "AssertionError: unexpected early traffic" >&2; exit 1; fi
adb shell "printf 'HEAD / HTTP/1.0\r\n\r\n' | toybox nc -w 10 1.1.1.1 80" || true
grep -q "tcp:1.1.1.1:80" "$OUT/server-18444.log"
echo "OK traffic of other programs"
# The server in use dies: the app must move to the other one by itself.
BEFORE=$(grep -c "accepted" "$OUT/server-18443.log" || true)
kill $SECOND
for i in $(seq 1 60); do
  sleep 3
  NOW=$(grep -c "accepted" "$OUT/server-18443.log" || true)
  [ "$NOW" -gt "$BEFORE" ] && break
  [ "$i" -lt 60 ] || { echo "AssertionError: no failover" >&2; exit 1; }
done
echo "OK failover after about $((i * 3)) s"
adb shell "printf 'HEAD / HTTP/1.0\r\n\r\n' | toybox nc -w 10 1.1.1.1 80" || true
grep -q "tcp:1.1.1.1:80" "$OUT/server-18443.log"
wait_text 'text="Подключено"'; adb exec-out screencap -p > "$OUT/4-failover.png"
# Per-app routing, with Android's own "shell" app as the subject: its requests are easy to trigger and to see on the server.
probe() { adb shell "printf 'HEAD / HTTP/1.0\\r\\n\\r\\n' | toybox nc -w 10 $1 80" || true; sleep 1; }
seen() { grep -q "tcp:$1:80" "$OUT/server-18443.log"; }
fail() { echo "AssertionError: $1" >&2; exit 1; }
open_apps() { tap "Настройки"; wait_text "Приложения через VPN"; tap "Приложения через VPN"; wait_text "Только выбранные"; }
close_apps() { adb shell input keyevent KEYCODE_BACK; sleep 1; ui; grep -q "Показать системные" "$OUT/ui.xml" && adb shell input keyevent KEYCODE_BACK; sleep 2
  adb shell input keyevent KEYCODE_BACK; sleep 12; wait_text 'text="Подключено"'; }
open_apps; tap "Все, кроме выбранных"; wait_text "Поиск приложения"; tap "Поиск приложения"; adb shell input text com.android.shell
tap_switch() { ui; python3 - "$OUT/ui.xml" <<'PY' | xargs adb shell input tap
import re,sys,xml.etree.ElementTree as E
for n in E.parse(sys.argv[1]).iter('node'):
    if n.get('checkable')=='true' and 'RadioButton' not in n.get('class') and 'CheckBox' not in n.get('class'):
        a=list(map(int,re.findall(r'\d+',n.get('bounds')))); print((a[0]+a[2])//2,(a[1]+a[3])//2); break
PY
}
tap_switch; sleep 2; ui
# The second match is the row; the first one is the search field.
python3 - "$OUT/ui.xml" <<'PY' | xargs adb shell input tap
import re,sys,xml.etree.ElementTree as E
m=[n for n in E.parse(sys.argv[1]).iter('node') if n.get('text')=='com.android.shell' and 'EditText' not in n.get('class')]
a=list(map(int,re.findall(r'\d+',m[-1].get('bounds')))); print((a[0]+a[2])//2,(a[1]+a[3])//2)
PY
sleep 1; adb exec-out screencap -p > "$OUT/6-apps.png"
close_apps
probe 1.0.0.1; if seen 1.0.0.1; then fail "an excluded app went through the VPN"; fi
echo "OK excluded app bypasses the VPN"
# The same app in "only selected": the list is separate, so first it is refused when empty, then chosen.
open_apps; tap "Только выбранные"; sleep 1; ui
python3 - "$OUT/ui.xml" <<'PY' | xargs adb shell input tap
import re,sys,xml.etree.ElementTree as E
m=[n for n in E.parse(sys.argv[1]).iter('node') if n.get('checkable')=='true' and 'RadioButton' not in n.get('class') and 'CheckBox' not in n.get('class')]
a=list(map(int,re.findall(r'\d+',m[0].get('bounds')))); print((a[0]+a[2])//2,(a[1]+a[3])//2)
PY
tap "Поиск приложения"; adb shell input text com.android.shell; sleep 2; ui
python3 - "$OUT/ui.xml" <<'PY' | xargs adb shell input tap
import re,sys,xml.etree.ElementTree as E
m=[n for n in E.parse(sys.argv[1]).iter('node') if n.get('text')=='com.android.shell' and 'EditText' not in n.get('class')]
a=list(map(int,re.findall(r'\d+',m[-1].get('bounds')))); print((a[0]+a[2])//2,(a[1]+a[3])//2)
PY
close_apps
probe 9.9.9.9; probe 1.0.0.2; seen 1.0.0.2 || fail "a selected app did not use the VPN"
adb shell dumpsys connectivity | grep -oE "Uids: <[^>]*>" | sort -u > "$OUT/vpn-uids.txt" || true
grep -q "2000-2000" "$OUT/vpn-uids.txt" || { cat "$OUT/vpn-uids.txt"; fail "the VPN is not limited to the selected app"; }
echo "OK only the selected app uses the VPN"
tap "Отключить"; wait_text 'text="Отключено"'
no_crash "$PKG"
echo "OK disconnect, no client crashes"
adb install -r "$2"
adb shell am start -W -n com.panksvpn.admin/com.wdtt.plus.MainActivity
sleep 12; adb exec-out screencap -p > "$OUT/5-admin.png"
adb shell pidof com.panksvpn.admin >/dev/null
no_crash "com.panksvpn.admin"
echo "OK admin app starts"
echo "::notice title=Emulator::VLESS, other programs' traffic, per-app routing both ways, failover in about $((i * 3)) s, disconnect and admin start passed"
