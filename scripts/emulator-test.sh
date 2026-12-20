#!/usr/bin/env bash
# Installs the client in an emulator and passes real traffic through a local VLESS server.
set -euo pipefail
PKG=com.panksvpn.client
ID=b831381d-6324-4d53-ad4f-8cda48b30811
OUT="${OUT:-emulator-results}"; mkdir -p "$OUT"
adb logcat -c
# The on-screen keyboard would cover the rows that the script has to tap.
adb shell settings put secure show_ime_with_hard_keyboard 0
server() { cat > "/tmp/server$1.json" <<JSON
{"log":{"loglevel":"info"},"inbounds":[{"listen":"0.0.0.0","port":$1,"protocol":"vless","settings":{"clients":[{"id":"$ID"}],"decryption":"none"},"streamSettings":{"network":"tcp"}}],"outbounds":[{"protocol":"freedom"}]}
JSON
./xray-host run -c "/tmp/server$1.json" > "$OUT/server-$1.log" 2>&1 & }
server 18443; FIRST=$!
server 18444; SECOND=$!
finish() { code=$?; if [ "$code" != 0 ]; then ui; echo "Error: on screen now: $(grep -oE '(text|content-desc)="[^"]+"' "$OUT/ui.xml" | cut -d'"' -f2 | tr '\n' '|' | cut -c1-700)"; adb logcat -d -s PanksAdmin | tail -12 | cut -c1-160 | sed "s/^/Error: /"; fi; adb exec-out screencap -p > "$OUT/last.png" || true; adb logcat -d > "$OUT/logcat.txt" || true; kill $FIRST $SECOND ${SUBSRV:-} 2>/dev/null || true; pkill -f subserver.py 2>/dev/null || true; }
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
type_slowly() { sleep 1; for c in $(echo "$1" | grep -o .); do adb shell input text "$c"; sleep 0.2; done; }
open_apps() { tap "Настройки"; wait_text "Приложения через VPN"; tap "Приложения через VPN"; wait_text "Только выбранные"; }
close_apps() { adb shell input keyevent KEYCODE_BACK; sleep 1; ui; grep -q "Показать системные" "$OUT/ui.xml" && adb shell input keyevent KEYCODE_BACK; sleep 2
  adb shell input keyevent KEYCODE_BACK; sleep 12; wait_text 'text="Подключено"'; }
open_apps; tap "Все, кроме выбранных"; wait_text "Поиск приложения"; tap "Поиск приложения"; type_slowly com.android.shell
tap_row() { python3 - "$OUT/ui.xml" "$1" <<'PY' | xargs adb shell input tap
import re,sys,xml.etree.ElementTree as E
# The same text also stands in the search field, so only the last one is the row.
m=[n for n in E.parse(sys.argv[1]).iter('node') if n.get('text')==sys.argv[2] and 'EditText' not in n.get('class')]
a=list(map(int,re.findall(r'\d+',m[-1].get('bounds')))); print((a[0]+a[2])//2,(a[1]+a[3])//2)
PY
}
tap "Показать системные"; sleep 2; ui; tap_row com.android.shell
sleep 1; adb exec-out screencap -p > "$OUT/6-apps.png"
close_apps
probe 1.0.0.1; if seen 1.0.0.1; then fail "an excluded app went through the VPN"; fi
echo "OK excluded app bypasses the VPN"
pick() { tap "Поиск приложения"; type_slowly "$1"; tap "Показать системные"; sleep 2; ui; tap_row "$1"; sleep 1; }
# "Only selected" with a different app chosen: the shell must stay outside.
open_apps; tap "Только выбранные"; wait_text "Поиск приложения"; pick com.android.settings; close_apps
probe 1.0.0.3; if seen 1.0.0.3; then fail "an app that was not selected went through the VPN"; fi
echo "OK an app that is not selected bypasses the VPN"
open_apps; wait_text "Поиск приложения"; pick com.android.shell; close_apps
probe 1.0.0.2; seen 1.0.0.2 || fail "a selected app did not use the VPN"
echo "OK only the selected app uses the VPN"
tap "Отключить"; wait_text 'text="Отключено"'
no_crash "$PKG"
echo "OK disconnect, no client crashes"

# Routing rules from a subscription, the way 3x-ui sends them. The test build reads the subscription over plain HTTP
# from the host. 1.1.1.1 must go direct (absent from the server log but answering), 1.0.0.1 must be blocked,
# 9.9.9.9 must go through the server.
if [ -n "${3:-}" ]; then
  adb uninstall $PKG > /dev/null
  adb install -r "$3"; adb shell pm grant $PKG android.permission.POST_NOTIFICATIONS
  RULES='{"Name":"Тест","GlobalProxy":"true","RouteOrder":"block-direct-proxy","DirectIp":["1.1.1.1/32"],"BlockIp":["1.0.0.1/32"],"DirectSites":["full:one.one.one.one"],"BlockSites":[],"ProxySites":[],"ProxyIp":[]}'
  cat > /tmp/subserver.py <<'PY'
import base64, http.server, sys
uid, rules = sys.argv[1], sys.argv[2]
body = base64.b64encode(f"vless://{uid}@10.0.2.2:18443?type=tcp#%F0%9F%87%AB%F0%9F%87%AE%20Finland\n".encode())
class H(http.server.BaseHTTPRequestHandler):
    def do_GET(self):
        self.send_response(200)
        self.send_header("Subscription-Userinfo", "upload=1024; download=2048; total=0; expire=0")
        self.send_header("Profile-Title", "base64:" + base64.b64encode("Тестовая подписка".encode()).decode())
        self.send_header("Announce", "base64:" + base64.b64encode("Продление до 24 числа".encode()).decode())
        self.send_header("Routing-Enable", "true")
        self.send_header("Routing", "happ://routing/onadd/" + base64.b64encode(rules.encode()).decode())
        self.end_headers(); self.wfile.write(body)
    def log_message(self, *a): pass
http.server.HTTPServer(("0.0.0.0", 18080), H).serve_forever()
PY
  # Its own output file: a background program holding the script's output keeps the CI step open.
  python3 /tmp/subserver.py "$ID" "$RULES" > "$OUT/subscription-server.log" 2>&1 < /dev/null &
  SUBSRV=$!
  adb shell am start -W -n $PKG/com.panksvpn.client.ClientActivity
  wait_text "Отключено"
  adb shell "am start -a android.intent.action.VIEW -d 'panksvpn://add?url=http%3A%2F%2F10.0.2.2%3A18080%2Fsub%2Fb98vpxlth2ojg3y8' $PKG"
  wait_text "Добавить подключение?"; tap "Добавить"
  wait_text "Тестовая подписка"; wait_text "ID b98vpxlth2ojg3y8"; wait_text "Продление до 24 числа"; wait_text " / ∞"
  adb exec-out screencap -p > "$OUT/10-subscription.png"
  tap "Обновить подписку"; wait_text "обновлена: серверов 1"
  tap "Подключить"
  for _ in $(seq 1 10); do ui; if grep -q 'text="OK"' "$OUT/ui.xml"; then tap OK; break; fi; sleep 1; done
  wait_text 'text="Подключено"' 45
  : > "$OUT/server-18443.log.mark"; MARK=$(wc -l < "$OUT/server-18443.log")
  after() { tail -n +"$((MARK + 1))" "$OUT/server-18443.log"; }
  answer() { adb shell "printf 'HEAD / HTTP/1.0\r\n\r\n' | toybox nc -w 8 $1 80" 2>/dev/null | head -c 12; }
  out=$(answer 1.1.1.1); sleep 1
  [ -n "$out" ] || fail "a direct address did not answer"
  if after | grep -q "tcp:1.1.1.1:80"; then fail "a direct address went through the server"; fi
  echo "OK direct rule: 1.1.1.1 answered without the server"
  # A site chosen by name, the way a browser opens it: the phone may pick its IPv6 address, which the emulator
  # (like many networks) cannot reach directly.
  named=$(adb shell "printf 'HEAD / HTTP/1.1\r\nHost: one.one.one.one\r\nConnection: close\r\n\r\n' | toybox nc -w 8 one.one.one.one 80" 2>/dev/null | head -c 12); sleep 1
  [ -n "$named" ] || fail "a site sent direct by name did not open"
  if after | grep -q "one.one.one.one:80"; then fail "a site sent direct by name went through the server"; fi
  echo "OK direct rule by site name"
  out=$(answer 1.0.0.1); sleep 1
  [ -z "$out" ] || fail "a blocked address answered"
  if after | grep -q "tcp:1.0.0.1:80"; then fail "a blocked address went through the server"; fi
  echo "OK block rule: 1.0.0.1 did not answer"
  answer 9.9.9.9 > /dev/null; sleep 1
  after | grep -q "tcp:9.9.9.9:80" || fail "other traffic did not go through the server"
  echo "OK everything else goes through the server"
  tap "Настройки"; wait_text "Что идёт через VPN"
  read -r SW SH < <(adb shell wm size | grep -o '[0-9]*x[0-9]*' | tail -1 | tr x ' ')
  for _ in 1 2 3; do ui; grep -q "Применены правила сервера" "$OUT/ui.xml" && break; adb shell input swipe $((SW / 2)) $((SH * 3 / 4)) $((SW / 2)) $((SH * 3 / 10)) 400; sleep 1; done
  wait_text "Применены правила сервера"; adb exec-out screencap -p > "$OUT/11-rules.png"
  adb shell input keyevent KEYCODE_BACK; sleep 1
  tap "Проверить доступность"; wait_text " мс"
  tap "Отключить"; wait_text 'text="Отключено"'
  kill $SUBSRV 2>/dev/null || true
  no_crash "$PKG"
  echo "OK subscription card, routing rules and ping"
fi
# The one-tap switch of the widget, tile and shortcuts: switching off when nothing runs must simply close.
adb shell am start -W -a com.wdtt.plus.action.DISCONNECT -n "$PKG/com.panksvpn.client.PanksControlActivity" > /dev/null; sleep 3
no_crash "$PKG"
adb shell dumpsys package "$PKG" | grep -q "PanksTileService" || fail "the quick-settings tile is not registered"
echo "OK one-tap switch"
# The admin app installs over real SSH on this disposable machine. The domain does not exist, so the installer must
# stop at the DNS check and the app must show its reason.
ROOTPW="t$(openssl rand -hex 8)"; echo "root:$ROOTPW" | sudo chpasswd
command -v sshd > /dev/null || [ -x /usr/sbin/sshd ] || sudo apt-get install -y -qq openssh-server
sudo mkdir -p /run/sshd; sudo ssh-keygen -A > /dev/null
sudo /usr/sbin/sshd -p 2222 -o PermitRootLogin=yes -o PasswordAuthentication=yes -o UsePAM=yes -o PidFile=none -o "Subsystem=sftp internal-sftp" -f /dev/null
sudo systemctl stop nginx apache2 2> /dev/null || true
# Newer runners keep a helper on port 443, which the installer rightly refuses; move it out of the way as in server-test.sh.
if sudo ss -Hltnp 'sport = :443' | grep -q outbound-proxy; then
  unit="$(systemctl list-units --type=service --no-legend 2>/dev/null | awk '{print $1}' | grep -i outbound | head -1 || true)"
  if [ -n "$unit" ]; then sudo systemctl stop "$unit"; else sudo pkill -x outbound-proxy || true; fi
  sleep 1
fi
adb install -r "$2"; adb shell pm grant com.panksvpn.admin android.permission.POST_NOTIFICATIONS
adb shell am start -W -n com.panksvpn.admin/.AdminActivity
wait_text "Серверов пока нет"; adb exec-out screencap -p > "$OUT/7-admin.png"
tap "Пользователи"; wait_text "Сначала добавьте сервер"; tap "Серверы"; wait_text "Серверов пока нет"
tap "Ещё"; wait_text "Сохранить резервную копию"; wait_text "Вход по отпечатку или PIN"; wait_text "Уведомлять о проблемах серверов"
adb shell input keyevent KEYCODE_BACK; sleep 1; wait_text "Серверов пока нет"
tap "Установить новый сервер"; wait_text "Доступ к серверу"
read -r W H <<< "$(adb shell wm size | grep -oE '[0-9]+x[0-9]+' | tail -1 | tr x ' ')"
find_text() { for _ in $(seq 1 12); do ui; grep -qF "\"$1\"" "$OUT/ui.xml" && return 0; adb shell input swipe $((W / 2)) $((H * 7 / 10)) $((W / 2)) $((H * 4 / 10)) 400; sleep 1; done; fail "no \"$1\" on the form"; }
fill() { find_text "$1"; tap "$1"; type_slowly "$2"; }
fill "Название, его увидят пользователи" Test; fill "IP-адрес" 10.0.2.2
find_text "Порт SSH"; tap "Порт SSH"; adb shell input keyevent KEYCODE_MOVE_END; for _ in 1 2 3; do adb shell input keyevent KEYCODE_DEL; done; type_slowly 2222
fill "Пароль" "$ROOTPW"; fill "Домен" nowhere.panks-test.invalid
find_text "Принимаю условия Let’s Encrypt, чтобы получить сертификат"; tap "Принимаю условия Let’s Encrypt, чтобы получить сертификат"
find_text "Установить"; tap "Установить"
wait_text "Это ваш сервер?"; wait_text "SHA256:"; adb exec-out screencap -p > "$OUT/8-key.png"
tap "Доверять и продолжить"
wait_text "Домен nowhere.panks-test.invalid не найден" 200; adb exec-out screencap -p > "$OUT/9-reason.png"
if ls -d /tmp/panksvpn-* > /dev/null 2>&1; then fail "the installer left its files on the server"; fi
no_crash "com.panksvpn.admin"
echo "OK admin app: SSH, server key question, upload, installer and its reason"
echo "::notice title=Emulator::VLESS, server routing rules (direct, block, proxy), per-app routing in both modes, failover in about $((i * 3)) s and the admin app's SSH installation passed"
