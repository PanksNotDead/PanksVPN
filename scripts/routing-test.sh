#!/usr/bin/env bash
# The default routing preset, turned into an Xray config by the app's own code, must work in Xray:
# Russian sites go direct, ads are blocked, everything else goes to the (here unreachable) server.
set -euo pipefail
XRAY="$1"
dir="$(mktemp -d)"
fail() { echo "AssertionError: $1" >&2; cat "$dir/access.log" >&2 2> /dev/null || true; cat "$dir/xray.log" >&2 2> /dev/null || true; exit 1; }
name() { printf 'panks-geo-%s.dat' "$(printf '%s' "$1" | sha256sum | cut -c1-24)"; }
site=https://github.com/v2fly/domain-list-community/releases/latest/download/dlc.dat
ip=https://github.com/hydraponique/roscomvpn-geoip/releases/latest/download/geoip.dat
curl -fsSL -m 180 -o "$dir/$(name "$site")" "$site"
curl -fsSL -m 180 -o "$dir/$(name "$ip")" "$ip"
PANKS_GEO_DIR="$dir" ./gradlew -q :app:testClientDebugUnitTest --tests 'com.panksvpn.core.CoreTest.writeConfigForXray' --rerun
[ -s "$dir/config.json" ] || fail "the test wrote no config"
XRAY_LOCATION_ASSET="$dir" "$XRAY" run -test -c "$dir/config.json" > "$dir/xray.log" 2>&1 || fail "Xray refused the config"
XRAY_LOCATION_ASSET="$dir" "$XRAY" run -c "$dir/config.json" > "$dir/xray.log" 2>&1 &
pid=$!; trap 'kill $pid 2> /dev/null || true' EXIT
for _ in $(seq 1 20); do (echo > /dev/tcp/127.0.0.1/10999) 2> /dev/null && break; sleep 0.5; done
proxy=(-x socks5h://127.0.0.1:10999 -s -o /dev/null -m 20)
curl "${proxy[@]}" https://ya.ru/ || curl "${proxy[@]}" https://yandex.ru/ || fail "a Russian site did not open directly"
curl "${proxy[@]}" https://doubleclick.net/ && fail "an ad domain was not blocked"
curl "${proxy[@]}" https://example.com/ && fail "a foreign site did not go to the server"
sleep 1
grep -q "ya.ru:443 .*-> direct\|yandex.ru:443 .*-> direct" "$dir/access.log" || fail "the Russian site did not use the direct route"
grep -q "doubleclick.net:443 .*-> block" "$dir/access.log" || fail "the ad domain did not use the block route"
grep -qE "example.com:443 .*(->|>>) proxy" "$dir/access.log" || fail "the foreign site did not use the proxy route"
echo "::notice title=Routing::Default preset works in Xray: Russian sites direct, ads blocked, the rest through the server"
