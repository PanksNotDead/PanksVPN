#!/usr/bin/env bash
# Runs the real installer on this disposable machine (root, systemd) and checks the result from outside.
# Usage: server-test.sh <panel.tar.gz> <wdtt-server>
set -euo pipefail
root="$(cd "$(dirname "$0")/.." && pwd)"; D=vpn.panks.test
fail() { sudo ss -ltnp >&2; echo "AssertionError: $1" >&2; sudo tail -n 40 /var/log/panksvpn-install.log >&2 || true; sudo journalctl -u x-ui -n 25 --no-pager >&2 || true; exit 1; }
echo "127.0.0.1 $D" | sudo tee -a /etc/hosts > /dev/null
sudo systemctl stop apache2 nginx 2> /dev/null || true
# Newer runners keep a helper on 127.0.0.2:443; a real VPN server needs that port, so it is moved out of the way.
if sudo ss -Hltnp 'sport = :443' | grep -q outbound-proxy; then
  unit="$(systemctl list-units --type=service --no-legend 2>/dev/null | awk '{print $1}' | grep -i outbound | head -1 || true)"
  echo "Port 443 is held by outbound-proxy (unit: ${unit:-none}), stopping it for the test"
  if [ -n "$unit" ]; then sudo systemctl stop "$unit"; else sudo pkill -x outbound-proxy || true; fi
  sleep 1
fi
echo "Listening before the test:"; sudo ss -ltnup
prepare() { # mode
  dir="$(mktemp -d)"; cp "$root/app/src/admin/assets/install-server.sh" "$root/app/src/main/assets/deploy.sh" "$dir/"; cp "$2" "$dir/wdtt-server"
  echo '<h1>Panks stub page</h1>' > "$dir/index.html"
  cat > "$dir/config.env" <<ENV
MODE='$1'
DOMAIN='$D'
PANEL_PORT='2053'
SUB_PORT='2096'
WDTT_PORT='56000'
SSH_PORT='22'
PANEL_URL='https://example.invalid/'
PANEL_SHA256='$(sha256sum "$3" | cut -d' ' -f1)'
PANEL_FILE='$(realpath "$3")'
TLS_MODE='selfsigned'
ENV
}
refused() { out="$(sudo bash "$dir/install-server.sh" || true)"; grep -q "PANKS_ERROR|$1" <<< "$out"; }
prepare update "$2" "$1"
refused "Этот сервер ставили не через" || fail "update on a foreign server was not refused"
prepare install "$2" "$1"; sudo bash "$dir/install-server.sh" | tee /tmp/install.out
[ ! -e "$dir" ] || fail "secrets were left in $dir"
grep -q "^PANKS_RESULT|" /tmp/install.out || fail "the installer did not finish"
echo "OK installed"
prepare install "$2" "$1"; refused "На сервере уже есть 3x-ui" || fail "a second installation was not refused"
export PANKS_RESULT="$(grep '^PANKS_RESULT|' /tmp/install.out | cut -d'|' -f2)" PANKS_LINK_FILE=/tmp/link.txt
(cd "$root" && ./gradlew :app:testAdminDebugUnitTest --no-build-cache --tests 'com.panksvpn.admin.*')
[ -s /tmp/link.txt ] || fail "the test against the real panel did not run"
echo "OK panel, users, WDTT and subscription"

cat > /tmp/xc.py <<'PY'
import json,sys,urllib.parse as u
l=u.urlsplit(open('/tmp/link.txt').read().strip()); q=dict(u.parse_qsl(l.query))
print(json.dumps({"inbounds":[{"port":10808,"listen":"127.0.0.1","protocol":"socks"}],"outbounds":[{"protocol":"vless","settings":{"vnext":[{"address":"127.0.0.1","port":l.port,"users":[{"id":l.username,"encryption":"none","flow":q.get("flow","")}]}]},"streamSettings":{"network":"tcp","security":"reality","realitySettings":{"serverName":q["sni"],"fingerprint":q["fp"],"publicKey":q["pbk"],"shortId":q["sid"],"spiderX":q.get("spx","/")}}}]}))
PY
python3 /tmp/xc.py > /tmp/xc.json
sudo cp /usr/local/x-ui/bin/xray-linux-amd64 /tmp/xray-client; sudo chmod 755 /tmp/xray-client
/tmp/xray-client run -c /tmp/xc.json > /tmp/xc.log 2>&1 & XC=$!
ok=; for _ in $(seq 1 15); do sleep 2; if curl -fsS -m 10 -x socks5h://127.0.0.1:10808 https://example.com 2> /dev/null | grep -q "Example Domain"; then ok=1; break; fi; done
kill $XC || true; [ -n "$ok" ] || { cat /tmp/xc.log >&2; fail "no traffic through VLESS Reality"; }
echo "OK traffic through VLESS Reality"
curl -ksS -m 10 "https://$D/" | grep -q "Panks stub page" || fail "the stub site is not shown on 443"
[ "$(curl -s -o /dev/null -w '%{redirect_url}' "http://$D/")" = "https://$D/" ] || fail "no redirect from http"
echo "OK stub site"
base="$(echo "$PANKS_RESULT" | base64 -d | python3 -c 'import json,sys;print(json.load(sys.stdin)["panelUrl"])')"
if grep -iE "sponsor|donate" <<< "$(curl -ks "$base/")"; then fail "ads in the panel"; fi
[ "$(curl -ks -o /dev/null -w '%{http_code}' "$base/sponsors")" = 404 ] || fail "the sponsor route still answers"
prepare update "$2" "$1"; sed -i "s/^PANEL_SHA256=.*/PANEL_SHA256='$(printf '0%.0s' {1..64})'/" "$dir/config.env"
refused "Контрольная сумма панели не совпала" || fail "a damaged archive was not refused"
prepare update "$2" "$1"; out="$(sudo bash "$dir/install-server.sh" || true)"; grep -q "^PANKS|100|Панель обновлена" <<< "$out" || fail "update failed: $out"
sleep 4; [ "$(curl -ks -o /dev/null -w '%{http_code}' "$base/")" = 200 ] || fail "the panel is down after the update"
# The phone loses its SSH connection mid-update when its VPN runs through this server: the update must still finish.
prepare update "$2" "$1"; marks=$(sudo grep -c "Панель обновлена" /var/log/panksvpn-install.log || true)
sudo bash "$dir/install-server.sh" > /tmp/update-hup.out 2>&1 & runner=$!
for _ in $(seq 1 120); do grep -q "Обновляю панель" /tmp/update-hup.out && break; sleep 0.5; done
sudo kill -HUP "$runner"; sleep 1
for _ in $(seq 1 60); do [ "$(sudo grep -c "Панель обновлена" /var/log/panksvpn-install.log)" -gt "$marks" ] && break; sleep 1; done
[ "$(sudo grep -c "Панель обновлена" /var/log/panksvpn-install.log)" -gt "$marks" ] || fail "the update stopped with the connection: $(sudo tail -5 /var/log/panksvpn-install.log)"
systemctl is-active --quiet x-ui || fail "the panel is stopped after a dropped connection"
echo "OK update finishes after the connection drops"
# A server linked to the Russian exit by version 1.7.0: its service runs the panel's own Xray file.
sudo install -d /etc/panksvpn
printf '{"inbounds":[{"listen":"127.0.0.1","port":12399,"protocol":"socks"}],"outbounds":[{"protocol":"freedom"}]}' | sudo tee /etc/panksvpn/ru-xray.json > /dev/null
printf '[Service]\nExecStart=/usr/local/x-ui/bin/xray-linux-amd64 run -c /etc/panksvpn/ru-xray.json\nRestart=always\n[Install]\nWantedBy=multi-user.target\n' | sudo tee /etc/systemd/system/panks-ru.service > /dev/null
sudo systemctl daemon-reload; sudo systemctl start panks-ru; sleep 2
systemctl is-active --quiet panks-ru || fail "the fake 1.7.0 exit service did not start"
prepare update "$2" "$1"; out="$(sudo bash "$dir/install-server.sh" || true)"
grep -q "^PANKS|100|Панель обновлена" <<< "$out" || fail "update with a 1.7.0 exit link failed: $out"
systemctl is-active --quiet x-ui || fail "the panel is stopped after updating a server linked to the exit"
systemctl is-active --quiet panks-ru || fail "the exit service did not come back after the update"
grep -q "ExecStart=/usr/local/lib/panksvpn/xray" /etc/systemd/system/panks-ru.service || fail "the exit service still uses the panel's Xray"
sudo systemctl disable --now panks-ru > /dev/null 2>&1; sudo rm -f /etc/systemd/system/panks-ru.service; sudo systemctl daemon-reload
echo "OK update of a server linked to the Russian exit"
# Any failure after the panel stopped puts the old panel back and starts it.
prepare update "$2" "$1"; sudo chattr +i /usr/bin/x-ui 2> /dev/null || true
out="$(sudo bash "$dir/install-server.sh" || true)"; sudo chattr -i /usr/bin/x-ui 2> /dev/null || true
if grep -q "^PANKS_ERROR|" <<< "$out"; then
  grep -q "возвращена прежняя версия" <<< "$out" || fail "a failed update did not say it rolled back: $out"
  sleep 3; systemctl is-active --quiet x-ui || fail "the panel stayed stopped after a failed update"
  echo "OK a failed update puts the panel back"
fi
systemctl is-active --quiet wdtt || fail "WDTT stopped"
for unit in x-ui wdtt; do sudo grep -q GOMEMLIMIT "/etc/systemd/system/$unit.service.d/panksvpn.conf" || fail "no memory limit for $unit"; done
grep -q '^worker_processes 1;' /etc/nginx/nginx.conf || fail "nginx still starts a worker per core"
[ "$(sysctl -n net.ipv4.icmp_echo_ignore_all)" = 1 ] || fail "the server still answers ping"
if grep -qw bbr /proc/sys/net/ipv4/tcp_available_congestion_control; then [ "$(sysctl -n net.ipv4.tcp_congestion_control)" = bbr ] || fail "BBR is available but not used"; fi
[ "$(sysctl -n net.core.rmem_max)" -ge 7500000 ] || fail "the UDP buffers were not raised"
if ping -c 1 -W 2 127.0.0.1 > /dev/null 2>&1; then fail "ping got an answer"; fi
echo "OK no answer to ping"
mem() { ps -C "$1" -o rss= | awk '{s+=$1} END {printf "%d", s/1024}'; }
usage="x-ui $(mem x-ui) MB, xray $(ps -eo rss=,comm= | awk '$2 ~ /^xray/ {s+=$1} END {printf "%d", s/1024}') MB, WDTT $(ps -eo rss=,args= | awk '$2 ~ /wdtt/ {s+=$1} END {printf "%d", s/1024}') MB, nginx $(mem nginx) MB"
echo "Memory: $usage"
echo "::notice title=Server memory::$usage"
echo "::notice title=Server::Installer, users, WDTT access, subscription, VLESS Reality traffic, stub site and update passed on a real machine"
