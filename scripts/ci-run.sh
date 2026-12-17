#!/usr/bin/env bash
# Runs a command and, if it fails, puts the useful part of its output into the build's annotations.
set -uo pipefail
log="$(mktemp)"
"$@" 2>&1 | tee "$log"; code=${PIPESTATUS[0]}
if [ "$code" -ne 0 ]; then
  pick="$(grep -nE '^e: |error:|ERROR|FAILED|FAIL|What went wrong|Not found|No element|panic|AssertionError|Exception|^> ' "$log" | grep -vE 'UP-TO-DATE|NO-SOURCE' | cut -c1-400 | head -90)"
  text="$(printf '%s\n--- tail ---\n%s' "$pick" "$(tail -n 45 "$log" | cut -c1-300)")"
  text="${text//'%'/%25}"; text="${text//$'\r'/}"; text="${text//$'\n'/%0A}"
  echo "::error title=$(basename "$1")::${text:0:60000}"
fi
exit "$code"
