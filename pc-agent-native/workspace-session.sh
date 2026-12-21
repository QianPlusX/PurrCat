#!/bin/bash
set -eu
openbox &
wm=$!
"$@" &
app=$!
galiais-desktop --dedicated-desktop --host 0.0.0.0 --no-discovery --auto-tls &
agent=$!
trap 'kill "$agent" "$app" "$wm" 2>/dev/null || true' EXIT
trap 'exit 0' TERM INT HUP
wait -n
