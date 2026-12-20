#!/usr/bin/env bash
# Checks ru-exit.sh on this disposable machine (root, systemd).
# A fake WDTT client in a network namespace opens a "Russian" address. Its connection must be taken by the local Xray
# and carried as VLESS Reality on TCP 443 to a fake exit in another namespace, which reaches the address itself.
# Other addresses leave directly. Then unlink must leave nothing behind.
set -euo pipefail
set -x
root="$(cd "$(dirname "$0")/.." && pwd)"
RU=77.88.8.8 # Yandex DNS: in the list of Russian addresses.
XRAY=/usr/local/x-ui/bin/xray-linux-amd64
fail() { echo "AssertionError: $1" >&2; sudo tail -n 30 /var/log/panksvpn-install.log >&2 || true; sudo journalctl -u panks-ru -n 30 --no-pager >&2 || true; cat /tmp/rx-xray.log >&2 || true; exit 1; }
run() { # key=value ...: runs ru-exit.sh with these settings, prints its output
  local dir; dir="$(mktemp -d)"; cp "$root/app/src/admin/assets/ru-exit.sh" "$dir/"
  : > "$dir/config.env"; for kv in "$@"; do printf "%s='%s'\n" "${kv%%=*}" "${kv#*=}" >> "$dir/config.env"; done
  local out; out="$(sudo bash "$dir/ru-exit.sh" 2>&1)" || true
  echo "$out"
  [ ! -e "$dir" ] || fail "ru-exit.sh left $dir behind"
  if [ -z "${EXPECT_ERROR:-}" ] && grep -q '^PANKS_ERROR|' <<< "$out"; then fail "ru-exit.sh $*: $(grep '^PANKS_ERROR|' <<< "$out")"; fi
}

# The Xray that 3x-ui brings, where the panel keeps it.
curl -fsSL -o /tmp/xray.zip https://github.com/XTLS/Xray-core/releases/latest/download/Xray-linux-64.zip
sudo install -d /usr/local/x-ui/bin
mkdir -p /tmp/xray && unzip -o -q /tmp/xray.zip xray -d /tmp/xray && sudo install -m 755 /tmp/xray/xray "$XRAY"
sudo sysctl -q -w net.ipv4.ip_forward=1

# ---- the fake exit in namespace rx: VLESS Reality on 443 in front of its own little HTTPS site ----
sudo ip netns add rx
sudo ip link add vrx type veth peer name vrx-in
sudo ip link set vrx-in netns rx
sudo ip addr add 192.168.77.1/30 dev vrx; sudo ip link set vrx up
sudo ip netns exec rx sh -c "ip addr add 192.168.77.2/30 dev vrx-in && ip link set vrx-in up && ip link set lo up && ip addr add $RU/32 dev lo"
openssl req -x509 -newkey rsa:2048 -nodes -days 2 -subj "/CN=exit.test" -addext "subjectAltName=DNS:exit.test" -keyout /tmp/site.key -out /tmp/site.crt 2> /dev/null
cat > /tmp/site.py <<'PY'
import http.server, ssl
class H(http.server.BaseHTTPRequestHandler):
    def do_GET(self):
        self.send_response(200); self.send_header("Content-Length", "4"); self.end_headers(); self.wfile.write(b"site")
    def log_message(self, *a): pass
s = http.server.HTTPServer(("127.0.0.1", 8443), H)
c = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER); c.minimum_version = ssl.TLSVersion.TLSv1_3; c.load_cert_chain("/tmp/site.crt", "/tmp/site.key")
c.set_alpn_protocols(["h2", "http/1.1"])
s.socket = c.wrap_socket(s.socket, server_side=True); s.serve_forever()
PY
cat > /tmp/who.py <<'PY'
import http.server
class H(http.server.BaseHTTPRequestHandler):
    def do_GET(self):
        body = self.client_address[0].encode(); self.send_response(200); self.send_header("Content-Length", str(len(body))); self.end_headers(); self.wfile.write(body)
    def log_message(self, *a): pass
http.server.HTTPServer(("77.88.8.8", 8080), H).serve_forever()
PY
keys="$("$XRAY" x25519)"; echo "$keys"
priv="$(sed -n '1s/^[^:]*: *//p' <<< "$keys")"; pub="$(sed -n '2s/^[^:]*: *//p' <<< "$keys")"
uuid="$(cat /proc/sys/kernel/random/uuid)"
cat > /tmp/rx-xray.json <<JSON
{ "log": { "loglevel": "info" },
  "inbounds": [{ "listen": "192.168.77.2", "port": 443, "protocol": "vless",
    "settings": { "clients": [{ "id": "$uuid", "flow": "xtls-rprx-vision" }], "decryption": "none" },
    "streamSettings": { "network": "tcp", "security": "reality",
      "realitySettings": { "dest": "127.0.0.1:8443", "serverNames": ["exit.test"], "privateKey": "$priv", "shortIds": ["abcd1234"] } } }],
  "outbounds": [{ "protocol": "freedom" }] }
JSON
sudo ip netns exec rx python3 /tmp/site.py > /dev/null 2>&1 & SITE=$!
sudo ip netns exec rx python3 /tmp/who.py > /dev/null 2>&1 & WHO=$!
sudo ip netns exec rx "$XRAY" run -c /tmp/rx-xray.json > /tmp/rx-xray.log 2>&1 & RXX=$!
trap 'sudo kill $SITE $WHO $RXX 2>/dev/null || true' EXIT
sleep 2

# ---- the fake WDTT client in namespace wc, inside the WDTT subnet ----
sudo ip netns add wc
sudo ip link add wch type veth peer name wch-in
sudo ip link set wch-in netns wc
sudo ip addr add 10.66.66.1/24 dev wch; sudo ip link set wch up
sudo ip netns exec wc sh -c "ip addr add 10.66.66.9/24 dev wch-in && ip link set wch-in up && ip link set lo up && ip route add default via 10.66.66.1"
# What deploy.sh does for wdtt0 on a real server.
up="$(ip -4 route show default | awk '{print $5; exit}')"
sudo iptables -I FORWARD -i wch -j ACCEPT; sudo iptables -I FORWARD -o wch -j ACCEPT
sudo iptables -t nat -A POSTROUTING -s 10.66.66.0/24 -o "$up" -j MASQUERADE
sudo ip netns exec wc curl -sS -m 15 -o /dev/null https://1.1.1.1/ || fail "the fake client has no internet before linking"
! sudo ip netns exec wc curl -sS -m 5 "http://$RU:8080/" > /dev/null 2>&1 || fail "the fake Russian site is reachable without the exit"

# ---- link; on a real server the exit's domain resolves through DNS ----
echo "192.168.77.2 exit.test" | sudo tee -a /etc/hosts > /dev/null
run ROLE=link MODE=link EXIT_HOST=exit.test EXIT_PORT=443 EXIT_ID="$uuid" EXIT_PBK="$pub" EXIT_SID=abcd1234 EXIT_SNI=exit.test EXIT_FP=chrome
[ "$(sudo ipset list panks_ru | grep -c '^[0-9]')" -gt 1000 ] || fail "the list of Russian addresses is not loaded"
systemctl is-active --quiet panks-ru || fail "the exit service is not running"
seen="$(sudo ip netns exec wc curl -fsS -m 15 "http://$RU:8080/")" || fail "the Russian address is not reachable through the exit"
[ "$seen" != 10.66.66.9 ] || fail "the Russian address saw the client itself"
echo "OK Russian address through the exit (seen from $seen)"
grep -q "accepted" /tmp/rx-xray.log || fail "the exit did not see a VLESS connection"
before="$(grep -c accepted /tmp/rx-xray.log)"
sudo ip netns exec wc curl -sS -m 15 -o /dev/null https://1.1.1.1/ || fail "other sites stopped working after linking"
[ "$(grep -c accepted /tmp/rx-xray.log)" = "$before" ] || fail "other sites went through the exit"
echo "OK other sites leave directly"
! sudo ss -Hltn 'sport = :12345' | grep -vq 127.0.0.1 || fail "the Xray port listens outside"
systemctl is-enabled --quiet panks-ru-list.timer || fail "the list is not refreshed daily"
# A second link (the app may repeat it) and a restart keep working without doubled rules.
run ROLE=link MODE=link EXIT_HOST=exit.test EXIT_PORT=443 EXIT_ID="$uuid" EXIT_PBK="$pub" EXIT_SID=abcd1234 EXIT_SNI=exit.test EXIT_FP=chrome > /dev/null
sudo systemctl restart panks-ru; sleep 2
[ "$(sudo ip netns exec wc curl -fsS -m 15 "http://$RU:8080/")" != 10.66.66.9 ] || fail "a repeated link broke the route"
[ "$(sudo ip rule | grep -c 'fwmark 0x5052')" = 1 ] || fail "a repeated link doubled the rule"
[ "$(sudo iptables -t mangle -S PREROUTING | grep -c TPROXY)" = 2 ] || fail "a repeated link doubled the TPROXY rules"
out="$(EXPECT_ERROR=1 run ROLE=link MODE=link EXIT_HOST='a;b' EXIT_PORT=443 EXIT_ID="$uuid" EXIT_PBK="$pub" EXIT_SID=abcd1234 EXIT_SNI=exit.test)"
grep -q "PANKS_ERROR|" <<< "$out" || fail "a bad address was accepted"

# ---- unlink ----
run ROLE=link MODE=unlink > /dev/null
! systemctl is-active --quiet panks-ru || fail "the exit service still runs after unlink"
! sudo ip rule | grep -q 'fwmark 0x5052' || fail "the routing rule is still there after unlink"
! sudo iptables -t mangle -S PREROUTING | grep -q TPROXY || fail "the TPROXY rules are still there after unlink"
! sudo iptables -S INPUT | grep -q 0x5052 || fail "the INPUT rules are still there after unlink"
sudo ip netns exec wc curl -sS -m 15 -o /dev/null https://1.1.1.1/ || fail "the client lost the internet after unlink"
echo "OK unlink"
