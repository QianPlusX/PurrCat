#!/system/bin/sh
# Root 原生直跑执行器：支持主环境与独立环境的 chroot，零 QEMU 开销。
set -eu
script_dir=$(cd "$(dirname "$0")" && pwd)
base="${GALIAIS_APP_FILES:-$(dirname "$script_dir")}"
. "$script_dir/host-identity.sh"
env_id="${GALIAIS_ENV_ID:-default}"
case "$env_id" in *[!a-z0-9]*|?|??|???) echo "环境编号无效" >&2; exit 126 ;; esac
test "${#env_id}" -le 12 || exit 126
root="${GALIAIS_ENV_ROOT:-$base/linux}"
test "$(id -u)" = 0
test "$#" -gt 0
uid=$(stat -c %u "$base")
app_id=$((uid % 100000))
test "$app_id" -ge 10000 || { echo "无效的 Android 应用 UID" >&2; exit 126; }

# Load only APK-supplied code before chroot, bind-remount, and the credential transition.
ensure_trusted_perl() {
    case "$(uname -m)" in
        aarch64) abi=arm64; triplet=aarch64-linux-gnu; loader=ld-linux-aarch64.so.1 ;;
        x86_64) abi=x86_64; triplet=x86_64-linux-gnu; loader=ld-linux-x86-64.so.2 ;;
        *) echo "不支持该架构的宿主降权程序" >&2; exit 126 ;;
    esac
    apk=$(/system/bin/cmd package path --user "$user_id" "$PKG" | sed -n '1s/^package://p')
    test -n "$apk" && test -f "$apk" || { echo "无法定位已安装的可信 APK" >&2; exit 126; }
    payload="$(dirname "$apk")/lib/$abi/libpayload_rootfs.so"
    test -f "$payload" || { echo "安装包缺少可信宿主降权组件" >&2; exit 126; }
    cache="/data/local/galiais-credentials$host_suffix"
    test ! -L /data/local && test "$(stat -c %u /data/local)" = 0 || { echo "不可信的宿主缓存目录" >&2; exit 126; }
    _dl_gid=$(stat -c %g /data/local 2>/dev/null || echo 0)
    mode=$(stat -c %a /data/local)
    case "$mode" in
        ''|*[!0-7]*|*[2367]) echo "宿主缓存目录权限异常 · $mode" >&2; exit 126 ;;
    esac
    if [ "$_dl_gid" != 0 ]; then
        case "$mode" in
            *[2367]?) echo "宿主缓存目录权限异常 · $mode" >&2; exit 126 ;;
        esac
    fi
    if ! test -d "$cache"; then
        mkdir -m 700 "$cache" && chown 0:0 "$cache" && chmod 700 "$cache" || test -d "$cache"
    elif [ ! -L "$cache" ] && [ "$(stat -c %u "$cache" 2>/dev/null || echo 1)" = 0 ]; then
        chown 0:0 "$cache" 2>/dev/null || true
        chmod 700 "$cache" 2>/dev/null || true
    fi
    _cache_stat=$(stat -c %u:%g:%a "$cache" 2>/dev/null || echo missing)
    case "$_cache_stat" in
        0:0:700|0:0:0700) ;;
        *) echo "降权组件缓存权限异常 · $_cache_stat" >&2; exit 126 ;;
    esac
    bundle="$cache/$(stat -c '%d-%i-%s-%Y' "$payload")"
    if ! test -f "$bundle/ready"; then
        (
            set -eu
            umask 077
            flock -x 9 9<&9
            if test -f "$bundle/ready"; then exit 0; fi
            tmp=$(mktemp -d "$cache/.install.XXXXXXXX")
            trap 'rm -rf -- "$tmp"' EXIT
            lib=./usr/lib/$triplet
            tar -xzf "$payload" -C "$tmp" ./usr/bin/perl "$lib/$loader" "$lib/libc.so.6" "$lib/libm.so.6" "$lib/libcrypt.so.1.1.0"
            stage="$tmp/bundle"
            mkdir -m 700 "$stage"
            for name in "$loader" libc.so.6 libm.so.6; do mv -f "$tmp/$lib/$name" "$stage/$name"; done
            mv -f "$tmp/$lib/libcrypt.so.1.1.0" "$stage/libcrypt.so.1"
            mv -f "$tmp/usr/bin/perl" "$stage/perl"
            touch "$stage/ready"
            rm -rf -- "$bundle"
            mv "$stage" "$bundle"
        ) 9<"$cache"
    fi
}

drop_and_exec() {
    ensure_trusted_perl
    exec /system/bin/env -i "$bundle/$loader" --library-path "$bundle" "$bundle/perl" -f -e '
        my ($abi, $root, $uid) = splice(@ARGV, 0, 3);
        die "invalid app uid" unless $uid =~ /^\d+$/ && $uid % 100000 >= 10000;
        $uid = int($uid);
        my ($prctl, $setgroups, $setresgid, $setresuid) =
            $abi eq "arm64" ? (167,159,149,147) : (157,116,119,117);
        syscall($prctl, 38, 1, 0, 0, 0) == 0 or die "no_new_privs: $!";
        chroot($root) && chdir("/") or die "chroot: $!";
        my $groups = pack("I2", 3003, $uid);
        syscall($setgroups, 2, $groups) == 0 or die "setgroups: $!";
        syscall($setresgid, $uid, $uid, $uid) == 0 or die "setresgid: $!";
        syscall($setresuid, $uid, $uid, $uid) == 0 or die "setresuid: $!";
        my $caps = pack("II", 0x20080522, 0);
        my $empty = pack("I6", (0) x 6);
        syscall(($abi eq "arm64" ? 91 : 126), $caps, $empty) == 0 or die "capset: $!";
        my ($gid, @groups) = split(/ /, $));
        die "credential mismatch" unless $> == $uid && $< == $uid && $gid == $uid &&
            join(",", sort {$a <=> $b} @groups) eq "3003,$uid";
        exec {$ARGV[0]} @ARGV or die "exec: $!";
    ' -- "$abi" "$root" "$uid" "$@"
}

if test "$1" = --verify-install; then
    root=$2
    case "$root" in "$base"/linux-install-*) ;; *) exit 126 ;; esac
    drop_and_exec /usr/bin/env -i PATH=/usr/local/bin:/usr/bin:/bin HOME=/home/agent /bin/sh /tmp/galiais-verify.sh
fi

if test "$env_id" != default; then
    test "$root" = "$base/lx/$env_id" && test ! -L "$base/lx" || exit 126
fi
test ! -L "$root" && test ! -L "$root/.galiais-ready" && test -f "$root/.galiais-ready" || exit 126
test -f "$base/native-lib.path"
IFS= read -r nlib < "$base/native-lib.path"
test -d "$nlib" && test -f "$nlib/libbin_node.so"

generation="$nlib"
if test "$env_id" = default && test -s "$base/workspace-mounts.list"; then
    test ! -L "$base/workspace-mounts.list" || exit 126
    digest=$(sha256sum < "$base/workspace-mounts.list")
    generation="$nlib:${digest%% *}"
fi

run_user="${GALIAIS_TARGET_USER:-${GALIAIS_RUN_USER:-${GALIAIS_ENV_USER:-agent}}}"
case "$run_user" in
    ''|[!a-z_]*|*[!a-z0-9_-]*) echo "非法 Linux 登录名" >&2; exit 126 ;;
esac
test "${#run_user}" -le 32 || { echo "Linux 登录名过长" >&2; exit 126; }
if test "$run_user" = root && test "${GALIAIS_ENV_UID:-0}" != 0; then
    echo "root 登录名与非零目标 UID 冲突" >&2; exit 126
fi
if test "$run_user" != root; then
    # 1000 is the historical guest default. The host kernel identity is the app UID.
    case "${GALIAIS_ENV_UID:-1000}" in
        1000|"$uid") ;;
        *) echo "普通 chroot 登录须映射到应用 UID $uid，默认值为 1000" >&2; exit 126 ;;
    esac
fi

is_mounted() {
    local sub="$1"
    if grep -qF " ${root}${sub} " /proc/mounts; then
        return 0
    fi
    case "$root" in
        /data/data/*)
            alt_root="/data/user/0/${root#/data/data/}"
            grep -qF " ${alt_root}${sub} " /proc/mounts
            return $?
            ;;
        /data/user/0/*)
            alt_root="/data/data/${root#/data/user/0/}"
            grep -qF " ${alt_root}${sub} " /proc/mounts
            return $?
            ;;
    esac
    return 1
}

mount_options() (
    # fdinfo identifies the visible mount even with stacked mounts and Android path aliases.
    exec 8<"$1" || exit 1
    id=
    while read -r field value rest; do
        if test "$field" = mnt_id:; then id=$value; break; fi
    done < /proc/self/fdinfo/8
    test -n "$id" || exit 1
    point=$(readlink -f "$1") || exit 1
    alt=$point
    case "$point" in
        /data/data/*) alt=/data/user/0/${point#/data/data/} ;;
        /data/user/0/*) alt=/data/data/${point#/data/user/0/} ;;
    esac
    while read -r mid parent dev subtree encoded flags rest; do
        test "$mid" = "$id" || continue
        mounted=$(printf '%b' "$encoded")
        if test "$mounted" = "$point" || test "$mounted" = "$alt"; then printf '%s' "$flags"; fi
        exit 0
    done < /proc/self/mountinfo
    exit 1
)

bind_custom_mount() {
    local src="$1"
    local dst_rel="$2"
    local ro_flag="$3"
    local extra_opts="${4:-}"
    case "$dst_rel" in
        /*) ;;
        *) test "$ro_flag" != ro; return ;;
    esac
    test -e "$src" || { test "$ro_flag" != ro; return; }
    local dst="${root}${dst_rel}"
    if test -d "$src"; then
        mkdir -p "$dst"
    else
        mkdir -p "$(dirname "$dst")"
        test ! -L "$dst" || rm -f "$dst"
        test -e "$dst" || : > "$dst"
    fi
    local created=0
    local opts
    if test "$ro_flag" = ro; then
        opts=$(mount_options "$dst") || { echo "无法读取挂载信息：$dst" >&2; exit 1; }
    elif is_mounted "$dst_rel"; then
        opts=mounted
    else
        opts=""
    fi
    if test -z "$opts"; then
        mount -o bind "$src" "$dst" || { test "$ro_flag" != ro; return; }
        created=1
    fi
    if test "$ro_flag" = ro; then
        local already_ro=0
        if test "$created" = 0 && test -z "$extra_opts" && test "$dst" -ef "$src" &&
            printf '%s' "$opts" | grep -qE '(^|,)ro(,|$)'; then
            already_ro=1
        fi
        if test "$already_ro" = 0; then
            if ! test "$dst" -ef "$src" || ! remount_bind_mount "$dst" ro "$extra_opts" ||
                ! mount_options "$dst" | grep -qE '(^|,)ro(,|$)'; then
                test "$created" = 0 || umount "$dst"
                echo "无法确认只读绑定挂载：$dst" >&2
                exit 1
            fi
        fi
    elif test -n "$extra_opts"; then
        remount_bind_mount "$dst" "" "$extra_opts"
    fi
}

remount_bind_mount() {
    local dst="$1"
    local ro_flag="$2"
    local extra_opts="${3:-}"
    local opt_str="remount"
    test "$ro_flag" = ro && opt_str="${opt_str},ro"
    opt_str="${opt_str},bind${extra_opts:+,$extra_opts}"
    if mount -o "$opt_str" "$dst" 2>/dev/null; then
        return 0
    fi
    # Android Toybox 0.8.12 mount cannot remount a bind mount read-only (attempts superblock remount -> EBUSY).
    # Invoke Linux mount(2) directly with MS_BIND|MS_REMOUNT via the APK-trusted Perl bundle while preserving VFS flags.
    test -x /system/bin/cmd && command -v ensure_trusted_perl >/dev/null 2>&1 || return 1
    local cur_opts
    cur_opts=$(mount_options "$dst" 2>/dev/null || true)
    ensure_trusted_perl
    /system/bin/env -i "$bundle/$loader" --library-path "$bundle" "$bundle/perl" -f -e '
        my ($abi, $dst, $cur, $ro, $extra) = @ARGV;
        my $sys_mount = ($abi eq "arm64") ? 40 : 165;
        my $flags = 4096 | 32;
        my %map = (
            ro => 1, nosuid => 2, nodev => 4, noexec => 8,
            sync => 16, noatime => 1024, nodiratime => 2048,
            relatime => 2097152, strictatime => 16777216,
        );
        for my $o (split(/,/, $cur)) {
            $flags |= $map{$o} if exists $map{$o} && $o ne "ro";
        }
        $flags |= 1 if $ro eq "ro";
        for my $o (split(/,/, $extra)) {
            $flags |= $map{$o} if exists $map{$o};
        }
        my $src = "";
        my $fstype = "";
        syscall($sys_mount, $src, $dst, $fstype, $flags, 0) == 0 or die "mount(remount,bind): $!";
    ' -- "$abi" "$dst" "$cur_opts" "$ro_flag" "$extra_opts"
}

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

setup_mounts() {
    run_user_dir="$run_user"
    if test "$run_user_dir" = root; then run_user_dir=agent; fi
    # 镜像中的路径不能把宿主启动文件写到环境外。
    for _rel in opt opt/galiais-native opt/galiais-glibc opt/galiais-codex opt/galiais-profiles opt/galiais-oci-stage \
        home "home/$run_user_dir" "home/$run_user_dir/workspace" proc dev tmp; do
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
    mkdir -p "$root/proc" "$root/dev" "$root/tmp" "$root/opt/galiais-native" "$root/opt/galiais-profiles" "$root/home/$run_user_dir/workspace"
    chmod 1777 "$root/tmp"
    if ! is_mounted "/proc"; then
        if test "${GALIAIS_HIDEPID:-1}" = "0"; then
            mount -t proc -o nosuid,nodev,noexec proc "$root/proc"
        else
            mount -t proc -o nosuid,nodev,noexec,hidepid=2 proc "$root/proc" 2>/dev/null \
                || mount -t proc -o nosuid,nodev,noexec proc "$root/proc"
        fi
    fi
    if ! is_mounted "/dev"; then
        mount -t tmpfs -o mode=755,size=1m,nosuid,noexec tmpfs "$root/dev"
        for device in null:1:3 zero:1:5 random:1:8 urandom:1:9 tty:5:0; do
            name=${device%%:*}
            rest=${device#*:}
            major=${rest%:*}
            minor=${rest#*:}
            test -e "$root/dev/$name" || mknod "$root/dev/$name" c "$major" "$minor"
            chmod 666 "$root/dev/$name"
        done
        ln -sf /proc/self/fd "$root/dev/fd"
    fi
    mkdir -p "$root/dev/shm" "$root/dev/pts"
    shm_mb="${GALIAIS_SHM_MB:-${GALIAIS_SHM_SIZE_MB:-64}}"
    if ! is_mounted "/dev/shm"; then
        mount -t tmpfs -o "mode=1777,size=${shm_mb}m,nosuid,nodev,noexec" tmpfs "$root/dev/shm" 2>/dev/null || chmod 1777 "$root/dev/shm"
    fi
    if ! is_mounted "/dev/pts"; then
        mount -t devpts -o newinstance,ptmxmode=0666,mode=0620 devpts "$root/dev/pts"
    fi
    ln -sf pts/ptmx "$root/dev/ptmx"

    # 可选 /sys 与硬件设备节点透传（USB / GPU / TUN / KVM / 自定义 /dev/*）
    sys_mode="${GALIAIS_SYS_MODE:-off}"
    if test "$sys_mode" = "ro" || test "$sys_mode" = "rw"; then
        mkdir -p "$root/sys"
        if ! is_mounted "/sys"; then
            if test "$sys_mode" = "ro"; then
                bind_custom_mount "/sys" "/sys" "ro" "nosuid,nodev,noexec"
            else
                mount -t sysfs -o nosuid,nodev,noexec sysfs "$root/sys" 2>/dev/null || true
            fi
        fi
    fi
    test "${GALIAIS_DEV_USB:-${GALIAIS_PASS_USB:-0}}" = "1" && bind_custom_mount "/dev/bus/usb" "/dev/bus/usb" "rw"
    if test "${GALIAIS_DEV_GPU:-${GALIAIS_PASS_GPU:-0}}" = "1"; then
        bind_custom_mount "/dev/dri" "/dev/dri" "rw"
        bind_custom_mount "/dev/kgsl-3d0" "/dev/kgsl-3d0" "rw"
    fi
    if test "${GALIAIS_DEV_TUN:-${GALIAIS_PASS_TUN:-0}}" = "1"; then
        if test -e /dev/net/tun; then bind_custom_mount "/dev/net/tun" "/dev/net/tun" "rw"
        elif test -e /dev/tun; then bind_custom_mount "/dev/tun" "/dev/net/tun" "rw"; fi
    fi
    test "${GALIAIS_DEV_KVM:-${GALIAIS_PASS_KVM:-0}}" = "1" && bind_custom_mount "/dev/kvm" "/dev/kvm" "rw"
    if test -n "${GALIAIS_CUSTOM_DEVS:-}"; then
        _old_ifs="$IFS"
        set -f
        IFS=':,'
        for _dev in $GALIAIS_CUSTOM_DEVS; do
            case "$_dev" in
                /dev/*..*|*[!A-Za-z0-9_./-]*) ;;
                /dev/[A-Za-z0-9]*) bind_custom_mount "$_dev" "$_dev" "rw" ;;
            esac
        done
        IFS="$_old_ifs"
        set +f
    fi

    # 子环境发现旧版挂载时，先等待用户停止环境。
    if test "$env_id" != default && { is_mounted "/opt/galiais-profiles" || is_mounted "/opt/solbraid-profiles"; }; then
        echo "请先停止此环境以卸载旧分身目录" >&2
        exit 126
    fi
    # 仅主环境自动挂载分身。
    if test "$env_id" = default && test "${GALIAIS_PACKAGE_ADMIN:-0}" != 1; then
        mkdir -p "$base/ap"
        test ! -L "$base/ap" && test ! -L "$root/opt/galiais-profiles" || { echo "分身目录不可为链接" >&2; exit 126; }
        if test "$(stat -c '%u:%g:%a' "$base/ap")" != "$uid:$uid:700"; then
            chown -h "$uid:$uid" "$base/ap"
            chmod 0700 "$base/ap"
            if command -v restorecon >/dev/null 2>&1; then restorecon "$base/ap" || true; fi
        fi
        bind_custom_mount "$base/ap" "/opt/galiais-profiles" "rw"
        test "$base/ap" -ef "$root/opt/galiais-profiles" || { echo "分身目录挂载失败" >&2; exit 126; }
    fi

    # 仅主环境挂载 OCI/RootFS 暂存交换目录与只读宿主 vm-runtime（供离线自编译直接复用内置 .tgz 资产，零挂载传播风险）
    if test "$env_id" = "default"; then
        mkdir -p "$base/lx-stage"
        bind_custom_mount "$base/lx-stage" "/opt/galiais-oci-stage" "rw"
        bind_custom_mount "$base/vm-runtime" "/opt/galiais-codex/vm-runtime" "ro"
    fi

    # Alpine / Void musl / OpenWrt 等 musl 发行版按需只读挂载独立轻量 glibc 兼容层
    if test -d "$base/lx-glibc/lib" && { test "${GALIAIS_IS_MUSL:-0}" = "1" || ls "$root/lib/ld-musl-"* >/dev/null 2>&1 || ls "$root/usr/lib/ld-musl-"* >/dev/null 2>&1; }; then
        bind_custom_mount "$base/lx-glibc" "/opt/galiais-glibc" "ro"
    fi

    # 用户自定义绑定挂载（来自 per-env mounts 文件，每行格式：hostPath|guestPath|ro或rw）
    extra_mount_opts=""
    test "${GALIAIS_MOUNT_NOEXEC:-0}" = "1" && extra_mount_opts="${extra_mount_opts:+${extra_mount_opts},}noexec"
    test "${GALIAIS_MOUNT_NOSUID:-0}" = "1" && extra_mount_opts="${extra_mount_opts:+${extra_mount_opts},}nosuid"
    test "${GALIAIS_MOUNT_NODEV:-0}" = "1" && extra_mount_opts="${extra_mount_opts:+${extra_mount_opts},}nodev"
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
            _check="$root$_m_dst"
            while test "$_check" != "$root"; do
                test ! -L "$_check" || { echo "挂载目录包含符号链接" >&2; exit 126; }
                _check="${_check%/*}"
            done
            case "$_m_mode" in ro|rw) ;; *) echo "挂载模式无效" >&2; exit 1 ;; esac
            bind_custom_mount "$_m_src" "$_m_dst" "${_m_mode:-rw}" "$extra_mount_opts"
            test "$_m_src" -ef "$root$_m_dst" || { echo "挂载未生效，请停止环境后重试" >&2; exit 126; }
        done < "$GALIAIS_EXTRA_MOUNTS_FILE"
    fi

    if test "$env_id" = default && test "${GALIAIS_PACKAGE_ADMIN:-0}" != 1 && test ! -L "$root/mnt"; then
        # Remove only mounts managed here. Never delete files at a mount point.
        for point in "$root"/mnt/purrcat-*; do
            test -d "$point" && test ! -L "$point" || continue
            id=${point##*/purrcat-}
            case "$id" in *[!0-9a-f]*) continue ;; esac
            test "${#id}" = 20 || continue
            dst="/mnt/purrcat-$id"
            is_mounted "$dst" || continue
            selected=$(grep -E "\|$dst$" "$base/workspace-mounts.list" 2>/dev/null || true)
            source_dir=${selected%|*}
            if test -z "$selected" || ! test "$point" -ef "$source_dir" || ! test "$(readlink -f "$source_dir")" = "$source_dir"; then
                umount "$point" 2>/dev/null || umount -l "$point"
                rmdir "$point" 2>/dev/null || true
            fi
        done
        if test -s "$base/workspace-mounts.list"; then
            while IFS='|' read -r src dst; do
                case "$src" in *:*|*'|'*|*'\'*|*/../*|*/..|*//*|*/./*|*/.|*/) continue ;; esac
                printf '%s\n' "$src" | grep -Eq '^/storage/(emulated/[0-9]+|[0-9a-fA-F]{4}-[0-9a-fA-F]{4}|[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12})/.+' || continue
                id=${dst#/mnt/purrcat-}
                case "$id" in *[!0-9a-f]*) continue ;; esac
                test "${#id}" = 20 && test "$dst" = "/mnt/purrcat-$id" || continue
                test -d "$src" && test "$(readlink -f "$src")" = "$src" && test ! -L "$root$dst" || continue
                if ! is_mounted "$dst"; then
                    if test -d "$root$dst"; then
                        test "$(stat -c '%u:%a' "$root$dst")" = "0:0" || continue
                        test -z "$(ls -A "$root$dst")" || continue
                    else
                        mkdir -m 000 "$root$dst" 2>/dev/null || continue
                    fi
                    mount -o bind "$src" "$root$dst" || { rmdir "$root$dst" 2>/dev/null || true; continue; }
                fi
            done < "$base/workspace-mounts.list"
        fi
    fi

    # 升级旧 APK 时解除遗留的 Codex 绑定。
    resources="$root/opt/galiais-codex/usr/lib/chatgpt/resources"
    codex_entry="$resources/codex"
    mkdir -p "$resources"
    if test "$env_id" != "default"; then
        bind_custom_mount "$base/vm-runtime" "/opt/galiais-codex/android" "ro"
        write_musl_aware_wrapper "$resources/node" "/opt/galiais-native/libbin_node.so"
        test -f "$nlib/libbin_rg.so" && write_musl_aware_wrapper "$resources/rg" "/opt/galiais-native/libbin_rg.so"
        cat > "$resources/galiais" <<'EOF'
#!/bin/sh
exec /opt/galiais-codex/usr/lib/chatgpt/resources/node /opt/galiais-codex/android/galiais-cli.mjs "$@"
EOF
        chmod 755 "$resources/galiais"
    fi

    test ! -L "$root/opt/.galiais-nlib" || exit 126
    prev_nlib=""
    if test -f "$root/opt/.galiais-nlib"; then
        IFS= read -r prev_nlib < "$root/opt/.galiais-nlib" || true
    fi
    if test "$prev_nlib" != "$nlib" || ! test "$root/opt/galiais-native/libbin_node.so" -ef "$nlib/libbin_node.so"; then
        if is_mounted "/opt/galiais-codex/usr/lib/chatgpt/resources/codex"; then
            umount "$codex_entry" 2>/dev/null || umount -l "$codex_entry" || true
        fi
        umount "$root/opt/galiais-native" 2>/dev/null || umount -l "$root/opt/galiais-native" 2>/dev/null || true
        mount -o bind "$nlib" "$root/opt/galiais-native"
        printf '%s\n' "$nlib" > "$root/opt/.galiais-nlib"
    fi

}

# Lock the root directory inode. Closing fd 9 releases the lock on every exit path.
(
    flock -x 9 || exit 1
    setup_mounts
) 9<"$root"

# 系统级保活加固：将本进程迁出 Android 应用 cgroup（防 Freezer 冻结与划卡/killUid 连坐）并设置内核 oom_score_adj
for _cg in /sys/fs/cgroup/cgroup.procs /sys/fs/cgroup/system/cgroup.procs; do
    if test -w "$_cg"; then
        if printf '%s\n' "$$" > "$_cg" 2>/dev/null; then
            break
        fi
    fi
done
for _cg in \
    /dev/freezer/cgroup.procs \
    /sys/fs/cgroup/freezer/cgroup.procs \
    /dev/cpuctl/cgroup.procs \
    /dev/cpuset/cgroup.procs \
    /dev/memcg/cgroup.procs \
    /sys/fs/cgroup/memory/cgroup.procs \
    /dev/stune/cgroup.procs \
    /dev/blkio/cgroup.procs; do
    if test -w "$_cg"; then
        printf '%s\n' "$$" > "$_cg" 2>/dev/null || true
    fi
done
oom_adj="${GALIAIS_OOM_ADJ:-${GALIAIS_OOM_SCORE_ADJ:--500}}"
case "$oom_adj" in
    -[0-9]*|[0-9]*)
        test "$oom_adj" -lt -800 && oom_adj=-800
        test "$oom_adj" -gt 1000 && oom_adj=1000
        ;;
    *) oom_adj=-500 ;;
esac
if test -w "/proc/$$/oom_score_adj"; then
    printf '%s\n' "$oom_adj" > "/proc/$$/oom_score_adj" 2>/dev/null || true
fi
if test -n "${GALIAIS_ULIMIT_NOFILE:-}"; then
    ulimit -n "$GALIAIS_ULIMIT_NOFILE" 2>/dev/null || true
fi
if test -n "${GALIAIS_ULIMIT_NPROC:-}"; then
    ulimit -u "$GALIAIS_ULIMIT_NPROC" 2>/dev/null || true
fi

ca_cert="${GALIAIS_CA_CERT_FILE:-/etc/ssl/certs/ca-certificates.crt}"
if ! test -f "$root$ca_cert" && test -f "$root/etc/pki/tls/certs/ca-bundle.crt"; then
    ca_cert="/etc/pki/tls/certs/ca-bundle.crt"
fi
if test "$run_user" = "root"; then
    run_home="/root"
    start_cwd="/root"
    run_path="/opt/galiais-codex/usr/lib/chatgpt/resources:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
else
    run_home="/home/$run_user"
    start_cwd="$run_home/workspace"
    run_path="/opt/galiais-codex/usr/lib/chatgpt/resources:$run_home/.local/bin:$run_home/.galiais/npm-global/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
fi
env_bin="/usr/bin/env"
if ! test -x "$root$env_bin"; then
    if test -x "$root/bin/env"; then env_bin="/bin/env"; fi
fi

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

set -- /bin/sh -c 'cd "$GALIAIS_START_CWD" 2>/dev/null || cd "$HOME" 2>/dev/null || cd /; exec "$@"' -- "$@"
if test "${GALIAIS_PACKAGE_ADMIN:-0}" != 1 && test -n "${GALIAIS_USER_ENV_FILE:-}" && test "$GALIAIS_USER_ENV_FILE" = "$base/lx-env-$env_id.env" && test -f "$GALIAIS_USER_ENV_FILE" && test ! -L "$GALIAIS_USER_ENV_FILE"; then
    while IFS= read -r _kv || test -n "${_kv:-}"; do
        case "$_kv" in
            GALIAIS_*=*|HOME=*|USER=*|LOGNAME=*) ;;
            [A-Za-z_]*=*) set -- "$_kv" "$@" ;;
        esac
    done < "$GALIAIS_USER_ENV_FILE"
fi
if test -n "$tz_fallback"; then
    set -- "TZ=$tz_fallback" "$@"
fi
set -- \
    HOME="$run_home" USER="$run_user" LOGNAME="$run_user" LANG=C.UTF-8 \
    GALIAIS_START_CWD="$start_cwd" \
    SSL_CERT_FILE="$ca_cert" \
    PATH="$run_path" \
    GALIAIS_RUNTIME_MODE=root \
    GALIAIS_ENV_ID="$env_id" \
    GALIAIS_LAUNCH_ID="${GALIAIS_LAUNCH_ID:-}" \
    GALIAIS_RUNTIME_GENERATION="$generation" \
    HTTP_PROXY="${GALIAIS_HTTP_PROXY:-}" HTTPS_PROXY="${GALIAIS_HTTPS_PROXY:-}" \
    ALL_PROXY="${GALIAIS_ALL_PROXY:-}" NO_PROXY="${GALIAIS_NO_PROXY:-127.0.0.1,localhost}" \
    "$@"

# Best-effort cgroup v2 资源配额（仅内核暴露 cgroup v2 控制器且允许写入时生效，失败绝不阻塞启动）。
if test -n "${GALIAIS_CPU_QUOTA_PCT:-}${GALIAIS_MEMORY_MAX_MB:-}${GALIAIS_CPU_SET:-}" && test -f /sys/fs/cgroup/cgroup.controllers; then
    _cg_dir="/sys/fs/cgroup/galiais-env-${env_id}"
    if mkdir -p "$_cg_dir" 2>/dev/null; then
        case "${GALIAIS_CPU_QUOTA_PCT:-}" in
            ''|*[!0-9]*) ;;
            *)
                if test "$GALIAIS_CPU_QUOTA_PCT" -ge 10 && test "$GALIAIS_CPU_QUOTA_PCT" -le 1600; then
                    _quota_us=$((GALIAIS_CPU_QUOTA_PCT * 1000))
                    printf '%d 100000\n' "$_quota_us" > "$_cg_dir/cpu.max" 2>/dev/null || true
                fi
                ;;
        esac
        case "${GALIAIS_MEMORY_MAX_MB:-}" in
            ''|*[!0-9]*) ;;
            *)
                if test "$GALIAIS_MEMORY_MAX_MB" -ge 128; then
                    printf '%sM\n' "$GALIAIS_MEMORY_MAX_MB" > "$_cg_dir/memory.max" 2>/dev/null || true
                fi
                ;;
        esac
        case "${GALIAIS_CPU_SET:-}" in
            ''|*[!0-9,-]*) ;;
            *) printf '%s\n' "$GALIAIS_CPU_SET" > "$_cg_dir/cpuset.cpus" 2>/dev/null || true ;;
        esac
        printf '%d\n' "$$" > "$_cg_dir/cgroup.procs" 2>/dev/null || true
    fi
fi

if test "$run_user" = "root"; then
    exec chroot "$root" "$env_bin" -i "$@"
else
    drop_and_exec "$env_bin" -i "$@"
fi
