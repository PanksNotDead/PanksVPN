#!/usr/bin/env bash
# Installs 3x-ui with WDTT, a certificate and a stub site on one fresh server.
# PanksVPN Admin uploads it together with config.env, index.html, wdtt-server and deploy.sh.
# Output protocol: "PANKS|percent|text", "PANKS_ERROR|text", "PANKS_RESULT|base64 of JSON".
set -Eeuo pipefail
umask 077
HERE="$(cd "$(dirname "$0")" && pwd)"
LOG=/var/log/panksvpn-install.log
XUI=/usr/local/x-ui
CONF=/etc/panksvpn
# shellcheck disable=SC1091
. "$HERE/config.env"
: "${MODE:=install}" "${TLS_MODE:=letsencrypt}" "${SSH_PORT:=22}" "${WDTT_PORT:=56000}"
: "${PANEL_URL:?}" "${PANEL_SHA256:?}"

# The work runs in its own session: if the SSH connection drops (for example, when the phone's VPN goes through
# this very server and the update restarts it), the installation still finishes or rolls back. This shell only
# relays the progress while the connection lasts.
if [ -z "${PANKS_DETACHED:-}" ]; then
    status="/run/panksvpn-install-$$.out"
    : > "$status"; chmod 600 "$status"
    PANKS_DETACHED=1 setsid -w bash "$0" "$@" > "$status" 2>&1 < /dev/null &
    worker=$!
    tail -n +1 -s 0.3 -f --pid="$worker" "$status"
    code=0; wait "$worker" || code=$?
    rm -f "$status"; exit "$code"
fi

say() { echo "PANKS|$1|$2"; echo "== $2" >> "$LOG"; }
die() { trap - ERR; echo "PANKS_ERROR|$1"; echo "ERROR: $1" >> "$LOG"; exit 1; }
quiet() { "$@" >> "$LOG" 2>&1; }
trap 'die "Шаг установки не выполнен (строка $LINENO). Подробности на сервере в файле $LOG"' ERR
cleanup() { rm -rf -- "$HERE"; }
trap cleanup EXIT

[ "$(id -u)" = 0 ] || { echo "PANKS_ERROR|Нужны права root"; exit 1; }
touch "$LOG"; chmod 600 "$LOG"; echo "=== $(date -Is) $MODE" >> "$LOG"
[ "$(uname -m)" = x86_64 ] || die "Поддерживаются только серверы x86_64 (amd64)"
# shellcheck disable=SC1091
. /etc/os-release
case " ${ID:-} ${ID_LIKE:-} " in *" debian "*|*" ubuntu "*) ;; *) die "Нужен Debian 11+ или Ubuntu 20.04+, а на сервере ${PRETTY_NAME:-неизвестная система}" ;; esac
command -v systemctl > /dev/null || die "На сервере нет systemd"
exec 9> /run/panksvpn-install.lock
flock -n 9 || die "На сервере уже идёт другая установка"

fetch_panel() {
    local file="$HERE/panel.tar.gz"
    if [ -n "${PANEL_FILE:-}" ]; then cp -- "$PANEL_FILE" "$file"
    else quiet curl -fL --retry 4 --connect-timeout 20 --max-time 900 -o "$file" "$PANEL_URL" || die "Не удалось скачать панель с GitHub"; fi
    echo "$PANEL_SHA256  $file" | sha256sum -c --status || die "Контрольная сумма панели не совпала, файл не установлен"
    rm -rf "$HERE/unpacked"; mkdir "$HERE/unpacked"
    tar -xzf "$file" -C "$HERE/unpacked" --no-same-owner
    [ -x "$HERE/unpacked/x-ui/x-ui" ] || die "В архиве нет панели"
    chmod -R go+rX "$HERE/unpacked/x-ui"
}

# Small servers: the Go programs return memory sooner, nginx serves only the stub site.
tune() {
    mem_mb=$(awk '/MemTotal/ {print int($2/1024)}' /proc/meminfo)
    limit=$((mem_mb / 4)); [ "$limit" -lt 64 ] && limit=64; [ "$limit" -gt 384 ] && limit=384
    for unit in x-ui wdtt; do
        install -d "/etc/systemd/system/$unit.service.d"
        printf '[Service]\nEnvironment=GOMEMLIMIT=%sMiB\nEnvironment=GOGC=80\n' "$limit" > "/etc/systemd/system/$unit.service.d/panksvpn.conf"
    done
    systemctl daemon-reload
    # The server does not answer ping: scanners looking for live hosts do not see it. Clients check it over TCP.
    printf 'net.ipv4.icmp_echo_ignore_all = 1\nnet.ipv6.icmp.echo_ignore_all = 1\n' > /etc/sysctl.d/99-panksvpn.conf
    # Faster on lossy mobile links: BBR with fair queueing for VLESS over TCP, bigger UDP buffers for WDTT.
    modprobe tcp_bbr > /dev/null 2>&1 || true
    if grep -qw bbr /proc/sys/net/ipv4/tcp_available_congestion_control 2> /dev/null; then
        printf 'net.core.default_qdisc = fq\nnet.ipv4.tcp_congestion_control = bbr\n' >> /etc/sysctl.d/99-panksvpn.conf
    fi
    printf 'net.core.rmem_max = 7500000\nnet.core.wmem_max = 7500000\nnet.ipv4.tcp_fastopen = 3\nnet.ipv4.tcp_slow_start_after_idle = 0\nnet.ipv4.tcp_mtu_probing = 1\n' >> /etc/sysctl.d/99-panksvpn.conf
    sysctl -q -p /etc/sysctl.d/99-panksvpn.conf > /dev/null 2>&1 || true
    if [ -f /etc/nginx/nginx.conf ] && grep -q '^worker_processes' /etc/nginx/nginx.conf; then
        sed -i 's/^worker_processes .*/worker_processes 1;/' /etc/nginx/nginx.conf
        nginx -t > /dev/null 2>&1 && systemctl reload nginx > /dev/null 2>&1 || true
    fi
}

if [ "$MODE" = update ]; then
    [ -f "$CONF/installed" ] || die "Этот сервер ставили не через PanksVPN Admin"
    say 15 "Скачиваю новую версию панели"; fetch_panel
    say 60 "Обновляю панель"
    # The Russian exit of 1.7 runs the panel's own Xray file, which cannot be overwritten while it runs.
    ru_was_on=0; systemctl is-active --quiet panks-ru 2> /dev/null && ru_was_on=1
    rm -rf "$XUI.old"; cp -a "$XUI" "$XUI.old" || die "Не хватает места на диске для копии панели"
    # From here on any failure puts the old panel back and starts it, so VLESS is never left stopped.
    rollback() {
        trap - ERR
        systemctl stop x-ui > /dev/null 2>&1 || true
        if [ -d "$XUI.old" ]; then rm -rf "$XUI" || true; mv "$XUI.old" "$XUI" || true; fi
        systemctl start x-ui > /dev/null 2>&1 || true
        [ "$ru_was_on" = 0 ] || systemctl start panks-ru > /dev/null 2>&1 || true
        die "$1"
    }
    trap 'rollback "Обновление не удалось (строка $LINENO), возвращена прежняя версия. Подробности: $LOG"' ERR
    [ "$ru_was_on" = 0 ] || systemctl stop panks-ru
    systemctl stop x-ui
    tune
    cp -a "$HERE/unpacked/x-ui/." "$XUI/"
    install -m 755 "$XUI/x-ui.sh" /usr/bin/x-ui
    if ! systemctl start x-ui || ! sleep 6 || ! systemctl is-active --quiet x-ui; then
        rollback "Новая версия не запустилась, возвращена прежняя"
    fi
    trap 'die "Шаг не выполнен (строка $LINENO). Подробности на сервере в файле $LOG"' ERR
    rm -rf "$XUI.old"
    if [ "$ru_was_on" = 1 ]; then
        # Since 1.7.1 the exit keeps its own copy of Xray; older links are moved to it here.
        if [ -f /etc/systemd/system/panks-ru.service ] && grep -q "ExecStart=$XUI/bin/" /etc/systemd/system/panks-ru.service; then
            install -d /usr/local/lib/panksvpn && install -m 755 "$XUI/bin/xray-linux-amd64" /usr/local/lib/panksvpn/xray
            sed -i "s#ExecStart=$XUI/bin/xray-linux-amd64#ExecStart=/usr/local/lib/panksvpn/xray#" /etc/systemd/system/panks-ru.service
            systemctl daemon-reload
        fi
        systemctl start panks-ru || true
    fi
    say 100 "Панель обновлена"; echo "PANKS_RESULT|$(printf '{}' | base64 -w0)"
    exit 0
fi

: "${DOMAIN:?}" "${PANEL_PORT:?}" "${SUB_PORT:?}"
[[ "$DOMAIN" =~ ^([a-z0-9]([a-z0-9-]*[a-z0-9])?\.)+[a-z0-9-]{2,}$ ]] || die "Неверный домен"
for p in "$PANEL_PORT" "$SUB_PORT" "$WDTT_PORT" "$SSH_PORT"; do
    [[ "$p" =~ ^[0-9]+$ ]] && [ "$p" -ge 1 ] && [ "$p" -le 65535 ] || die "Неверный порт: $p"
done

say 3 "Проверяю сервер"
[ ! -e "$XUI" ] && [ ! -e /etc/x-ui/x-ui.db ] || die "На сервере уже есть 3x-ui. Добавьте его как существующий или возьмите чистый сервер"
[ ! -e /etc/wdtt ] && [ ! -e /usr/local/bin/wdtt-server ] || die "На сервере уже есть WDTT. Нужен чистый сервер"
seen=" "
for p in 80 443 "$PANEL_PORT" "$SUB_PORT" 8443; do
    case "$seen" in *" $p "*) die "Порт $p указан дважды или занят самой установкой (80, 443 и 8443)" ;; esac; seen="$seen$p "
    if [ -n "$(ss -Hltn "sport = :$p")" ]; then
        owner="$(ss -Hltnp "sport = :$p" | grep -oE '"[^"]+"' | head -1 | tr -d '"' || true)"
        die "Порт $p на сервере уже занят${owner:+ программой $owner}. Нужен чистый сервер"
    fi
done
[ "$PANEL_PORT" != "$SSH_PORT" ] && [ "$SUB_PORT" != "$SSH_PORT" ] || die "Порт SSH нельзя занять панелью"
[ -z "$(ss -Hlun "sport = :$WDTT_PORT")" ] || die "UDP-порт $WDTT_PORT занят"
[ "$(df -Pm /usr/local | awk 'NR==2{print $4}')" -ge 1200 ] || die "На диске меньше 1,2 ГБ свободного места"

say 8 "Ставлю системные пакеты"
export DEBIAN_FRONTEND=noninteractive NEEDRESTART_MODE=a
packages=(nginx curl ca-certificates tar openssl python3 iproute2)
[ "$TLS_MODE" != letsencrypt ] || packages+=(certbot)
quiet apt-get -o DPkg::Lock::Timeout=300 update || die "Не удалось обновить список пакетов"
quiet apt-get -o DPkg::Lock::Timeout=300 install -y "${packages[@]}" || die "Не удалось поставить пакеты"

if [ "$TLS_MODE" = letsencrypt ]; then
    say 20 "Проверяю, что домен ведёт на этот сервер"
    mine=" $(ip -o addr show scope global | awk '{sub(/\/.*/,"",$4); print $4}' | tr '\n' ' ') $(curl -4 -fsS --max-time 10 https://api.ipify.org || true) "
    resolved="$(getent ahosts "$DOMAIN" | awk '{print $1}' | sort -u || true)"
    [ -n "$resolved" ] || die "Домен $DOMAIN не найден. Создайте A-запись с адресом этого сервера"
    for ip in $resolved; do
        case "$mine" in *" $ip "*) ;; *) die "Домен $DOMAIN ведёт на $ip, а не на этот сервер. Исправьте DNS и повторите" ;; esac
    done
fi

if command -v ufw > /dev/null && ufw status | grep -q "^Status: active"; then
    for rule in "$SSH_PORT/tcp" 80/tcp 443/tcp "$PANEL_PORT/tcp" "$SUB_PORT/tcp" "$WDTT_PORT/udp"; do quiet ufw allow "$rule"; done
fi

say 25 "Размещаю сайт-заглушку"
install -d -m 755 /var/www/panksvpn "$CONF"
install -m 644 "$HERE/index.html" /var/www/panksvpn/index.html
rm -f /etc/nginx/sites-enabled/default
cat > /etc/nginx/conf.d/panksvpn.conf << NGINX
server {
    listen 80 default_server;
    listen [::]:80 default_server;
    server_name _;
    server_tokens off;
    location ^~ /.well-known/acme-challenge/ { root /var/www/panksvpn; }
    location / { return 301 https://$DOMAIN\$request_uri; }
}
NGINX
[ -e /proc/net/if_inet6 ] || sed -i '/\[::\]/d' /etc/nginx/conf.d/panksvpn.conf
quiet nginx -t || die "Настройки nginx не прошли проверку"
quiet systemctl enable nginx; quiet systemctl restart nginx

if [ "$TLS_MODE" = letsencrypt ]; then
    say 32 "Получаю сертификат Let's Encrypt"
    CERT="/etc/letsencrypt/live/$DOMAIN"
    quiet certbot certonly --non-interactive --agree-tos --register-unsafely-without-email --keep-until-expiring \
        --webroot -w /var/www/panksvpn -d "$DOMAIN" || die "Let's Encrypt не выдал сертификат. Проверьте, что порт 80 открыт у провайдера"
    install -d /etc/letsencrypt/renewal-hooks/deploy
    printf '#!/bin/sh\nsystemctl reload nginx\nsystemctl restart x-ui\n' > /etc/letsencrypt/renewal-hooks/deploy/panksvpn.sh
    chmod 755 /etc/letsencrypt/renewal-hooks/deploy/panksvpn.sh
else
    say 32 "Создаю самоподписанный сертификат"
    CERT="$CONF/cert"; install -d -m 700 "$CERT"
    quiet openssl req -x509 -newkey rsa:2048 -nodes -days 365 -subj "/CN=$DOMAIN" -addext "subjectAltName=DNS:$DOMAIN" -keyout "$CERT/privkey.pem" -out "$CERT/fullchain.pem"
fi
# The site answers inside the server; VLESS Reality on 443 shows it to ordinary visitors.
cat >> /etc/nginx/conf.d/panksvpn.conf << NGINX
server {
    listen 127.0.0.1:8443 ssl http2;
    server_name $DOMAIN;
    server_tokens off;
    ssl_certificate $CERT/fullchain.pem;
    ssl_certificate_key $CERT/privkey.pem;
    ssl_protocols TLSv1.2 TLSv1.3;
    root /var/www/panksvpn;
    location / { try_files \$uri /index.html; }
}
NGINX
quiet nginx -t || die "Настройки nginx не прошли проверку"
quiet systemctl restart nginx

say 42 "Скачиваю панель 3x-ui"
fetch_panel

say 60 "Ставлю панель"
random() { openssl rand -hex 32 | cut -c1-"$1"; }
PANEL_USER="panks$(random 6)"; PANEL_PASS="$(random 24)"; BASE_PATH="$(random 18)"
cp -a "$HERE/unpacked/x-ui" "$XUI"; chown -R root:root "$XUI"
install -d -m 700 /etc/x-ui
install -m 755 "$XUI/x-ui.sh" /usr/bin/x-ui
install -m 644 "$XUI/x-ui.service.debian" /etc/systemd/system/x-ui.service
systemctl daemon-reload
settings="$("$XUI/x-ui" setting -username "$PANEL_USER" -password "$PANEL_PASS" -port "$PANEL_PORT" -webBasePath "$BASE_PATH" 2>&1)" || die "Панель не приняла настройки"
grep -q "Username and password updated successfully" <<< "$settings" || die "Панель не сохранила логин и пароль"
quiet "$XUI/x-ui" cert -webCert "$CERT/fullchain.pem" -webCertKey "$CERT/privkey.pem"
TOKEN="$("$XUI/x-ui" setting -getApiToken -tokenName panksvpn-admin 2> /dev/null | sed -n 's/^apiToken: //p')"
[ -n "$TOKEN" ] || die "Панель не выдала ключ управления"
quiet systemctl enable x-ui; quiet systemctl restart x-ui
for i in $(seq 1 40); do
    code="$(curl -ks -o /dev/null -w '%{http_code}' -H "Authorization: Bearer $TOKEN" "https://127.0.0.1:$PANEL_PORT/$BASE_PATH/panel/api/server/status" || true)"
    [ "$code" = 200 ] && break
    [ "$i" -lt 40 ] || die "Панель не ответила после запуска"
    sleep 1
done

say 78 "Ставлю WDTT"
WDTT_DB="$HERE/passwords.json"
printf '{"main_password":"%s","public_ip":"%s","default_ports":"%s,56001,9000","max_passwords":500,"passwords":{},"devices":{}}' "$(random 24)" "$DOMAIN" "$WDTT_PORT" > "$WDTT_DB"
chmod 600 "$WDTT_DB"
WDTT_INSTALL_MODE=fresh WDTT_DTLS_PORT="$WDTT_PORT" WDTT_SSH_PORT="$SSH_PORT" WDTT_MAX_PASSWORDS=500 WDTT_STAGED_DB="$WDTT_DB" WDTT_STAGED_SERVER="$HERE/wdtt-server" \
    bash "$HERE/deploy.sh" install >> "$LOG" 2>&1 || die "WDTT не установился. Подробности на сервере в файле $LOG"
for i in $(seq 1 20); do
    [ -S /run/wdtt/admin.sock ] && break
    [ "$i" -lt 20 ] || die "WDTT не запустился"
    sleep 1
done

say 95 "Завершаю"
tune; systemctl restart x-ui wdtt
for i in $(seq 1 30); do
    systemctl is-active --quiet x-ui && [ -S /run/wdtt/admin.sock ] && break
    [ "$i" -lt 30 ] || die "Службы не запустились после настройки памяти"
    sleep 1
done
date -Is > "$CONF/installed"
RESULT="$(printf '{"panelUrl":"https://%s:%s/%s","token":"%s","username":"%s","password":"%s","cert":"%s"}' "$DOMAIN" "$PANEL_PORT" "$BASE_PATH" "$TOKEN" "$PANEL_USER" "$PANEL_PASS" "$CERT" | base64 -w0)"
say 100 "Сервер установлен"
echo "PANKS_RESULT|$RESULT"
