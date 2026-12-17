#!/usr/bin/env bash
# Runs a command and, if it fails, puts the useful part of its output into the build's annotations.
set -uo pipefail
log="$(mktemp)"
"$@" 2>&1 | tee "$log"; code=${PIPESTATUS[0]}
if [ "$code" -ne 0 ]; then
  pick="$(grep -nE '^e: |error:|ERROR|FAILED|FAIL|What went wrong|Not found|No element|panic|AssertionError|Exception|Error: |^OK |^> ' "$log" | grep -vE 'UP-TO-DATE|NO-SOURCE|Task :[^ ]+( FROM-CACHE)?$|^[0-9]+: +[A-Z]+ ' | cut -c1-300 | head -18)"
  pick="$pick"$'\n'"$(grep -A3 'Internal error' "$log" | cut -c1-200 | head -8)"
  # GitHub keeps only about 4000 characters of a message.
  text="$(printf '%s\n--- tail ---\n%s' "$pick" "$(tail -n 22 "$log" | cut -c1-300)")"
  text="${text//'%'/%25}"; text="${text//$'\r'/}"; text="${text//$'\n'/%0A}"
  echo "::error title=$(basename "$1")::${text:0:4000}"
fi
exit "$code"
