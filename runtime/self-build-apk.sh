#!/usr/bin/env bash
# PurrCat 本机纯本地 ARM64 APK 自迭代构建流水线
# 能力：
#   1. status    : 检测本机 ARM64 JDK 17 / Android SDK (android-36) / 原生 aapt2 / 签名密钥 / 源码目录就绪度
#   2. bootstrap : 配置 ARM64 依赖并复用离线组件；签名密钥必须由用户提供原版本密钥
#   3. build     : 运行单测、按选定 ABI 构建并从 Gradle 元数据选择目标 APK
#   4. apply     : 经明确确认（--yes）后移交独立 Root 启动看门狗安装并验证首帧心跳（异常自动回滚）
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
HOME_DIR="${HOME:-/home/agent}"
SIGNING_PROPERTIES="${GALIAIS_SIGNING_PROPERTIES:-$HOME_DIR/.galiais/release-signing.properties}"
HEARTBEAT_FILE="/data/user/0/com.galiais.agent/files/self-update-healthy.json"
WATCHDOG_WORK_DIR="/data/adb/galiais-self-update"
WATCHDOG_STATUS_FILE="$WATCHDOG_WORK_DIR/status.json"
LEGACY_WATCHDOG_WORK_DIR="/data/local/tmp/galiais-self-update"

update_sdk_dir() (
    local properties="$1/local.properties" input=/dev/null tmp
    tmp=$(mktemp "$1/.local.properties.XXXXXXXX")
    trap 'rm -f "$tmp"' EXIT
    if [[ -e "$properties" ]]; then
        input="$properties"
    fi
    SDK_DIR="$2" awk '
        function emit_sdk(ending,    value) {
            value = ENVIRON["SDK_DIR"]
            gsub(/\\/, "\\\\\\\\", value)
            print "sdk.dir=" value ending
            written = 1
        }
        {
            line = $0
            sub(/\r$/, "", line)
            if (!continued) {
                sdk = line ~ /^[ \t\f]*sdk[.]dir([ \t\f:=]|$)/
                comment = line ~ /^[ \t\f]*[#!]/
                if (sdk && !written) emit_sdk($0 ~ /\r$/ ? "\r" : "")
            }
            if (!sdk) print
            match(line, /\\*$/)
            continued = !comment && RLENGTH % 2
        }
        END {
            if (!written) {
                if (continued) print ""
                emit_sdk("")
            }
        }
    ' "$input" > "$tmp"
    if [[ -s "$input" && -n "$(tail -c 1 "$input")" ]]; then
        truncate -s -1 "$tmp"
    fi
    if [[ -f "$properties" ]] && cmp -s "$tmp" "$properties"; then return 0; fi
    if [[ -e "$properties" ]]; then chmod --reference="$properties" "$tmp"; fi
    mv -f "$tmp" "$properties"
)

detect_arch() {
    uname -m 2>/dev/null || echo "unknown"
}

java_major_version() {
    local jbin="$1"
    [ -x "$jbin" ] || return 1
    local ver_line major
    ver_line="$("$jbin" -version 2>&1 | head -n 1 || true)"
    major="$(printf '%s' "$ver_line" | sed -n 's/.*version "\([0-9][0-9]*\).*/\1/p')"
    if [ "$major" = "1" ]; then
        major="$(printf '%s' "$ver_line" | sed -n 's/.*version "1\.\([0-9][0-9]*\).*/\1/p')"
    fi
    case "$major" in
        ''|*[!0-9]*) return 1 ;;
        *) printf '%s' "$major"; return 0 ;;
    esac
}

is_supported_java_home() {
    local dir="$1"
    [ -n "$dir" ] && [ -x "$dir/bin/java" ] || return 1
    local major
    major="$(java_major_version "$dir/bin/java" || echo 0)"
    [ "${major:-0}" -ge 17 ]
}

detect_java_home() {
    if is_supported_java_home "${JAVA_HOME:-}"; then
        echo "$JAVA_HOME"
        return
    fi
    for d in \
        "$HOME_DIR/.galiais/toolchains/java/current" \
        /usr/lib/jvm/java-17-openjdk-arm64 \
        /usr/lib/jvm/java-17-openjdk-amd64 \
        /usr/lib/jvm/java-21-openjdk-arm64 \
        /usr/lib/jvm/java-21-openjdk-amd64 \
        /usr/lib/jvm/default-java \
        "$HOME_DIR/jdk-17"; do
        if is_supported_java_home "$d"; then
            echo "$d"
            return
        fi
    done
    if command -v java >/dev/null 2>&1; then
        local jbin jhome
        jbin="$(readlink -f "$(command -v java)" 2>/dev/null || command -v java)"
        jhome="$(dirname "$(dirname "$jbin")")"
        if is_supported_java_home "$jhome"; then
            echo "$jhome"
        fi
    fi
}

detect_android_home() {
    for d in "${ANDROID_HOME:-}" "${ANDROID_SDK_ROOT:-}" "$HOME_DIR/android-sdk" "/opt/android-sdk"; do
        if [ -n "$d" ] && [ -d "$d" ]; then
            echo "$d"
            return
        fi
    done
    echo "$HOME_DIR/android-sdk"
}

detect_aapt2() {
    local sdk="$1"
    local cand=""
    # AGP 9 严格校验 android.aapt2FromMavenOverride 的文件名必须为 aapt2
    for cand in "${GALIAIS_AAPT2_BIN:-}" "$sdk"/build-tools/*/aapt2 "$sdk/arm64-tools/aapt2" "/usr/bin/aapt2"; do
        if [ -n "$cand" ] && [ -x "$cand" ]; then
            if "$cand" version >/dev/null 2>&1; then
                echo "$cand"
                return
            fi
        fi
    done
}

detect_repo_dir() {
    local explicit="${1:-}"
    for d in "$explicit" "${GALIAIS_REPO_DIR:-}" "$HOME_DIR/workspace/PurrCat" "$HOME_DIR/workspace/Galiais" "$HOME_DIR/workspace/GALIAIS" "$PWD"; do
        if [ -n "$d" ] && [ -f "$d/gradlew" ] && [ -f "$d/app/build.gradle.kts" ]; then
            (cd "$d" && pwd)
            return
        fi
    done
}

hydrate_offline_assets() {
    local repo="$1"
    local requested="${2:-arm64-v8a}" abi
    local -a requested_abis
    IFS=, read -r -a requested_abis <<< "$requested"
    local native_src="" native_abi d
    for d in "/opt/galiais-native" "${GALIAIS_NATIVE_LIB_DIR:-}"; do
        if [ -n "$d" ] && [ -f "$d/libbin_node.so" ]; then
            native_src="$d"
            break
        fi
    done
    if [ -n "$native_src" ]; then
        native_abi="$(host_abi "$(detect_arch)")"
        for abi in "${requested_abis[@]}"; do
            abi="${abi#"${abi%%[![:space:]]*}"}"
            abi="${abi%"${abi##*[![:space:]]}"}"
            [ -n "$abi" ] || continue
            [ "$abi" = "$native_abi" ] || continue
            hydrate_native_assets "$repo" "$native_src" "$abi"
            break
        done
    fi
    hydrate_runtime_assets "$repo"
}

hydrate_native_assets() {
    local repo="$1" native_src="$2" abi="$3"
    mkdir -p "$repo/downloads/offline/$abi"
    local manifest="$repo/runtime/components.json"
    local so_list=""
    if [ -f "$manifest" ] && command -v node >/dev/null 2>&1; then
        so_list="$(node -e '
            const fs = require("fs");
            const m = JSON.parse(fs.readFileSync(process.argv[1], "utf8"));
            const abi = process.argv[2];
            for (const entry of m.native?.[abi] || []) {
                if (entry.source === "offline" && /^lib[a-zA-Z0-9_-]+\.so$/.test(entry.name)) {
                    process.stdout.write(entry.name + "\n");
                }
            }
        ' "$manifest" "$abi" 2>/dev/null || true)"
    fi
    if [ -n "$so_list" ]; then
        local so
        while IFS= read -r so; do
            [ -n "$so" ] || continue
            if [ ! -f "$repo/downloads/offline/$abi/$so" ] && [ -f "$native_src/$so" ]; then
                ln -sf "$native_src/$so" "$repo/downloads/offline/$abi/$so"
            fi
        done <<< "$so_list"
    elif [ "$abi" = "arm64-v8a" ]; then
        local src_so base_so
        for src_so in "$native_src"/libbin_*.so "$native_src"/libpayload_*.so "$native_src"/libproot*.so "$native_src"/libtalloc.so "$native_src"/libandroid-shmem.so; do
            [ -f "$src_so" ] || continue
            base_so="$(basename "$src_so")"
            if [ ! -f "$repo/downloads/offline/arm64-v8a/$base_so" ]; then
                ln -sf "$src_so" "$repo/downloads/offline/arm64-v8a/$base_so"
            fi
        done
    fi
}

hydrate_runtime_assets() {
    local repo="$1"
    local rt_src tgz base
    mkdir -p "$repo/downloads/runtime"
    for rt_src in "/opt/galiais-codex/vm-runtime" "/data/user/0/com.galiais.agent/files/vm-runtime" "$SCRIPT_DIR"; do
        [ -d "$rt_src" ] || continue
        for tgz in "$rt_src"/official-plan-*.tgz "$rt_src"/xterm-*.tgz "$rt_src"/*-terminal-*.tgz; do
            [ -f "$tgz" ] || continue
            base="${tgz##*/}"
            [ -f "$repo/downloads/runtime/$base" ] || cp -f "$tgz" "$repo/downloads/runtime/$base"
        done
    done
}

read_json_file_or_empty() {
    if [ -r "$1" ]; then
        local raw
        raw="$(cat "$1" 2>/dev/null || true)"
        case "$raw" in
            '{'*'}'*) printf '%s' "$raw"; return ;;
        esac
    fi
    printf '{}'
}

json_escape() {
    printf '%s' "$1" | sed 's/\\/\\\\/g; s/"/\\"/g' | tr '\r\n' '  '
}

detect_signing_cert_sha256() {
    local props="$1"
    local java_home="$2"
    [ -r "$props" ] || return 0
    local kt=""
    if [ -n "$java_home" ] && [ -x "$java_home/bin/keytool" ]; then
        kt="$java_home/bin/keytool"
    elif command -v keytool >/dev/null 2>&1; then
        kt="$(command -v keytool)"
    fi
    [ -n "$kt" ] || return 0
    local store_file store_pass key_alias
    store_file="$(awk -F= '/^storeFile=/{sub(/^[^=]*=/,""); print; exit}' "$props" | tr -d '\r')"
    store_pass="$(awk -F= '/^storePassword=/{sub(/^[^=]*=/,""); print; exit}' "$props" | tr -d '\r')"
    key_alias="$(awk -F= '/^keyAlias=/{sub(/^[^=]*=/,""); print; exit}' "$props" | tr -d '\r')"
    [ -n "$store_file" ] && [ -r "$store_file" ] || return 0
    "$kt" -list -v -keystore "$store_file" -storepass "${store_pass:-android}" ${key_alias:+-alias "$key_alias"} 2>/dev/null \
        | awk '/SHA256:/{print $2; exit}' | tr -d '\r'
}

cmd_init_signing() {
    local ks="${HOME_DIR}/.galiais/galiais-signing.keystore"
    local alias_name="androiddebugkey"
    local store_pass="android"
    local key_pass="android"
    while [ $# -gt 0 ]; do
        case "$1" in
            --keystore) ks="${2:-}"; shift 2 ;;
            --alias) alias_name="${2:-}"; shift 2 ;;
            --store-pass) store_pass="${2:-}"; shift 2 ;;
            --key-pass) key_pass="${2:-}"; shift 2 ;;
            *) shift ;;
        esac
    done
    if [ ! -f "$ks" ] && [ -f "$HOME_DIR/.android/debug.keystore" ]; then
        mkdir -p "$(dirname "$ks")"
        cp -f "$HOME_DIR/.android/debug.keystore" "$ks"
        chmod 600 "$ks"
    fi
    [ -f "$ks" ] || { echo "ERROR: 未找到可用 keystore 文件：$ks" >&2; exit 1; }
    mkdir -p "$(dirname "$SIGNING_PROPERTIES")"
    cat > "$SIGNING_PROPERTIES" <<EOF
storeFile=$ks
storePassword=$store_pass
keyAlias=$alias_name
keyPassword=$key_pass
EOF
    chmod 600 "$SIGNING_PROPERTIES"
    local fp
    fp="$(detect_signing_cert_sha256 "$SIGNING_PROPERTIES" "$(detect_java_home || true)" || true)"
    printf '{"ok":true,"signingPropertiesPath":"%s","storeFile":"%s","signingCertSha256":"%s"}\n' \
        "$(json_escape "$SIGNING_PROPERTIES")" "$(json_escape "$ks")" "$(json_escape "$fp")"
}

# Preserve the original positional repository argument. Both setup commands
# also accept the build target and ABI list used by the subsequent build.
parse_setup_args() {
    repo_arg="" target="app" abis=""
    while [ $# -gt 0 ]; do
        case "$1" in
            --target) target="${2:?}"; shift 2 ;;
            --abis|--abi) abis="${2:?}"; shift 2 ;;
            --repo) repo_arg="${2:?}"; shift 2 ;;
            --*) echo "未知初始化参数 $1" >&2; return 1 ;;
            *) repo_arg="$1"; shift ;;
        esac
    done
    case "$target" in app|panel) ;; *) echo "构建目标无效" >&2; return 1 ;; esac
    if [ "$target" = app ] && [ -z "$abis" ]; then abis="$(host_abi "$(detect_arch)")"; fi
}

# Match tools/runtime-assets.cjs. Native cc cannot build another architecture.
missing_guard_compilers() {
    local repo="$1" target="$2" abis="$3" native abi triple package
    local -a requested packages=()
    [ "$target" = app ] && [ -n "$repo" ] && [ -f "$repo/runtime/plugin-sandbox.c" ] || return 0
    if command -v clang >/dev/null && command -v ld.lld >/dev/null; then return 0; fi
    native="$(host_abi "$(detect_arch)")"
    IFS=, read -r -a requested <<< "$abis"
    for abi in "${requested[@]}"; do
        abi="${abi#"${abi%%[![:space:]]*}"}"
        abi="${abi%"${abi##*[![:space:]]}"}"
        [ -n "$abi" ] || continue
        case "$abi" in
            arm64-v8a) triple=aarch64-linux-gnu; package=gcc-aarch64-linux-gnu ;;
            x86_64) triple=x86_64-linux-gnu; package=gcc-x86-64-linux-gnu ;;
            *) echo "不支持的插件隔离架构 $abi" >&2; return 1 ;;
        esac
        if command -v "$triple-gcc" >/dev/null; then continue; fi
        if [ "$abi" = "$native" ]; then
            if command -v cc >/dev/null || command -v gcc >/dev/null; then continue; fi
            package=gcc
        fi
        case " ${packages[*]} " in
            *" $package "*) ;;
            *) packages+=("$package") ;;
        esac
    done
    printf '%s' "${packages[*]}"
}

cmd_status() {
    local repo_arg target abis missing_compilers compiler
    parse_setup_args "$@"
    local arch java_home java_ver android_home aapt2_bin repo_dir
    arch="$(detect_arch)"
    java_home="$(detect_java_home || true)"
    java_ver=""
    local java_ok="false"
    if [ -n "$java_home" ] && [ -x "$java_home/bin/java" ]; then
        java_ver="$("$java_home/bin/java" -version 2>&1 | head -n 1 || true)"
        java_ok="true"
    fi
    android_home="$(detect_android_home)"
    local platform_ok="false"
    [ -f "$android_home/platforms/android-36/android.jar" ] && platform_ok="true"
    aapt2_bin="$(detect_aapt2 "$android_home" || true)"
    local aapt2_ok="false"
    [ -n "$aapt2_bin" ] && aapt2_ok="true"
    repo_dir="$(detect_repo_dir "$repo_arg" || true)"
    local repo_ok="false"
    [ -n "$repo_dir" ] && repo_ok="true"
    local keystore_ok="false"
    local signing_cert_sha256=""
    if [ ! -r "$SIGNING_PROPERTIES" ] && [ -r "$HOME_DIR/.galiais/release-signing.properties" ]; then
        SIGNING_PROPERTIES="$HOME_DIR/.galiais/release-signing.properties"
    fi
    if [ -r "$SIGNING_PROPERTIES" ]; then
        local sf
        sf="$(awk -F= '/^storeFile=/{sub(/^[^=]*=/,""); print; exit}' "$SIGNING_PROPERTIES" | tr -d '\r')"
        if [ -n "$sf" ] && [ -r "$sf" ]; then
            keystore_ok="true"
            signing_cert_sha256="$(detect_signing_cert_sha256 "$SIGNING_PROPERTIES" "$java_home" || true)"
        fi
    fi
    local native_ready="false"
    [ -f "/opt/galiais-native/libbin_node.so" ] && native_ready="true"

    local missing_json=""
    add_missing() {
        local item="$1"
        if [ -z "$missing_json" ]; then
            missing_json="\"$(json_escape "$item")\""
        else
            missing_json="$missing_json,\"$(json_escape "$item")\""
        fi
    }
    [ "$java_ok" = "true" ] || add_missing "openjdk-17-jdk"
    [ "$platform_ok" = "true" ] || add_missing "android-sdk:platforms;android-36"
    if [ "$arch" = "aarch64" ] && [ "$aapt2_ok" != "true" ]; then
        add_missing "arm64-aapt2"
    fi
    [ "$repo_ok" = "true" ] || add_missing "galiais-git-repo"
    missing_compilers="$(missing_guard_compilers "$repo_dir" "$target" "$abis")"
    for compiler in $missing_compilers; do add_missing "$compiler"; done
    [ "$keystore_ok" = "true" ] || add_missing "原版本签名配置"

    local ready="true"
    [ -n "$missing_json" ] && ready="false"

    local hb="{}"
    hb="$(read_json_file_or_empty "$HEARTBEAT_FILE")"
    local wd="{}"
    if [ -r "$WATCHDOG_STATUS_FILE" ]; then
        wd="$(read_json_file_or_empty "$WATCHDOG_STATUS_FILE")"
    elif [ -r "$LEGACY_WATCHDOG_WORK_DIR/status.json" ]; then
        wd="$(read_json_file_or_empty "$LEGACY_WATCHDOG_WORK_DIR/status.json")"
    fi
    local has_backup="false"
    if [ -r "$WATCHDOG_WORK_DIR/current" ]; then
        local cur_gen
        cur_gen="$(head -n 1 "$WATCHDOG_WORK_DIR/current" 2>/dev/null | tr -d '\r\n' || true)"
        case "$cur_gen" in
            backup-*)
                [ -f "$WATCHDOG_WORK_DIR/$cur_gen/base.apk" ] && has_backup="true"
                ;;
        esac
    fi
    if [ "$has_backup" != "true" ] && { [ -f "$WATCHDOG_WORK_DIR/last-known-good.apk" ] || [ -f "$LEGACY_WATCHDOG_WORK_DIR/last-known-good.apk" ]; }; then
        has_backup="true"
    fi

    printf '{"arch":"%s","javaHome":"%s","javaVersion":"%s","javaOk":%s,"androidHome":"%s","platform36Ok":%s,"aapt2Bin":"%s","aapt2Ok":%s,"repoDir":"%s","repoOk":%s,"keystoreOk":%s,"signingPropertiesPath":"%s","signingCertSha256":"%s","nativeOfflineHydratable":%s,"readyForLocalBuild":%s,"hasBackup":%s,"missing":[%s],"heartbeat":%s,"watchdogStatus":%s}\n' \
        "$(json_escape "$arch")" \
        "$(json_escape "$java_home")" \
        "$(json_escape "$java_ver")" \
        "$java_ok" \
        "$(json_escape "$android_home")" \
        "$platform_ok" \
        "$(json_escape "$aapt2_bin")" \
        "$aapt2_ok" \
        "$(json_escape "$repo_dir")" \
        "$repo_ok" \
        "$keystore_ok" \
        "$(json_escape "$SIGNING_PROPERTIES")" \
        "$(json_escape "$signing_cert_sha256")" \
        "$native_ready" \
        "$ready" \
        "$has_backup" \
        "$missing_json" \
        "$hb" \
        "$wd"
}

cmd_bootstrap() {
    local repo_arg target abis repo_dir android_home missing_compilers
    local -a compilers
    parse_setup_args "$@"
    repo_dir="$(detect_repo_dir "$repo_arg" || true)"
    missing_compilers="$(missing_guard_compilers "$repo_dir" "$target" "$abis")"
    read -r -a compilers <<< "$missing_compilers"
    android_home="$(detect_android_home)"
    mkdir -p "$android_home" "$HOME_DIR/.android"

    if [ "$(id -u)" = "0" ] && command -v apt-get >/dev/null 2>&1; then
        export DEBIAN_FRONTEND=noninteractive
        apt-get -o APT::Sandbox::User=root update -y
        apt-get -o APT::Sandbox::User=root install -y --no-install-recommends openjdk-17-jdk-headless unzip curl ca-certificates "${compilers[@]}"
    fi

    # ARM64 环境自动安装原生 aarch64-glibc aapt2（用于 AGP android.aapt2FromMavenOverride，文件名必须为 aapt2）
    if [ "$(detect_arch)" = "aarch64" ] && [ -z "$(detect_aapt2 "$android_home" || true)" ] && command -v curl >/dev/null 2>&1; then
        local aapt2_tag="${GALIAIS_ARM64_BT_TAG:-platform-tools-36.1.0}"
        local aapt2_direct="https://github.com/Commit451/android-arm-build-tools/releases/download/${aapt2_tag}/aapt2"
        local gh_mirror="" dl_proxy=""
        local net_cfg="$HOME_DIR/.galiais/download-network.json"
        if [ -r "$net_cfg" ] && command -v node >/dev/null 2>&1; then
            gh_mirror="$(node -e 'const c=JSON.parse(require("fs").readFileSync(process.argv[1],"utf8")); process.stdout.write(String(c.githubMirrorPrefix||"").trim());' "$net_cfg" 2>/dev/null || true)"
            dl_proxy="$(node -e 'const c=JSON.parse(require("fs").readFileSync(process.argv[1],"utf8")); process.stdout.write(String(c.proxyUrl||"").trim());' "$net_cfg" 2>/dev/null || true)"
        fi
        local curl_extra=()
        [ -n "$dl_proxy" ] && curl_extra+=(--proxy "$dl_proxy")
        local try_urls=()
        if [ -n "$gh_mirror" ]; then
            try_urls+=("${gh_mirror%/}/${aapt2_direct}")
        fi
        try_urls+=("$aapt2_direct")
        mkdir -p "$android_home/arm64-tools"
        local tmp_aapt2="$android_home/arm64-tools/aapt2.$$.tmp"
        local downloaded_url="" u
        for u in "${try_urls[@]}"; do
            if curl -fsSL --connect-timeout 20 --max-time 180 "${curl_extra[@]}" "$u" -o "$tmp_aapt2"; then
                downloaded_url="$u"
                break
            fi
            rm -f "$tmp_aapt2"
        done
        if [ -n "$downloaded_url" ] && [ -f "$tmp_aapt2" ]; then
            local expected_sha="${GALIAIS_AAPT2_SHA256:-}"
            if [ -z "$expected_sha" ] && [ "$aapt2_tag" = "platform-tools-36.1.0" ]; then
                expected_sha="4c26df03aaffd2878b5e57390b6a7b889583e804cfa62b35c3ed179ba6d5954a"
            fi
            if [ -z "$expected_sha" ]; then
                expected_sha="$(curl -fsSL --connect-timeout 15 --max-time 30 "${curl_extra[@]}" "${downloaded_url}.sha256" 2>/dev/null | awk '{print $1}' | tr -d '\r\n' || true)"
            fi
            if [ -z "$expected_sha" ] || ! [[ "$expected_sha" =~ ^[0-9a-fA-F]{64}$ ]]; then
                echo "ERROR: 缺少有效的 aapt2 SHA-256 校验值，已拒绝使用未验签二进制" >&2
                rm -f "$tmp_aapt2"
                exit 1
            fi
            local actual_sha
            actual_sha="$(sha256sum "$tmp_aapt2" | awk '{print $1}')"
            if [ "$actual_sha" != "$expected_sha" ]; then
                echo "ERROR: 下载的 aapt2 SHA-256 校验失败，预期 $expected_sha，实际 $actual_sha" >&2
                rm -f "$tmp_aapt2"
                exit 1
            fi
            chmod 755 "$tmp_aapt2"
            if ! "$tmp_aapt2" version >/dev/null 2>&1; then
                echo "ERROR: aapt2 校验失败，请检查是否为可执行的 ARM64 文件" >&2
                rm -f "$tmp_aapt2"
                exit 1
            fi
            mv -f "$tmp_aapt2" "$android_home/arm64-tools/aapt2"
        else
            rm -f "$tmp_aapt2"
        fi
    fi

    if [ -n "$repo_dir" ]; then
        if [ "$target" = app ]; then hydrate_offline_assets "$repo_dir" "$abis"; fi
        update_sdk_dir "$repo_dir" "$android_home"
    fi
    cmd_status "$@"
}

host_abi() {
    case "$1" in
        aarch64|arm64) echo arm64-v8a ;;
        armv7*|armv8l) echo armeabi-v7a ;;
        x86_64|amd64) echo x86_64 ;;
        i?86|x86) echo x86 ;;
        *) echo "未知设备架构 $1" >&2; return 1 ;;
    esac
}

select_apk() {
    node - "$1" "$2" <<'NODE'
const fs = require("node:fs");
const path = require("node:path");
const [dir, abi] = process.argv.slice(2);
const {elements} = JSON.parse(fs.readFileSync(path.join(dir, "output-metadata.json")));
const matches = elements.filter(e => abi === "panel" ? e.filters?.length === 0 : e.filters?.some(f => f.filterType === "ABI" && f.value === abi));
if (matches.length !== 1) throw new Error("无法唯一匹配 APK ABI " + abi);
const file = matches[0].outputFile;
if (file !== path.basename(file) || !file.endsWith(".apk")) throw new Error("APK 文件名无效");
console.log(path.join(dir, file));
NODE
}

cmd_build() {
    local repo_arg=""
    local skip_tests="false" fast="false" started=$SECONDS
    local variant="release"
    local abis="" target_abi="" target="app"
    while [ $# -gt 0 ]; do
        case "$1" in
            --repo) repo_arg="${2:-}"; shift 2 ;;
            --skip-tests) skip_tests="true"; shift ;;
            --fast) fast="true"; shift ;;
            --variant) variant="${2:-release}"; shift 2 ;;
            --target) target="${2:?}"; shift 2 ;;
            --abi) target_abi="${2:?}"; shift 2 ;;
            --abis) abis="${2:?}"; shift 2 ;;
            *) shift ;;
        esac
    done

    case "$target" in app|panel) ;; *) echo "构建目标无效" >&2; return 1 ;; esac
    case "$variant" in
        debug) ;;
        release) [ "$fast" = false ] || { echo "ERROR: 快速构建仅适用于 Debug" >&2; return 1; } ;;
        *) echo "ERROR: 未知构建类型 $variant" >&2; return 1 ;;
    esac
    local arch java_home android_home aapt2_bin repo_dir
    arch="$(detect_arch)"
    java_home="$(detect_java_home || true)"
    android_home="$(detect_android_home)"
    aapt2_bin="$(detect_aapt2 "$android_home" || true)"
    repo_dir="$(detect_repo_dir "$repo_arg" || true)"

    [ -n "$java_home" ] || { echo "ERROR: 未找到 JDK 17+，请先运行 self-build-apk.sh bootstrap 或在工具链中心安装 Java 17+" >&2; exit 1; }
    [ -f "$android_home/platforms/android-36/android.jar" ] || { echo "ERROR: 未找到 Android SDK platforms/android-36 · $android_home" >&2; exit 1; }
    [ -n "$repo_dir" ] || { echo "ERROR: 未找到 PurrCat 源码仓库，请传入 --repo <path>" >&2; exit 1; }
    local release_signing=""
    local debug_signing=""
    if [ "$variant" = "release" ]; then
        for cand_sig in "${GALIAIS_RELEASE_SIGNING_PROPERTIES:-}" "$repo_dir/release-signing.properties" "$HOME_DIR/.galiais/release-signing.properties" "$SIGNING_PROPERTIES"; do
            if [ -n "$cand_sig" ] && [ -r "$cand_sig" ]; then
                release_signing="$cand_sig"
                break
            fi
        done
        [ -n "$release_signing" ] || { echo "ERROR: Release 构建缺少签名配置，请提供 release-signing.properties 或设置 GALIAIS_RELEASE_SIGNING_PROPERTIES" >&2; exit 1; }
    else
        for cand_sig in "$SIGNING_PROPERTIES" "$HOME_DIR/.galiais/release-signing.properties" "$repo_dir/release-signing.properties" "$HOME_DIR/.galiais/self-build-signing.properties"; do
            if [ -n "$cand_sig" ] && [ -r "$cand_sig" ]; then
                debug_signing="$cand_sig"
                break
            fi
        done
        [ -n "$debug_signing" ] || { echo "ERROR: 请先配置已安装版本的原签名密钥" >&2; exit 1; }
    fi
    if [ "$arch" = "aarch64" ] && [ -z "$aapt2_bin" ]; then
        echo "ERROR: ARM64 环境缺少原生 aapt2，请安装 apt-get install -y aapt2 或设置 GALIAIS_AAPT2_BIN" >&2
        exit 1
    fi

    if [ -z "$target_abi" ]; then
        case "$abis" in ""|*,*) target_abi="$(host_abi "$arch")" ;; *) target_abi="$abis" ;; esac
    fi
    abis="${abis:-$target_abi}"
    if [ "$target" = panel ]; then
        target_abi=panel
    else
        local missing_compilers
        missing_compilers="$(missing_guard_compilers "$repo_dir" "$target" "$abis")"
        if [ -n "$missing_compilers" ]; then
            echo "缺少插件隔离组件编译器 $missing_compilers，请初始化构建工具链" >&2
            return 1
        fi
        hydrate_offline_assets "$repo_dir" "$abis"
    fi
    update_sdk_dir "$repo_dir" "$android_home"

    export JAVA_HOME="$java_home"
    export ANDROID_HOME="$android_home"
    export ANDROID_SDK_ROOT="$android_home"
    export PATH="$JAVA_HOME/bin:/opt/galiais-codex/usr/lib/chatgpt/resources:$PATH"

    local heap_mb="${GALIAIS_GRADLE_HEAP_MB:-4096}"
    case "$heap_mb" in
        ''|*[!0-9]*) heap_mb=4096 ;;
    esac
    if [ "$heap_mb" -lt 1536 ]; then heap_mb=1536; fi
    if [ "$heap_mb" -gt 8192 ]; then heap_mb=8192; fi

    local cpu_cores workers
    cpu_cores="$(nproc 2>/dev/null || echo 4)"
    case "$cpu_cores" in ''|*[!0-9]*) cpu_cores=4 ;; esac
    workers=3
    if [ "$cpu_cores" -ge 6 ]; then workers=4; fi
    if [ "$cpu_cores" -le 2 ]; then workers=2; fi

    local gradle_args=(
        "--max-workers=$workers"
        "--build-cache"
        "-Pkotlin.compiler.execution.strategy=in-process"
        "-PgaliaisAbis=$abis"
        "-Dorg.gradle.jvmargs=-Xmx${heap_mb}m -Dfile.encoding=UTF-8"
    )
    if [ "$fast" = true ]; then
        gradle_args+=("-PgaliaisR8=false" "-PgaliaisAot=true")
    fi
    local passwd_home=""
    passwd_home="$(getent passwd "$(id -u)" 2>/dev/null | cut -d: -f6 || true)"
    local default_release_signing="$HOME_DIR/.galiais/release-signing.properties"
    local unset_env=()
    if [ -n "$debug_signing" ]; then
        if [ -n "$passwd_home" ] && [ "$HOME_DIR" = "$passwd_home" ] && [ "$debug_signing" = "$default_release_signing" ] && [ ! -f "$repo_dir/release-signing.properties" ] && [ ! -f "$repo_dir/signing.properties" ]; then
            # build.gradle.kts 默认自动发现 ~/.galiais/release-signing.properties；避免附加多余属性导致 Configuration Cache 失效。
            unset_env+=(-u GALIAIS_SIGNING_PROPERTIES)
        else
            gradle_args+=("-PgaliaisSigningProperties=$debug_signing")
        fi
    fi
    if [ "$variant" = "release" ] && [ -n "$release_signing" ]; then
        if [ -n "$passwd_home" ] && [ "$HOME_DIR" = "$passwd_home" ] && [ "$release_signing" = "$default_release_signing" ] && [ ! -f "$repo_dir/release-signing.properties" ]; then
            unset_env+=(-u GALIAIS_RELEASE_SIGNING_PROPERTIES)
        elif [ "$release_signing" = "$repo_dir/release-signing.properties" ]; then
            unset_env+=(-u GALIAIS_RELEASE_SIGNING_PROPERTIES)
        else
            gradle_args+=("-PgaliaisReleaseSigningProperties=$release_signing")
        fi
    fi
    if [ "${GALIAIS_GRADLE_NO_DAEMON:-0}" = "1" ] || [ "${GALIAIS_KEEP_GRADLE_DAEMON:-1}" = "0" ]; then
        gradle_args+=("--no-daemon")
    else
        # 复用当前工具链的守护进程，空闲五分钟后由 Gradle 回收。
        gradle_args+=("--daemon" "-Dorg.gradle.daemon.idletimeout=300000")
    fi
    if [ -n "$aapt2_bin" ]; then
        gradle_args+=("-Pandroid.aapt2FromMavenOverride=$aapt2_bin")
    fi
    if [ -n "${GALIAIS_EXTRA_GRADLE_ARGS:-}" ]; then
        local tok
        set -f
        for tok in $GALIAIS_EXTRA_GRADLE_ARGS; do
            if [[ "$tok" =~ ^-(I|-init-script(=.*)?)$ ]]; then
                set +f
                echo "ERROR: 安全拦截：禁止通过附加参数注入 Gradle init-script" >&2
                exit 1
            fi
            if [[ "$tok" =~ ^-[A-Za-z0-9._:=/-]+$ ]]; then
                gradle_args+=("$tok")
            else
                set +f
                echo "ERROR: 不允许的附加 Gradle 参数：$tok" >&2
                exit 1
            fi
        done
        set +f
    fi

    local tasks=()
    if [ "$skip_tests" != "true" ]; then
        if [ "$variant" = release ]; then
            gradle_args+=("-Pandroid.onlyEnableUnitTestForTheTestedBuildType=false")
            tasks+=(":app:testReleaseUnitTest")
        else
            tasks+=(":app:testDebugUnitTest")
        fi
    fi
    if [ "$target" = panel ]; then
        tasks+=(":panel:assemble${variant^}")
    elif [ "$variant" = "release" ]; then
        tasks+=(":app:assembleRelease")
    else
        tasks+=(":app:assembleDebug")
    fi

    echo "[self-build] repo=$repo_dir arch=$arch abis=$abis heap=${heap_mb}m workers=$workers tasks=${tasks[*]}"
    # Kotlin 使用同一个 Gradle 进程。取消时只通知本次构建的客户端。
    if [ "${#unset_env[@]}" -gt 0 ]; then
        (cd "$repo_dir" && exec env "${unset_env[@]}" bash ./gradlew "${tasks[@]}" "${gradle_args[@]}") &
    else
        (cd "$repo_dir" && exec bash ./gradlew "${tasks[@]}" "${gradle_args[@]}") &
    fi
    local client=$!
    trap 'kill -TERM "$client" 2>/dev/null || true; wait "$client" 2>/dev/null || true; exit 130' INT TERM
    wait "$client"
    trap - INT TERM

    local apk_dir="$repo_dir/$target/build/outputs/apk/$variant"
    local out_apk
    out_apk="$(select_apk "$apk_dir" "$target_abi")" || exit 1
    [ -f "$out_apk" ] || { echo "ERROR: 编译完成但未找到产物 APK：$out_apk" >&2; exit 1; }
    local size sha
    size="$(stat -c %s "$out_apk" 2>/dev/null || wc -c < "$out_apk")"
    [ "${size:-0}" -gt 1024 ] || { echo "ERROR: APK 大小异常 · ${size:-0} B · $out_apk" >&2; exit 1; }
    sha="$(sha256sum "$out_apk" | awk '{print $1}')"
    printf 'GALIAIS_SELF_BUILD_RESULT:{"ok":true,"apkPath":"%s","size":%s,"sha256":"%s","variant":"%s","abis":"%s","elapsedSeconds":%s}\n' \
        "$(json_escape "$out_apk")" "$size" "$sha" "$variant" "$abis" "$((SECONDS - started))"
}

cmd_apply() {
    local apk=""
    local target="app"
    local confirmed="false"
    while [ $# -gt 0 ]; do
        case "$1" in
            --yes) confirmed="true"; shift ;;
            --target) target="${2:?}"; shift 2 ;;
            *) [ -z "$apk" ] && apk="$1"; shift ;;
        esac
    done
    case "$target" in
        app|panel) ;;
        *) echo "ERROR: 无效目标：$target（支持 app 或 panel）" >&2; exit 1 ;;
    esac
    [ "$confirmed" = "true" ] || { echo "ERROR: 安全护栏：安装并重启 App 必须显式传入 --yes" >&2; exit 1; }
    [ -n "$apk" ] && [ -f "$apk" ] || { echo "ERROR: 无效 APK 路径：$apk" >&2; exit 1; }

    node "$SCRIPT_DIR/galiais-cli.mjs" self-build apply --target "$target" --apk "$apk" --confirm
}

cmd_rollback() {
    local confirmed="false"
    while [ $# -gt 0 ]; do
        case "$1" in
            --yes) confirmed="true"; shift ;;
            *) shift ;;
        esac
    done
    [ "$confirmed" = "true" ] || { echo "ERROR: 安全护栏：回滚并重启 App 必须显式传入 --yes" >&2; exit 1; }

    node "$SCRIPT_DIR/galiais-cli.mjs" self-build rollback
}

sub="${1:-status}"
shift || true
case "$sub" in
    status) cmd_status "$@" ;;
    init-signing) cmd_init_signing "$@" ;;
    bootstrap) cmd_bootstrap "$@" ;;
    build) cmd_build "$@" ;;
    apply) cmd_apply "$@" ;;
    rollback) cmd_rollback "$@" ;;
    *)
        echo "Usage: $0 {status [repo] [--target app|panel] [--abis list] | init-signing [--keystore path] | bootstrap [repo] [--target app|panel] [--abis list] | build [--target app|panel] [--repo dir] [--fast] [--skip-tests] [--variant debug|release] [--abis list] | apply <apk> [--target app|panel] --yes | rollback --yes}" >&2
        exit 1
        ;;
esac
