#!/usr/bin/env bash
# Builds the 3x-ui archive with WDTT and without ads. Usage: scripts/build-panel.sh <output.tar.gz>
set -euo pipefail
root="$(cd "$(dirname "$0")/.." && pwd)"; out="$(realpath -m "$1")"
version="v$(tr -d '[:space:]' < "$root/panel/internal/config/version")"
work="$(mktemp -d)"
(cd "$root/panel/frontend" && npm ci --ignore-scripts && npm run build)
(cd "$root/panel" && CGO_ENABLED=1 CC=musl-gcc go build -buildvcs=false -trimpath -ldflags "-w -s -linkmode external -extldflags '-static'" -o "$work/x-ui-new" .)
# Xray, geo files and service units come from the official archive of the same version.
base="https://github.com/MHSanaei/3x-ui/releases/download/$version/x-ui-linux-amd64.tar.gz"
curl -fsSL --retry 4 -o "$work/base.tar.gz" "$base"
want="$(curl -fsSL --retry 4 "$base.sha256" | grep -oE '[0-9a-f]{64}' | head -1)"
echo "$want  $work/base.tar.gz" | sha256sum -c
tar -xzf "$work/base.tar.gz" -C "$work"
install -m 755 "$work/x-ui-new" "$work/x-ui/x-ui"
install -m 755 "$root/panel/x-ui.sh" "$work/x-ui/x-ui.sh"
install -m 644 "$root"/panel/x-ui.service.* "$work/x-ui/"
cp "$root/panel/LICENSE" "$work/x-ui/LICENSE"
mkdir -p "$(dirname "$out")"
tar --sort=name --mtime='@1700000000' --owner=0 --group=0 --numeric-owner -C "$work" -cf - x-ui | gzip -n9 > "$out"
