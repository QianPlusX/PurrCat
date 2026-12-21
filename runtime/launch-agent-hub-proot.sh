#!/system/bin/sh
set -eu
base="${GALIAIS_APP_FILES:?缺少应用目录}"
exec /system/bin/sh "$base/vm-runtime/run-proot.sh" /opt/galiais-codex/usr/lib/chatgpt/resources/node /opt/galiais-codex/android/guest-mux.mjs agent-hub
