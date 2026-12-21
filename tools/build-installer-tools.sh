#!/bin/bash
set -euo pipefail

project=$(cd "$(dirname "$0")/.." && pwd)
architectures=("${@:-arm64 amd64}")
if [[ $# == 0 ]]; then architectures=(arm64 amd64); fi
work_dirs=()
cleanup_work() {
    for d in "${work_dirs[@]:-}"; do
        [[ -n "$d" && -d "$d" ]] && rm -rf "$d"
    done
}
trap cleanup_work EXIT
for architecture in "${architectures[@]}"; do
    case "$architecture" in
        arm64) abi=arm64-v8a; triplet=aarch64-linux-gnu ;;
        amd64) abi=x86_64; triplet=x86_64-linux-gnu ;;
        *) echo "Unsupported architecture: $architecture" >&2; exit 2 ;;
    esac
    work=$(mktemp -d "${TMPDIR:-/tmp}/purrcat-installer-tools-$architecture.XXXXXX")
    work_dirs+=("$work")
    mkdir -p "$work/state/lists/partial" "$work/cache/archives/partial" "$work/log" "$work/payload" "$work/sourceparts"
    base_archive="${GALIAIS_BASE_ROOTFS_OVERRIDE:-$project/downloads/offline/$abi/libpayload_rootfs.so}"
    tar -xOf "$base_archive" ./var/lib/dpkg/status > "$work/status" 2>/dev/null || tar -xOf "$base_archive" var/lib/dpkg/status > "$work/status"
    # 使用目标根系统的包状态及签名源，只下载依赖，不修改构建主机的系统包。
    apt_options=(
        -o "APT::Architecture=$architecture"
        -o "APT::Architectures::=$architecture"
        -o "Dir::Etc::sourcelist=$project/tools/installer-tools.sources"
        -o "Dir::Etc::sourceparts=$work/sourceparts"
        -o "Dir::State=$work/state"
        -o "Dir::State::status=$work/status"
        -o "Dir::Cache=$work/cache"
        -o "Dir::Log=$work/log"
        -o 'Acquire::Languages=none'
        -o 'Acquire::Retries=2'
        -o 'Acquire::https::Timeout=30'
    )
    APT_CONFIG="$project/tools/installer-tools.conf" apt-get "${apt_options[@]}" update
    packages_to_install=(curl libcurl4t64 bzip2 libbz2-1.0 xz-utils liblzma5 unzip libicu74 libatomic1)
    if [[ -f "$project/runtime/components.json" ]]; then
        package_specs=$(node -e '
            const {packages} = require(process.argv[1]).buildComponents[process.argv[2]]["libpayload_tools.so"];
            for (const [name, version] of Object.entries(packages)) {
                if (!/^[a-z0-9][a-z0-9+.-]*$/.test(name) || !/^[0-9][A-Za-z0-9.+:~-]*$/.test(version)) throw Error("Invalid package: " + name);
                console.log(name + "=" + version);
            }
        ' "$project/runtime/components.json" "$abi")
        mapfile -t packages_to_install <<< "$package_specs"
    fi
    APT_CONFIG="$project/tools/installer-tools.conf" apt-get "${apt_options[@]}" --download-only --no-install-recommends --reinstall --assume-yes install "${packages_to_install[@]}"
    packages=("$work/cache/archives/"*.deb)
    test -f "${packages[0]}"
    for package in "${packages[@]}"; do
        package_arch=$(dpkg-deb -f "$package" Architecture)
        test "$package_arch" = "$architecture" || test "$package_arch" = all
        dpkg-deb -x "$package" "$work/payload"
        dpkg-deb -W --showformat='${Package}\t${Version}\t${Architecture}\n' "$package" >> "$work/payload/packages.tsv"
    done
    test -x "$work/payload/usr/bin/curl"
    test -x "$work/payload/usr/bin/xz"
    test -x "$work/payload/usr/bin/unzip"
    mkdir -p "$work/payload/node-libs"
    cp -L "$work/payload/usr/lib/$triplet/libatomic.so.1" "$work/payload/node-libs/libatomic.so.1"
    test -x "$work/payload/bin/bzip2" || test -x "$work/payload/usr/bin/bzip2"
    if test -x "$work/payload/bin/bzip2"; then
        mkdir -p "$work/payload/usr/bin"
        cp "$work/payload/bin/bzip2" "$work/payload/usr/bin/bzip2"
    fi
    (
        cd "$work/payload"
        find . -type f ! -name files.sha256 -print0 | sort -z | xargs -0 sha256sum > files.sha256
        tar --sort=name --mtime=@0 --owner=0 --group=0 --numeric-owner -czf "$work/libpayload_tools.so" .
    )
    # Replace any development symlink without overwriting the running app payload.
    cp "$work/libpayload_tools.so" "$project/downloads/offline/$abi/libpayload_tools.so.next"
    mv -f "$project/downloads/offline/$abi/libpayload_tools.so.next" "$project/downloads/offline/$abi/libpayload_tools.so"
    sha256sum "$project/downloads/offline/$abi/libpayload_tools.so"
    cat "$work/payload/packages.tsv"
done
