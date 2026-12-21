# 仅从实际私有目录解析宿主。主用户正式包沿用既有备份与开机脚本路径。
host_identity() {
    app_uid=$(stat -c %u "$base") || return 1
    case "$app_uid" in ''|*[!0-9]*) return 1 ;; esac
    [ "$((app_uid % 100000))" -ge 10000 ] || return 1
    user_id=$((app_uid / 100000))
    pkg_root=${base%/files}
    PKG=${pkg_root##*/}
    case "$PKG" in com.galiais.agent|com.galiais.agent.acceptance|com.galiais.agent.design) ;; *) return 1 ;; esac
    [ "$base" = "/data/user/$user_id/$PKG/files" ] ||
        { [ "$user_id" = 0 ] && [ "$base" = "/data/data/$PKG/files" ]; } || return 1
    [ ! -L "$base" ] && [ ! -L "$pkg_root" ] && [ "$(stat -c %u "$pkg_root")" = "$app_uid" ] || return 1
    [ "${GALIAIS_HOST_UID:-$app_uid}" = "$app_uid" ] && [ "${GALIAIS_HOST_PACKAGE:-$PKG}" = "$PKG" ] || return 1
    host_suffix="-$PKG-$app_uid"
    if [ "$user_id:$PKG" = 0:com.galiais.agent ]; then host_suffix=""; fi
}
host_identity || { echo '无法核对宿主身份，已停止操作' >&2; exit 126; }
