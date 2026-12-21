#!/system/bin/sh
# 常驻守护进程热重连（reattached）时原子同步最新平台脚本。
set -eu
script_dir=$(cd "$(dirname "$0")" && pwd)
base=$(dirname "$script_dir")
. "$script_dir/host-identity.sh"
root="$base/linux"
source="$base/vm-runtime"
test "$(id -u)" = 0
mkdir -p "$root/opt/galiais-codex/android" "$root/opt/galiais-codex/usr/lib/chatgpt/resources"
galiais_bin="$root/opt/galiais-codex/usr/lib/chatgpt/resources/galiais"
printf '%s\n' '#!/bin/sh' 'exec /opt/galiais-codex/usr/lib/chatgpt/resources/node /opt/galiais-codex/android/galiais-cli.mjs "$@"' > "$galiais_bin.next"
if [ -f "$galiais_bin" ] && [ -x "$galiais_bin" ] && cmp -s "$galiais_bin.next" "$galiais_bin" 2>/dev/null; then
    rm -f "$galiais_bin.next"
else
    chmod 755 "$galiais_bin.next"
    mv "$galiais_bin.next" "$galiais_bin"
fi
while IFS= read -r name; do
    case "$name" in ''|.*|*[!a-zA-Z0-9._-]*) echo "无效的运行组件文件名" >&2; exit 1 ;; esac
    dst="$root/opt/galiais-codex/android/$name"
    if [ -f "$dst" ] && cmp -s "$source/$name" "$dst" 2>/dev/null; then
        continue
    fi
    cp "$source/$name" "$dst.next"
    case "$name" in *.sh) chmod 755 "$dst.next" ;; *) chmod 644 "$dst.next" ;; esac
    mv "$dst.next" "$dst"
done < "$source/guest-runtime.list"
. "$source/runtime-migration.sh"
remove_previous_launchers "$root"
