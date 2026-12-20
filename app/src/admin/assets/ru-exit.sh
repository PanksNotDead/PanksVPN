#!/usr/bin/env bash
# The Russian exit: Russian sites opened through WDTT leave from a server in Russia, so they see a Russian address.
#
#   ROLE=exit  on the server in Russia: a WireGuard endpoint that sends what it receives to the internet.
#     MODE=install   sets it up and prints its key and port;
#     MODE=peer      lets one VPN server in (PEER_KEY, PEER_IP), MODE=unpeer removes it.
#   ROLE=link  on a VPN server with WDTT: Russian addresses from WDTT clients go to the exit.
#     MODE=link      EXIT_HOST, EXIT_PORT, EXIT_KEY, LOCAL_IP; prints this server's key;
#     MODE=unlink    takes everything away again.
#
# Output protocol as in install-server.sh: "PANKS|percent|text", "PANKS_ERROR|text", "PANKS_RESULT|base64 of JSON".
set -Eeuo pipefail
umask 077
HERE="$(cd "$(dirname "$0")" && pwd)"
LOG=/var/log/panksvpn-install.log
# shellcheck disable=SC1091
. "$HERE/config.env"
: "${ROLE:?}" "${MODE:?}"
IFACE=panks-ru
CONF=/etc/wireguard/$IFACE.conf
NET=10.77.77
WDTT_NET=10.66.66.0/24
MARK=0x5052
TABLE=5052
LIST_URL=https://raw.githubusercontent.com/ipverse/rir-ip/master/country/ru/ipv4-aggregated.txt

say() { echo "PANKS|$1|$2"; echo "== $2" >> "$LOG"; }
die() { trap - ERR; echo "PANKS_ERROR|$1"; echo "ERROR: $1" >> "$LOG"; exit 1; }
quiet() { "$@" >> "$LOG" 2>&1; }
trap 'die "Шаг не выполнен (строка $LINENO). Подробности на сервере в файле $LOG"' ERR
cleanup() { rm -rf -- "$HERE"; }
trap cleanup EXIT
result() { echo "PANKS_RESULT|$(printf '%s' "$1" | base64 -w0)"; }

[ "$(id -u)" = 0 ] || { echo "PANKS_ERROR|Нужны права root"; exit 1; }
touch "$LOG"; chmod 600 "$LOG"; echo "=== $(date -Is) ru-exit $ROLE $MODE" >> "$LOG"
exec 9> /run/panksvpn-install.lock
flock -w 120 9 || die "На сервере уже идёт другая установка"

need() {
    local missing=()
    for p in "$@"; do dpkg -s "$p" > /dev/null 2>&1 || missing+=("$p"); done
    [ "${#missing[@]}" -eq 0 ] && return 0
    say 20 "Ставлю ${missing[*]}"
    quiet env DEBIAN_FRONTEND=noninteractive apt-get update -q || true
    quiet env DEBIAN_FRONTEND=noninteractive apt-get install -y -q "${missing[@]}" || die "Не удалось установить ${missing[*]}"
}

uplink() { ip -4 route show default | awk '{for (i = 1; i < NF; i++) if ($i == "dev") { print $(i + 1); exit }}'; }

# The last words of wg-quick, for the message in the app.
wg_reason() { journalctl -u "wg-quick@$IFACE" -n 30 --no-pager -o cat 2>/dev/null | grep -vE '^\[#\]|Starting|Failed to start|Main process exited|Failed with result' | tail -n 2 | tr '\n' ' ' | cut -c1-300; }

valid_key() { [[ "$1" =~ ^[A-Za-z0-9+/]{42}[AEIMQUYcgkosw480]=$ ]]; }

keys() {
    install -d -m 700 /etc/wireguard
    [ -s /etc/wireguard/$IFACE.key ] || wg genkey > /etc/wireguard/$IFACE.key
    wg pubkey < /etc/wireguard/$IFACE.key
}

# Removes the [Peer] sections with this address or key from the exit's configuration.
drop_peer() {
    local tmp; tmp=$(mktemp)
    awk -v ip="AllowedIPs = $1/32" -v key="PublicKey = $2" 'BEGIN { RS = ""; ORS = "\n\n" }
        !(/^\[Peer\]/ && (index($0, ip) || index($0, key)))' "$CONF" > "$tmp"
    cat "$tmp" > "$CONF"; rm -f "$tmp"
}

case "$ROLE:$MODE" in
exit:install)
    need wireguard-tools iptables
    say 40 "Настраиваю выход"
    pub=$(keys)
    out=$(uplink); [ -n "$out" ] || die "Не найден выход в интернет"
    port=${EXIT_PORT:-}
    if [ -f "$CONF" ]; then port=$(awk -F' *= *' '/^ListenPort/ {print $2}' "$CONF"); fi
    [ -n "$port" ] || port=$(shuf -i 40000-60000 -n 1)
    peers=""; [ -f "$CONF" ] && peers=$(sed -n '/^\[Peer\]/,$p' "$CONF")
    cat > "$CONF" <<EOF
[Interface]
Address = $NET.1/24
ListenPort = $port
PrivateKey = $(cat /etc/wireguard/$IFACE.key)
PostUp = sysctl -q -w net.ipv4.ip_forward=1
PostUp = iptables -w -t nat -C POSTROUTING -s $NET.0/24 -o $out -j MASQUERADE 2>/dev/null || iptables -w -t nat -A POSTROUTING -s $NET.0/24 -o $out -j MASQUERADE
PostUp = iptables -w -C FORWARD -i %i -j ACCEPT 2>/dev/null || iptables -w -I FORWARD -i %i -j ACCEPT
PostUp = iptables -w -C FORWARD -o %i -m state --state RELATED,ESTABLISHED -j ACCEPT 2>/dev/null || iptables -w -I FORWARD -o %i -m state --state RELATED,ESTABLISHED -j ACCEPT
PostDown = iptables -w -t nat -D POSTROUTING -s $NET.0/24 -o $out -j MASQUERADE 2>/dev/null || true
PostDown = iptables -w -D FORWARD -i %i -j ACCEPT 2>/dev/null || true
PostDown = iptables -w -D FORWARD -o %i -m state --state RELATED,ESTABLISHED -j ACCEPT 2>/dev/null || true

$peers
EOF
    # The server does not answer ping, like the VPN servers.
    printf 'net.ipv4.icmp_echo_ignore_all = 1\nnet.ipv4.ip_forward = 1\n' > /etc/sysctl.d/99-panksvpn.conf
    sysctl -q -p /etc/sysctl.d/99-panksvpn.conf > /dev/null 2>&1 || true
    if command -v ufw > /dev/null && ufw status | grep -q "Status: active"; then quiet ufw allow "$port"/udp || true; fi
    quiet systemctl enable wg-quick@$IFACE
    quiet systemctl restart wg-quick@$IFACE || die "WireGuard не запустился: $(wg_reason)"
    say 100 "Выход готов"
    result "{\"publicKey\":\"$pub\",\"port\":$port}"
    ;;
exit:peer)
    valid_key "${PEER_KEY:-}" || die "Неверный ключ сервера"
    [[ "${PEER_IP:-}" =~ ^$NET\.([0-9]{1,3})$ ]] || die "Неверный адрес сервера"
    [ -f "$CONF" ] || die "Выход на этом сервере не установлен"
    # One section per server, found by its address or key; sections are separated by blank lines.
    drop_peer "$PEER_IP" "$PEER_KEY"
    printf '\n[Peer]\nPublicKey = %s\nAllowedIPs = %s/32\n' "$PEER_KEY" "$PEER_IP" >> "$CONF"
    wg syncconf $IFACE <(wg-quick strip $IFACE) || quiet systemctl restart wg-quick@$IFACE
    say 100 "Сервер подключён к выходу"
    result "{}"
    ;;
exit:unpeer)
    [ -f "$CONF" ] || { result "{}"; exit 0; }
    drop_peer "${PEER_IP:-x}" "-"
    wg syncconf $IFACE <(wg-quick strip $IFACE) || true
    result "{}"
    ;;
link:link)
    valid_key "${EXIT_KEY:-}" || die "Неверный ключ выхода"
    [[ "${LOCAL_IP:-}" =~ ^$NET\.[0-9]{1,3}$ ]] || die "Неверный адрес сервера"
    [[ "${EXIT_PORT:-}" =~ ^[0-9]{2,5}$ ]] || die "Неверный порт выхода"
    [ -n "${EXIT_HOST:-}" ] || die "Нет адреса выхода"
    need wireguard-tools ipset iptables curl
    say 40 "Загружаю список российских адресов"
    cat > /usr/local/sbin/panks-ru-list <<EOF
#!/usr/bin/env bash
# Refreshes the set of Russian addresses; the old set stays when the download fails.
set -euo pipefail
tmp=\$(mktemp)
trap 'rm -f "\$tmp"' EXIT
curl -fsSL --retry 3 --max-time 120 "$LIST_URL" -o "\$tmp"
[ "\$(grep -cE '^[0-9.]+/[0-9]+$' "\$tmp")" -gt 1000 ] || exit 1
ipset create panks_ru hash:net maxelem 131072 -exist
ipset create panks_ru_new hash:net maxelem 131072 -exist
ipset flush panks_ru_new
grep -E '^[0-9.]+/[0-9]+$' "\$tmp" | sed 's/^/add panks_ru_new /' | ipset restore -exist
ipset swap panks_ru_new panks_ru
ipset destroy panks_ru_new
EOF
    chmod 755 /usr/local/sbin/panks-ru-list
    quiet /usr/local/sbin/panks-ru-list || die "Не удалось загрузить список российских адресов"
    cat > /etc/systemd/system/panks-ru-list.service <<'EOF'
[Unit]
Description=PanksVPN: list of Russian addresses
Wants=network-online.target
After=network-online.target
Before=wg-quick@panks-ru.service
[Service]
Type=oneshot
ExecStart=/usr/local/sbin/panks-ru-list
EOF
    cat > /etc/systemd/system/panks-ru-list.timer <<'EOF'
[Unit]
Description=PanksVPN: refresh the list of Russian addresses daily
[Timer]
OnBootSec=1min
OnUnitActiveSec=1d
RandomizedDelaySec=1h
[Install]
WantedBy=timers.target
EOF
    say 70 "Подключаюсь к выходу"
    pub=$(keys)
    cat > "$CONF" <<EOF
[Interface]
Address = $LOCAL_IP/32
Table = off
PrivateKey = $(cat /etc/wireguard/$IFACE.key)
PostUp = ipset create panks_ru hash:net maxelem 131072 -exist
PostUp = ip route replace default dev %i table $TABLE
PostUp = ip rule del fwmark $MARK table $TABLE 2>/dev/null || true; ip rule add fwmark $MARK table $TABLE priority $TABLE
PostUp = iptables -w -t mangle -C PREROUTING -s $WDTT_NET -m set --match-set panks_ru dst -j MARK --set-mark $MARK 2>/dev/null || iptables -w -t mangle -A PREROUTING -s $WDTT_NET -m set --match-set panks_ru dst -j MARK --set-mark $MARK
PostUp = iptables -w -t nat -C POSTROUTING -o %i -j MASQUERADE 2>/dev/null || iptables -w -t nat -A POSTROUTING -o %i -j MASQUERADE
PostUp = iptables -w -C FORWARD -o %i -j ACCEPT 2>/dev/null || iptables -w -I FORWARD -o %i -j ACCEPT
PostUp = iptables -w -t mangle -C FORWARD -o %i -p tcp --tcp-flags SYN,RST SYN -j TCPMSS --clamp-mss-to-pmtu 2>/dev/null || iptables -w -t mangle -A FORWARD -o %i -p tcp --tcp-flags SYN,RST SYN -j TCPMSS --clamp-mss-to-pmtu
PostDown = iptables -w -t mangle -D PREROUTING -s $WDTT_NET -m set --match-set panks_ru dst -j MARK --set-mark $MARK 2>/dev/null || true
PostDown = iptables -w -t nat -D POSTROUTING -o %i -j MASQUERADE 2>/dev/null || true
PostDown = iptables -w -D FORWARD -o %i -j ACCEPT 2>/dev/null || true
PostDown = iptables -w -t mangle -D FORWARD -o %i -p tcp --tcp-flags SYN,RST SYN -j TCPMSS --clamp-mss-to-pmtu 2>/dev/null || true
PostDown = ip rule del fwmark $MARK table $TABLE 2>/dev/null || true

[Peer]
PublicKey = $EXIT_KEY
Endpoint = $EXIT_HOST:$EXIT_PORT
AllowedIPs = 0.0.0.0/0
PersistentKeepalive = 25
EOF
    # Packets of WDTT clients come back on another path than they went; loose checking lets them through.
    printf 'net.ipv4.conf.all.rp_filter = 2\n' > /etc/sysctl.d/98-panksvpn-ru.conf
    sysctl -q -p /etc/sysctl.d/98-panksvpn-ru.conf > /dev/null 2>&1 || true
    quiet systemctl daemon-reload
    quiet systemctl enable --now panks-ru-list.timer
    quiet systemctl enable wg-quick@$IFACE
    quiet systemctl restart wg-quick@$IFACE || die "WireGuard не запустился: $(wg_reason)"
    say 100 "Российские сайты пойдут через выход"
    result "{\"publicKey\":\"$pub\"}"
    ;;
link:unlink)
    quiet systemctl disable --now wg-quick@$IFACE || true
    quiet systemctl disable --now panks-ru-list.timer || true
    rm -f "$CONF" /etc/systemd/system/panks-ru-list.service /etc/systemd/system/panks-ru-list.timer /etc/sysctl.d/98-panksvpn-ru.conf
    quiet systemctl daemon-reload || true
    ipset destroy panks_ru 2>/dev/null || true
    say 100 "Российские сайты снова выходят с этого сервера"
    result "{}"
    ;;
*) die "Неизвестное действие $ROLE $MODE" ;;
esac
