#!/system/bin/sh
# 免 Root PRoot 模式下常驻守护进程热重连时原子同步最新平台脚本。
set -eu
umask 022
base="${GALIAIS_APP_FILES:?缺少应用目录}"
root="$base/linux-proot"
source="$base/vm-runtime"
mkdir -p "$root/opt/galiais-codex/android" "$root/opt/galiais-codex/usr/lib/chatgpt/resources"
galiais_bin="$root/opt/galiais-codex/usr/lib/chatgpt/resources/galiais"
printf '%s\n' '#!/bin/sh' 'exec /opt/galiais-codex/usr/lib/chatgpt/resources/node /opt/galiais-codex/android/galiais-cli.mjs "$@"' > "$galiais_bin.next"
if [ -f "$galiais_bin" ] && [ -x "$galiais_bin" ] && cmp -s "$galiais_bin.next" "$galiais_bin" 2>/dev/null; then
    rm -f "$galiais_bin.next"
else
    chmod 755 "$galiais_bin.next"
    mv "$galiais_bin.next" "$galiais_bin"
fi
changed=0
while IFS= read -r name; do
    case "$name" in ''|.*|*[!a-zA-Z0-9._-]*) echo "无效的运行组件文件名" >&2; exit 1 ;; esac
    dst="$root/opt/galiais-codex/android/$name"
    if [ -f "$dst" ] && cmp -s "$source/$name" "$dst" 2>/dev/null; then
        continue
    fi
    cp "$source/$name" "$dst.next"
    case "$name" in *.sh) chmod 755 "$dst.next" ;; *) chmod 644 "$dst.next" ;; esac
    mv "$dst.next" "$dst"
    changed=1
done < "$source/guest-runtime.list"
. "$source/runtime-migration.sh"
remove_previous_launchers "$root"
if [ "$changed" = 1 ]; then
    find "$root/opt/galiais-codex/android" ! -type l -exec chmod a+rX {} + 2>/dev/null || true
fi
