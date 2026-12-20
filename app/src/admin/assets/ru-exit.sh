#!/usr/bin/env bash
# The Russian exit: Russian sites opened through WDTT leave from a server in Russia, so they see a Russian address.
# The server in Russia is an ordinary PanksVPN server (3x-ui, VLESS Reality on 443, its own site). This script runs
# on a VPN server with WDTT: connections of WDTT clients to Russian addresses are taken by a small Xray of its own
# (TPROXY) and sent to the exit as VLESS Reality on TCP 443, so to anyone watching they are visitors of the exit's site.
#
#   ROLE=link MODE=link    EXIT_HOST, EXIT_PORT, EXIT_ID, EXIT_PBK, EXIT_SID, EXIT_SNI, EXIT_FP
#   ROLE=link MODE=unlink  takes everything away again.
#
# Output protocol as in install-server.sh: "PANKS|percent|text", "PANKS_ERROR|text", "PANKS_RESULT|base64 of JSON".
set -Eeuo pipefail
umask 077
HERE="$(cd "$(dirname "$0")" && pwd)"
LOG=/var/log/panksvpn-install.log
# shellcheck disable=SC1091
. "$HERE/config.env"
: "${ROLE:?}" "${MODE:?}"
UNIT=panks-ru
PANEL_XRAY=/usr/local/x-ui/bin/xray-linux-amd64
# Its own copy: the panel replaces its file on every update, which is impossible while it runs.
XRAY=/usr/local/lib/panksvpn/xray
CFG=/etc/panksvpn/ru-xray.json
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

# Why the service did not come up, for the message in the app.
reason() { journalctl -u "$UNIT" -n 30 --no-pager -o cat 2>/dev/null | grep -vE 'Starting|Started|Failed to start|Main process exited|Failed with result|Deactivated|Stopped' | tail -n 2 | tr '\n' ' ' | cut -c1-300; }

# Version 1.6.0 tunnelled through WireGuard; nothing of it stays.
forget_wireguard() {
    ip link del panks-ru 2>/dev/null || true
    rm -f /etc/wireguard/panks-ru.conf /etc/wireguard/panks-ru.key /etc/sysctl.d/98-panksvpn-ru.conf
}

stop_all() {
    quiet systemctl disable --now $UNIT || true
    /usr/local/sbin/panks-ru down 2>/dev/null || true
}

case "$ROLE:$MODE" in
link:link)
    [[ "${EXIT_HOST:-}" =~ ^[A-Za-z0-9.-]{3,253}$ ]] || die "Неверный адрес РФ-сервера"
    [[ "${EXIT_PORT:-}" =~ ^[0-9]{2,5}$ ]] || die "Неверный порт РФ-сервера"
    [[ "${EXIT_ID:-}" =~ ^[0-9a-fA-F-]{36}$ ]] || die "Неверный ключ клиента"
    [[ "${EXIT_PBK:-}" =~ ^[A-Za-z0-9_-]{40,50}$ ]] || die "Неверный ключ Reality"
    [[ "${EXIT_SID:-}" =~ ^[0-9a-fA-F]{0,16}$ ]] || die "Неверный shortId"
    [[ "${EXIT_SNI:-}" =~ ^[A-Za-z0-9.-]{3,253}$ ]] || die "Неверное имя сайта"
    [[ "${EXIT_FP:-chrome}" =~ ^[a-z0-9]{2,20}$ ]] || die "Неверный отпечаток"
    [ -x "$PANEL_XRAY" ] || die "На сервере нет Xray из панели 3x-ui. Обновите панель"
    need ipset iptables curl
    stop_all; forget_wireguard
    install -d -m 755 /usr/local/lib/panksvpn
    install -m 755 "$PANEL_XRAY" "$XRAY"

    say 40 "Загружаю список российских адресов"
    cat > /usr/local/sbin/panks-ru-list <<LIST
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
LIST
    chmod 755 /usr/local/sbin/panks-ru-list
    quiet /usr/local/sbin/panks-ru-list || die "Не удалось загрузить список российских адресов"
    cat > /etc/systemd/system/panks-ru-list.service <<'UNITFILE'
[Unit]
Description=PanksVPN: list of Russian addresses
Wants=network-online.target
After=network-online.target
[Service]
Type=oneshot
ExecStart=/usr/local/sbin/panks-ru-list
UNITFILE
    cat > /etc/systemd/system/panks-ru-list.timer <<'UNITFILE'
[Unit]
Description=PanksVPN: refresh the list of Russian addresses daily
[Timer]
OnBootSec=1min
OnUnitActiveSec=1d
RandomizedDelaySec=1h
[Install]
WantedBy=timers.target
UNITFILE

    say 70 "Подключаюсь к РФ-серверу"
    install -d -m 700 /etc/panksvpn
    cat > "$CFG" <<JSON
{
  "log": { "loglevel": "warning" },
  "inbounds": [{
    "tag": "wdtt-ru", "listen": "127.0.0.1", "port": 12345, "protocol": "dokodemo-door",
    "settings": { "network": "tcp,udp", "followRedirect": true },
    "streamSettings": { "sockopt": { "tproxy": "tproxy" } }
  }],
  "outbounds": [{
    "tag": "ru", "protocol": "vless",
    "settings": { "vnext": [{ "address": "$EXIT_HOST", "port": $EXIT_PORT,
      "users": [{ "id": "$EXIT_ID", "encryption": "none", "flow": "xtls-rprx-vision" }] }] },
    "streamSettings": { "network": "tcp", "security": "reality",
      "realitySettings": { "serverName": "$EXIT_SNI", "fingerprint": "${EXIT_FP:-chrome}", "publicKey": "$EXIT_PBK", "shortId": "$EXIT_SID", "spiderX": "/" } }
  }]
}
JSON
    chmod 600 "$CFG"
    quiet "$XRAY" run -test -c "$CFG" || die "Xray не принял настройки выхода"

    cat > /usr/local/sbin/panks-ru <<'SCRIPT'
#!/usr/bin/env bash
# PanksVPN: hands connections of WDTT clients to Russian addresses to the local Xray. "up" or "down".
set -u
WDTT=10.66.66.0/24; MARK=0x5052; TABLE=5052; PORT=12345
rules() { # -A adds, -D removes
    local a=$1 p first=$1
    [ "$a" = -A ] && first=-I # ahead of the firewall's own rules
    for p in tcp udp; do
        iptables -w -t mangle "$a" PREROUTING -s $WDTT -m set --match-set panks_ru dst -p $p -j TPROXY --on-ip 127.0.0.1 --on-port $PORT --tproxy-mark $MARK/$MARK
        # The firewall would drop them: their port is the site's, not one that is open here.
        iptables -w "$first" INPUT -m mark --mark $MARK/$MARK -j ACCEPT
        # The Xray port itself is not for the outside.
        iptables -w "$a" INPUT ! -i lo -p $p --dport $PORT -m mark ! --mark $MARK/$MARK -j DROP
    done
}
case "${1:-}" in
up)
    set -e
    rules -D 2>/dev/null || true
    ipset create panks_ru hash:net maxelem 131072 -exist
    ip rule del fwmark $MARK/$MARK table $TABLE 2>/dev/null || true
    ip rule add fwmark $MARK/$MARK table $TABLE priority $TABLE
    ip route replace local 0.0.0.0/0 dev lo table $TABLE
    rules -A
    ;;
down)
    rules -D 2>/dev/null
    ip rule del fwmark $MARK/$MARK table $TABLE 2>/dev/null
    ip route flush table $TABLE 2>/dev/null
    exit 0
    ;;
*) echo "usage: panks-ru up|down" >&2; exit 2 ;;
esac
SCRIPT
    chmod 755 /usr/local/sbin/panks-ru
    cat > /etc/systemd/system/$UNIT.service <<UNITFILE
[Unit]
Description=PanksVPN: Russian sites from WDTT through the Russian exit
Wants=network-online.target
After=network-online.target panks-ru-list.service
[Service]
Environment=GOMEMLIMIT=48MiB
Environment=GOGC=60
ExecStartPre=/usr/local/sbin/panks-ru up
ExecStart=$XRAY run -c $CFG
ExecStopPost=/usr/local/sbin/panks-ru down
Restart=always
RestartSec=3
[Install]
WantedBy=multi-user.target
UNITFILE
    quiet systemctl daemon-reload
    quiet systemctl enable --now panks-ru-list.timer
    quiet systemctl enable $UNIT
    quiet systemctl restart $UNIT || die "Служба выхода не запустилась: $(reason)"
    sleep 2
    systemctl is-active --quiet $UNIT || die "Служба выхода не запустилась: $(reason)"
    say 100 "Российские сайты пойдут через РФ-сервер"
    result "{}"
    ;;
link:unlink)
    stop_all; forget_wireguard
    quiet systemctl disable --now panks-ru-list.timer || true
    rm -f "$CFG" /etc/panksvpn/ru.env /etc/systemd/system/$UNIT.service /etc/systemd/system/panks-ru-list.service /etc/systemd/system/panks-ru-list.timer \
        /usr/local/sbin/panks-ru /usr/local/sbin/panks-ru-list "$XRAY"
    quiet systemctl daemon-reload || true
    ipset destroy panks_ru 2>/dev/null || true
    say 100 "Российские сайты снова выходят с этого сервера"
    result "{}"
    ;;
*) die "Неизвестное действие $ROLE $MODE" ;;
esac
