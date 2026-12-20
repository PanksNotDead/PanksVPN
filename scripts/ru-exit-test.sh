#!/usr/bin/env bash
# Checks ru-exit.sh on this disposable machine (root, systemd, WireGuard in the kernel).
#  1. Link role: a fake WDTT client in a network namespace reaches a "Russian" address through a fake exit in
#     another namespace, and leaves with the tunnel address; other addresses go out directly. Then unlink cleans up.
#  2. Exit role: install, a second install keeps the key and port, peer and unpeer change the WireGuard peers.
set -euo pipefail
set -x
root="$(cd "$(dirname "$0")/.." && pwd)"
RU=77.88.8.8 # Yandex DNS: in the list of Russian addresses.
fail() { echo "AssertionError: $1" >&2; sudo tail -n 30 /var/log/panksvpn-install.log >&2 || true; sudo journalctl -u wg-quick@panks-ru -n 30 --no-pager >&2 || true; sudo wg show >&2 || true; sudo ip rule >&2 || true; exit 1; }
run() { # key=value ...: runs ru-exit.sh with these settings, prints its output
  local dir; dir="$(mktemp -d)"; cp "$root/app/src/admin/assets/ru-exit.sh" "$dir/"
  : > "$dir/config.env"; for kv in "$@"; do printf "%s='%s'\n" "${kv%%=*}" "${kv#*=}" >> "$dir/config.env"; done
  local out; out="$(sudo bash "$dir/ru-exit.sh" 2>&1)" || true
  echo "$out"
  [ ! -e "$dir" ] || fail "ru-exit.sh left $dir behind"
  if [ -z "${EXPECT_ERROR:-}" ] && grep -q '^PANKS_ERROR|' <<< "$out"; then fail "ru-exit.sh $*: $(grep '^PANKS_ERROR|' <<< "$out")"; fi
}
result() { grep '^PANKS_RESULT|' | cut -d'|' -f2 | base64 -d; }
field() { python3 -c "import json,sys; print(json.load(sys.stdin)['$1'])"; }

sudo apt-get install -y -q wireguard-tools > /dev/null
sudo sysctl -q -w net.ipv4.ip_forward=1

# ---- the fake exit in namespace rx ----
sudo ip netns add rx
sudo ip link add vrx type veth peer name vrx-in
sudo ip link set vrx-in netns rx
sudo ip addr add 192.168.77.1/30 dev vrx; sudo ip link set vrx up
sudo ip netns exec rx sh -c "ip addr add 192.168.77.2/30 dev vrx-in && ip link set vrx-in up && ip link set lo up && ip addr add $RU/32 dev lo"
rxkey="$(wg genkey)"; rxpub="$(printf '%s' "$rxkey" | wg pubkey)"
sudo ip netns exec rx ip link add wg0 type wireguard
sudo ip netns exec rx bash -c "wg set wg0 listen-port 51900 private-key <(printf '%s' '$rxkey') && ip addr add 10.77.77.1/24 dev wg0 && ip link set wg0 up"
cat > /tmp/who.py <<'PY'
import http.server
class H(http.server.BaseHTTPRequestHandler):
    def do_GET(self):
        body = self.client_address[0].encode(); self.send_response(200); self.send_header("Content-Length", str(len(body))); self.end_headers(); self.wfile.write(body)
    def log_message(self, *a): pass
http.server.HTTPServer(("77.88.8.8", 8080), H).serve_forever()
PY
sudo ip netns exec rx python3 /tmp/who.py > /dev/null 2>&1 & WHO=$!
trap 'sudo kill $WHO 2>/dev/null || true' EXIT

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

# ---- link ----
out="$(run ROLE=link MODE=link EXIT_HOST=192.168.77.2 EXIT_PORT=51900 EXIT_KEY="$rxpub" LOCAL_IP=10.77.77.2)"
echo "$out"
pub="$(echo "$out" | result | field publicKey)"
[ -n "$pub" ] || fail "link did not return a key"
sudo ip netns exec rx wg set wg0 peer "$pub" allowed-ips 10.77.77.2/32
[ "$(sudo ipset list panks_ru | grep -c '^[0-9]')" -gt 1000 ] || fail "the list of Russian addresses is not loaded"
seen="$(sudo ip netns exec wc curl -fsS -m 15 "http://$RU:8080/")" || fail "the Russian address is not reachable through the exit"
[ "$seen" = 10.77.77.2 ] || fail "the Russian address saw $seen instead of the tunnel address"
echo "OK Russian address through the exit"
before="$(sudo ip netns exec rx wg show wg0 transfer | awk '{print $2}')"
sudo ip netns exec wc curl -sS -m 15 -o /dev/null https://1.1.1.1/ || fail "other sites stopped working after linking"
after="$(sudo ip netns exec rx wg show wg0 transfer | awk '{print $2}')"
[ $((after - before)) -lt 2000 ] || fail "other sites went through the exit ($before -> $after bytes)"
echo "OK other sites leave directly"
systemctl is-enabled --quiet panks-ru-list.timer || fail "the list is not refreshed daily"
# A second link with the same settings keeps working (the app may repeat it).
run ROLE=link MODE=link EXIT_HOST=192.168.77.2 EXIT_PORT=51900 EXIT_KEY="$rxpub" LOCAL_IP=10.77.77.2 > /dev/null
pub2="$(sudo wg show panks-ru public-key)"; [ "$pub2" = "$pub" ] || fail "a repeated link changed the key"
[ "$(sudo ip netns exec wc curl -fsS -m 15 "http://$RU:8080/")" = 10.77.77.2 ] || fail "a repeated link broke the route"
[ "$(sudo ip rule | grep -c 'fwmark 0x5052')" = 1 ] || fail "a repeated link doubled the rule"

# ---- unlink ----
run ROLE=link MODE=unlink > /dev/null
! ip link show panks-ru > /dev/null 2>&1 || fail "the tunnel is still there after unlink"
! sudo ip rule | grep -q 'fwmark 0x5052' || fail "the routing rule is still there after unlink"
! sudo iptables -t mangle -S PREROUTING | grep -q panks_ru || fail "the marking rule is still there after unlink"
sudo ip netns exec wc curl -sS -m 15 -o /dev/null https://1.1.1.1/ || fail "the client lost the internet after unlink"
echo "OK unlink"

# ---- exit role on this machine ----
out="$(run ROLE=exit MODE=install)"; echo "$out"
key="$(echo "$out" | result | field publicKey)"; port="$(echo "$out" | result | field port)"
[ "$(sudo wg show panks-ru listen-port)" = "$port" ] || fail "the exit does not listen on $port"
[ "$(sysctl -n net.ipv4.icmp_echo_ignore_all)" = 1 ] || fail "the exit answers ping"
peer="$(wg genkey | wg pubkey)"
run ROLE=exit MODE=peer PEER_KEY="$peer" PEER_IP=10.77.77.5 > /dev/null
sudo wg show panks-ru allowed-ips | grep -q "$peer.*10.77.77.5/32" || fail "the peer was not added"
out="$(run ROLE=exit MODE=install)"
[ "$(echo "$out" | result | field publicKey)" = "$key" ] && [ "$(echo "$out" | result | field port)" = "$port" ] || fail "a second install changed the key or port"
sudo wg show panks-ru peers | grep -q "$peer" || fail "a second install lost the peers"
run ROLE=exit MODE=unpeer PEER_IP=10.77.77.5 > /dev/null
! sudo wg show panks-ru peers | grep -q "$peer" || fail "the peer was not removed"
out="$(EXPECT_ERROR=1 run ROLE=exit MODE=peer PEER_KEY="not-a-key" PEER_IP=10.77.77.6)"
grep -q "PANKS_ERROR|" <<< "$out" || fail "a bad key was accepted"
echo "OK exit"
