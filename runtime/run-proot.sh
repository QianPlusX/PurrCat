#!/system/bin/sh
# 非 Root PRoot 原生直跑入口：支持主环境与独立环境的 PRoot，零拷贝直跑原生 CLI。
set -eu
base="${GALIAIS_APP_FILES:?缺少应用目录}"
cache="${GALIAIS_APP_CACHE:?缺少缓存目录}"
nlib="${GALIAIS_NATIVE_LIB:?missing GALIAIS_NATIVE_LIB}"
env_id="${GALIAIS_ENV_ID:-default}"
case "$env_id" in *[!a-z0-9]*|?|??|???) echo "环境编号无效" >&2; exit 126 ;; esac
test "${#env_id}" -le 12 || exit 126
root="${GALIAIS_ENV_ROOT:-$base/linux-proot}"
mode_root=0
if test "${1:-}" = --root; then
    mode_root=1
    shift
fi
if test "${GALIAIS_PROOT_FAKE_ROOT:-0}" = "1" || test "${GALIAIS_RUN_USER:-${GALIAIS_ENV_USER:-}}" = "root"; then
    mode_root=1
fi
test "$#" -gt 0
test -x "$nlib/libproot.so"
test -x "$nlib/libproot-loader.so"
test -f "$nlib/libbin_node.so"
if test "$env_id" != default; then
    test "$root" = "$base/lx/$env_id" && test ! -L "$base/lx" || exit 126
fi
test ! -L "$root" && test ! -L "$root/.galiais-ready" && test -f "$root/.galiais-ready" || exit 126

run_user="${GALIAIS_RUN_USER:-${GALIAIS_ENV_USER:-agent}}"
case "$run_user" in
    ''|root|*/*|.*|*[!A-Za-z0-9._-]*) run_user="agent" ;;
esac
# 镜像中的路径不能把宿主启动文件写到环境外。
for _rel in opt opt/galiais-native opt/galiais-glibc opt/galiais-codex opt/galiais-profiles opt/galiais-oci-stage \
    home "home/$run_user" "home/$run_user/workspace" proc dev tmp; do
    test ! -L "$root/$_rel" || { echo "环境目录包含符号链接" >&2; exit 126; }
done
if test "$env_id" != default; then
    for _rel in android usr usr/lib usr/lib/chatgpt usr/lib/chatgpt/resources; do
        test ! -L "$root/opt/galiais-codex/$_rel" || { echo "运行时目录包含符号链接" >&2; exit 126; }
    done
    for _entry in node rg galiais; do
        _file="$root/opt/galiais-codex/usr/lib/chatgpt/resources/$_entry"
        test ! -L "$_file" && { test ! -e "$_file" || test -f "$_file"; } || exit 126
    done
fi
mkdir -p "$cache/proot-tmp" "$root/opt/galiais-native" "$root/opt/galiais-profiles" "$root/home/$run_user/workspace"

resources="$root/opt/galiais-codex/usr/lib/chatgpt/resources"
mkdir -p "$resources"
write_musl_aware_wrapper() {
    local target_path="$1"
    local native_bin="$2"
    if test -L "$target_path"; then rm -f "$target_path"; fi
    cat > "$target_path" <<EOF
#!/bin/sh
if [ ! -e /lib/ld-linux-aarch64.so.1 ] && [ ! -e /usr/lib/ld-linux-aarch64.so.1 ] && [ ! -e /lib64/ld-linux-x86-64.so.2 ] && [ ! -e /lib/ld-linux-x86-64.so.2 ] && [ -d /opt/galiais-glibc/lib ]; then
    for _ld in /opt/galiais-glibc/lib/ld-linux-*.so.*; do
        if [ -x "\$_ld" ]; then
            exec "\$_ld" --library-path /opt/galiais-glibc/lib "$native_bin" "\$@"
        fi
    done
fi
exec "$native_bin" "\$@"
EOF
    chmod 755 "$target_path"
}

if test "$env_id" != "default"; then
    mkdir -p "$root/opt/galiais-codex/android"
    write_musl_aware_wrapper "$resources/node" "/opt/galiais-native/libbin_node.so"
    test -f "$nlib/libbin_rg.so" && write_musl_aware_wrapper "$resources/rg" "/opt/galiais-native/libbin_rg.so"
    cat > "$resources/galiais" <<'EOF'
#!/bin/sh
exec /opt/galiais-codex/usr/lib/chatgpt/resources/node /opt/galiais-codex/android/galiais-cli.mjs "$@"
EOF
    chmod 755 "$resources/galiais"
fi

export LD_LIBRARY_PATH="$nlib"
export PROOT_LOADER="$nlib/libproot-loader.so"
export PROOT_LOADER_32="$nlib/libproot-loader32.so"
export PROOT_TMP_DIR="$cache/proot-tmp"
export TMPDIR="$cache/proot-tmp"
if test "${GALIAIS_PROOT_NO_SECCOMP:-0}" = "1" || test "${PROOT_NO_SECCOMP:-0}" = "1" || { [ "$(getprop ro.build.version.sdk)" = 28 ] && [ "$(uname -m)" = x86_64 ]; }; then
    export PROOT_NO_SECCOMP=1
fi
ca_cert="${GALIAIS_CA_CERT_FILE:-/etc/ssl/certs/ca-certificates.crt}"
if ! test -f "$root$ca_cert" && test -f "$root/etc/pki/tls/certs/ca-bundle.crt"; then
    ca_cert="/etc/pki/tls/certs/ca-bundle.crt"
fi
env_bin="/usr/bin/env"
test -x "$root$env_bin" || env_bin="/bin/env"

canonical_tz() {
    case "$1" in
        Asia/Calcutta) printf '%s' "Asia/Kolkata" ;;
        Asia/Chongqing|Asia/Chungking|Asia/Harbin|PRC) printf '%s' "Asia/Shanghai" ;;
        Asia/Kashgar) printf '%s' "Asia/Urumqi" ;;
        Asia/Katmandu) printf '%s' "Asia/Kathmandu" ;;
        Asia/Macao) printf '%s' "Asia/Macau" ;;
        Asia/Rangoon) printf '%s' "Asia/Yangon" ;;
        Asia/Saigon) printf '%s' "Asia/Ho_Chi_Minh" ;;
        Asia/Ujung_Pandang) printf '%s' "Asia/Makassar" ;;
        Europe/Kiev) printf '%s' "Europe/Kyiv" ;;
        ROC) printf '%s' "Asia/Taipei" ;;
        ROK) printf '%s' "Asia/Seoul" ;;
        Japan) printf '%s' "Asia/Tokyo" ;;
        Hongkong) printf '%s' "Asia/Hong_Kong" ;;
        Singapore) printf '%s' "Asia/Singapore" ;;
        US/Eastern) printf '%s' "America/New_York" ;;
        US/Central) printf '%s' "America/Chicago" ;;
        US/Mountain) printf '%s' "America/Denver" ;;
        US/Pacific) printf '%s' "America/Los_Angeles" ;;
        US/Alaska) printf '%s' "America/Anchorage" ;;
        US/Hawaii) printf '%s' "Pacific/Honolulu" ;;
        GMT|GMT0|GMT+0|GMT-0|Etc/GMT|Etc/GMT+0|Etc/GMT-0|Etc/UTC|Universal|Zulu) printf '%s' "UTC" ;;
        *) printf '%s' "$1" ;;
    esac
}
host_posix_offset() {
    _z=$(date +%z 2>/dev/null || true)
    case "$_z" in
        +0000|-0000) printf '%s' "UTC0" ;;
        [+-][0-9][0-9][0-9][0-9])
            _sgn=${_z%????}
            _hhmm=${_z#?}
            _hh=${_hhmm%??}; _hh=${_hh#0}; _hh=${_hh:-0}
            _mm=${_hhmm#??}; _mm=${_mm#0}; _mm=${_mm:-0}
            _ps=$(test "$_sgn" = "+" && printf '-' || printf '+')
            if test "$_mm" -eq 0; then printf 'UTC%s%d' "$_ps" "$_hh"; else printf 'UTC%s%d:%02d' "$_ps" "$_hh" "$_mm"; fi
            ;;
    esac
}
is_safe_tz() {
    case "$1" in
        ""|/*|*/|*..*|*[!A-Za-z0-9_+/-]*) return 1 ;;
    esac
    test "${#1}" -le 64
}
env_tz="${GALIAIS_ENV_TZ:-}"
env_tz_posix="${GALIAIS_ENV_TZ_POSIX:-}"
tz_marker="$base/lx-tz-$env_id"
if test -z "$env_tz" && test -f "$tz_marker" && test ! -L "$tz_marker"; then
    { IFS= read -r env_tz || true; IFS= read -r _m_posix || true; } < "$tz_marker"
    if test "$env_tz" != "AUTO" && test -z "$env_tz_posix"; then
        env_tz_posix="$_m_posix"
    fi
fi
if test -z "$env_tz" || test "$env_tz" = "AUTO"; then
    _live_tz=$(getprop persist.sys.timezone 2>/dev/null || true)
    _host_tz=""
    _host_posix=""
    if test -f "$base/lx-tz-host" && test ! -L "$base/lx-tz-host"; then
        { IFS= read -r _host_tz || true; IFS= read -r _host_posix || true; } < "$base/lx-tz-host"
    fi
    if test -n "$_live_tz"; then
        env_tz="$_live_tz"
        if test -z "$env_tz_posix" && test "$(canonical_tz "$_live_tz")" = "$(canonical_tz "$_host_tz")"; then
            env_tz_posix="$_host_posix"
        fi
    else
        env_tz="$_host_tz"
        test -n "$env_tz_posix" || env_tz_posix="$_host_posix"
    fi
fi
env_tz=$(canonical_tz "${env_tz:-}")
tz_fallback=""
if is_safe_tz "$env_tz"; then
    tz_synced=0
    if test -d "$root/etc" && test ! -L "$root/etc"; then
        if test ! -d "$root/etc/timezone"; then
            cur_tz=""
            if test -f "$root/etc/timezone" && test ! -L "$root/etc/timezone"; then
                IFS= read -r cur_tz < "$root/etc/timezone" || true
            fi
            if test "$cur_tz" != "$env_tz"; then
                _tz_tmp=$(mktemp "$root/etc/.timezone.XXXXXXXX" 2>/dev/null || true)
                if test -n "$_tz_tmp"; then
                    if printf '%s\n' "$env_tz" > "$_tz_tmp" 2>/dev/null; then
                        chmod 644 "$_tz_tmp" 2>/dev/null || true
                        mv -f "$_tz_tmp" "$root/etc/timezone" 2>/dev/null || rm -f "$_tz_tmp" 2>/dev/null || true
                    else
                        rm -f "$_tz_tmp" 2>/dev/null || true
                    fi
                fi
            fi
        fi
        if test -f "$root/usr/share/zoneinfo/$env_tz" && test ! -d "$root/etc/localtime"; then
            cur_lt=$(readlink "$root/etc/localtime" 2>/dev/null || true)
            if test "$cur_lt" = "/usr/share/zoneinfo/$env_tz"; then
                tz_synced=1
            else
                _lt_tmp="$root/etc/.localtime.$$.tmp"
                rm -f "$_lt_tmp" 2>/dev/null || true
                if ln -s "/usr/share/zoneinfo/$env_tz" "$_lt_tmp" 2>/dev/null && mv -f "$_lt_tmp" "$root/etc/localtime" 2>/dev/null; then
                    tz_synced=1
                else
                    rm -f "$_lt_tmp" 2>/dev/null || true
                fi
            fi
        fi
    fi
    if test "$tz_synced" != 1; then
        case "${env_tz_posix:-}" in
            ""|*[!A-Za-z0-9_:+-]*)
                _hp=$(host_posix_offset)
                tz_fallback="${_hp:-$env_tz}"
                ;;
            *) tz_fallback="$env_tz_posix" ;;
        esac
    fi
fi

if test -n "${GALIAIS_USER_ENV_FILE:-}" && test -f "$GALIAIS_USER_ENV_FILE"; then
    while IFS= read -r _kv || test -n "${_kv:-}"; do
        case "$_kv" in
            [A-Za-z_]*=*) set -- "$_kv" "$@" ;;
        esac
    done < "$GALIAIS_USER_ENV_FILE"
fi
if test -n "$tz_fallback"; then
    set -- "TZ=$tz_fallback" "$@"
fi

generation="$nlib"
if test "$env_id" = default && test -s "$base/workspace-mounts.list"; then
    test ! -L "$base/workspace-mounts.list" || exit 126
    digest=$(sha256sum < "$base/workspace-mounts.list")
    generation="$nlib:${digest%% *}"
fi

if test "$mode_root" = 1; then
    set -- -w / "$env_bin" -i HOME=/root PATH=/opt/galiais-codex/usr/lib/chatgpt/resources:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin DEBIAN_FRONTEND=noninteractive LANG=C.UTF-8 SSL_CERT_FILE="$ca_cert" GALIAIS_RUNTIME_MODE=proot GALIAIS_ENV_ID="$env_id" GALIAIS_LAUNCH_ID="${GALIAIS_LAUNCH_ID:-}" GALIAIS_RUNTIME_GENERATION="$generation" HTTP_PROXY="${GALIAIS_HTTP_PROXY:-}" HTTPS_PROXY="${GALIAIS_HTTPS_PROXY:-}" ALL_PROXY="${GALIAIS_ALL_PROXY:-}" NO_PROXY="${GALIAIS_NO_PROXY:-127.0.0.1,localhost}" "$@"
    set -- -0 "$@"
else
    run_home="/home/$run_user"
    set -- -w "$run_home/workspace" "$env_bin" -i HOME="$run_home" USER="$run_user" LOGNAME="$run_user" PATH="/opt/galiais-codex/usr/lib/chatgpt/resources:$run_home/.local/bin:$run_home/.galiais/npm-global/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin" LANG=C.UTF-8 SSL_CERT_FILE="$ca_cert" GALIAIS_RUNTIME_MODE=proot GALIAIS_ENV_ID="$env_id" GALIAIS_LAUNCH_ID="${GALIAIS_LAUNCH_ID:-}" GALIAIS_RUNTIME_GENERATION="$generation" HTTP_PROXY="${GALIAIS_HTTP_PROXY:-}" HTTPS_PROXY="${GALIAIS_HTTPS_PROXY:-}" ALL_PROXY="${GALIAIS_ALL_PROXY:-}" NO_PROXY="${GALIAIS_NO_PROXY:-127.0.0.1,localhost}" "$@"
    set -- -i 60000:60000 "$@"
fi

# 仅主环境自动挂载分身。
if test "$env_id" = default && test "${GALIAIS_PACKAGE_ADMIN:-0}" != 1; then
    mkdir -p "$base/ap"
    test ! -L "$base/ap" && test -w "$base/ap" || { echo "应用分身目录不可写，请先修复目录权限" >&2; exit 126; }
    chmod 0700 "$base/ap"
    set -- -b "$base/ap:/opt/galiais-profiles" "$@"
fi
if test "$env_id" = "default"; then
    if test "${GALIAIS_PACKAGE_ADMIN:-0}" != 1 && test -s "$base/workspace-mounts.list"; then
        while IFS='|' read -r src dst; do
            case "$src" in *:*|*'|'*|*'\'*|*/../*|*/..|*//*|*/./*|*/.|*/) continue ;; esac
            printf '%s\n' "$src" | grep -Eq '^/storage/(emulated/[0-9]+|[0-9a-fA-F]{4}-[0-9a-fA-F]{4}|[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12})/.+' || continue
            id=${dst#/mnt/purrcat-}
            case "$id" in *[!0-9a-f]*) continue ;; esac
            test "${#id}" = 20 && test "$dst" = "/mnt/purrcat-$id" || continue
            test -d "$src" && test -r "$src" && test -w "$src" && test "$(readlink -f "$src")" = "$src" || continue
            set -- -b "$src:$dst" "$@"
        done < "$base/workspace-mounts.list"
    fi
    mkdir -p "$base/lx-stage" "$root/opt/galiais-oci-stage" "$root/opt/galiais-codex/vm-runtime"
    test -d "$base/proot-archives" && test ! -L "$base/proot-archives" || { echo "PRoot 离线资源目录无效" >&2; exit 1; }
    set -- -b "$base/lx-stage:/opt/galiais-oci-stage" -b "$base/proot-archives:/opt/galiais-codex/vm-runtime" "$@"
else
    test -d "$base/proot-guest" && test ! -L "$base/proot-guest" || { echo "PRoot CLI 资源目录无效" >&2; exit 1; }
    set -- -b "$base/proot-guest:/opt/galiais-codex/android" "$@"
fi
if test -d "$base/lx-glibc/lib" && { test "${GALIAIS_IS_MUSL:-0}" = "1" || ls "$root/lib/ld-musl-"* >/dev/null 2>&1 || ls "$root/usr/lib/ld-musl-"* >/dev/null 2>&1; }; then
    mkdir -p "$root/opt/galiais-glibc"
    set -- -b "$base/lx-glibc:/opt/galiais-glibc" "$@"
fi
if test "${GALIAIS_PACKAGE_ADMIN:-0}" = 1; then
    unset GALIAIS_EXTRA_MOUNTS_FILE
elif test -z "${GALIAIS_EXTRA_MOUNTS_FILE:-}" && test -f "$base/lx-mounts-${env_id}.list"; then
    GALIAIS_EXTRA_MOUNTS_FILE="$base/lx-mounts-${env_id}.list"
fi
if test -n "${GALIAIS_EXTRA_MOUNTS_FILE:-}"; then
    test -f "$GALIAIS_EXTRA_MOUNTS_FILE" || exit 1
    test ! -L "$GALIAIS_EXTRA_MOUNTS_FILE" || exit 126
    while IFS='|' read -r _m_src _m_dst _m_mode || test -n "${_m_src:-}"; do
        case "$_m_src" in /*) ;; *) exit 126 ;; esac
        case "$_m_dst" in /*) ;; *) exit 126 ;; esac
        for _path in "$_m_src" "$_m_dst"; do
            case "$_path/" in *//*|*/../*|*/./*|*:*) echo "挂载路径无效" >&2; exit 126 ;; esac
        done
        case "$_m_dst/" in
            /opt/*|/sys/*|/proc/*|/dev/*|/bin/*|/sbin/*|/lib/*|/lib64/*|/usr/*|/etc/*|/var/*|/tmp/*)
                echo "不能覆盖系统目录" >&2; exit 126 ;;
        esac
        test -e "$_m_src" || { echo "挂载源不存在" >&2; exit 1; }
        test "${_m_mode:-rw}" != ro || { echo "PRoot 不支持内核级只读挂载，请切换为读写或 Root 模式" >&2; exit 1; }
        test "$_m_mode" = rw || { echo "挂载模式无效" >&2; exit 1; }
        set -- -b "${_m_src}:${_m_dst}" "$@"
    done < "$GALIAIS_EXTRA_MOUNTS_FILE"
fi
proot_kernel="${GALIAIS_PROOT_KERNEL:-${GALIAIS_PROOT_KERNEL_RELEASE:-}}"
if test -n "$proot_kernel"; then
    set -- -k "$proot_kernel" "$@"
fi
if test "${GALIAIS_PROOT_KILL_ON_EXIT:-1}" = "1"; then
    set -- --kill-on-exit "$@"
fi
if test "${GALIAIS_PROOT_LINK2SYMLINK:-1}" != "0"; then
    set -- --link2symlink "$@"
fi
if test -n "${GALIAIS_PROOT_EXTRA_ARGS:-}"; then
    _extra_args=$(printf '%s\n' "$GALIAIS_PROOT_EXTRA_ARGS" | sed 's/^[[:space:]]*//;s/[[:space:]]*$//')
    set -f
    for _arg in $_extra_args; do
        case "$_arg" in
            ""|--bind*|-b*|-r*|--root*|-R*|-S*|-q*|--qemu*) ;;
            --kill-on-exit|--link2symlink|--sysvipc|-L|-p|-0) set -- "$_arg" "$@" ;;
            -k[A-Za-z0-9._-]*|-v[0-9]*) set -- "$_arg" "$@" ;;
        esac
    done
    set +f
fi
set -- -r "$root" -b /dev -b /proc -b /sys -b "$nlib:/opt/galiais-native" "$@"
if [ "$(uname -m)" = x86_64 ] && { [ "${GALIAIS_HOST_PAGE_SIZE:-4096}" -gt 4096 ] || [ "$(getprop ro.build.version.sdk)" = 28 ]; }; then
    export PROOT_FORCE_FOREIGN_BINARY=1
    set -- -q "$nlib/libbin_qemu_x86_64.so" "$@"
fi
exec "$nlib/libproot.so" "$@"
