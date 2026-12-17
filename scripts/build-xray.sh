#!/usr/bin/env bash
# Builds app/libs/libv2ray.aar from a pinned source commit. Usage: scripts/build-xray.sh [path for a desktop xray]
set -euo pipefail
COMMIT=2588aa7d8eb8879a05ba98f263d13faf4facdaf1
root="$(cd "$(dirname "$0")/.." && pwd)"
work="${XRAY_WORK:-$(mktemp -d)}"
mkdir -p "$work" "$root/app/libs"
cd "$work"
git init -q . 2>/dev/null || true
git fetch -q --depth 1 https://github.com/2dust/AndroidLibXrayLite.git "$COMMIT"
git checkout -q "$COMMIT"
mobile="$(go list -m -f '{{.Version}}' golang.org/x/mobile)"
go install "golang.org/x/mobile/cmd/gomobile@$mobile" "golang.org/x/mobile/cmd/gobind@$mobile"
export PATH="$(go env GOPATH)/bin:$PATH"
gomobile init
gomobile bind -androidapi 28 -target=android/arm64,android/arm,android/amd64 -trimpath \
  -ldflags='-s -w -buildid= -checklinkname=0' -o "$root/app/libs/libv2ray.aar" ./
if [ -n "${1:-}" ]; then go build -mod=mod -trimpath -ldflags='-checklinkname=0' -o "$1" github.com/xtls/xray-core/main; fi
