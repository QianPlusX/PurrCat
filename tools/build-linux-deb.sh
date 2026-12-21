#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
ARCH_MODE="all"
VERSION="2.2.1"
OUT_DIR="${ROOT}/dist"

while [[ $# -gt 0 ]]; do
  case "$1" in
    --arch)
      ARCH_MODE="${2:?missing arch value}"
      shift 2
      ;;
    --version)
      VERSION="${2:?missing version value}"
      shift 2
      ;;
    --out)
      OUT_DIR="${2:?missing out dir}"
      shift 2
      ;;
    -h|--help)
      cat <<'EOF'
Usage: tools/build-linux-deb.sh [--arch amd64|arm64|all] [--version 2.2.1] [--out dist]

Builds deterministic Debian .deb packages for PurrCat Desktop Agent (Sol Linux S0/S1).
EOF
      exit 0
      ;;
    *)
      echo "Unknown option: $1" >&2
      exit 2
      ;;
  esac
done

GO_BIN="${GO_BIN:-}"
if [[ -z "${GO_BIN}" ]]; then
  if command -v go >/dev/null 2>&1; then
    GO_BIN="$(command -v go)"
  elif [[ -x "/home/agent/.galiais/toolchains/go/versions/1.26.8/bin/go" ]]; then
    GO_BIN="/home/agent/.galiais/toolchains/go/versions/1.26.8/bin/go"
  else
    GO_BIN="$(ls -1 /home/agent/.galiais/toolchains/go/versions/*/bin/go 2>/dev/null | sort -V | tail -n 1 || true)"
  fi
fi
if [[ -z "${GO_BIN}" || ! -x "${GO_BIN}" ]]; then
  echo "Error: Go toolchain not found (set GO_BIN or add go to PATH)." >&2
  exit 1
fi
for tool in dpkg-deb gzip sha256sum python3; do
  if ! command -v "${tool}" >/dev/null 2>&1; then
    echo "Error: required packaging tool '${tool}' not found." >&2
    exit 1
  fi
done

echo "[deb] Verifying Sol atomic design tokens & codegen..."
python3 "${ROOT}/tools/sol-tokens.py" --check

mkdir -p "${OUT_DIR}"

case "${ARCH_MODE}" in
  amd64|arm64) ARCHES=("${ARCH_MODE}") ;;
  all) ARCHES=("amd64" "arm64") ;;
  *)
    echo "Error: unsupported --arch '${ARCH_MODE}' (use amd64, arm64, or all)." >&2
    exit 2
    ;;
esac

BRAND_PNG="${ROOT}/app/src/main/res/drawable-nodpi/ic_galiais_brand.png"
WORK_ROOT="$(mktemp -d)"
trap 'rm -rf "${WORK_ROOT}"' EXIT

build_arch_deb() {
  local arch="$1"
  local pkg_dir="${WORK_ROOT}/purrcat-desktop_${VERSION}_${arch}"
  local deb_file="${OUT_DIR}/purrcat-desktop_${VERSION}_${arch}.deb"

  echo "[deb] Building linux/${arch} binary..."
  mkdir -p \
    "${pkg_dir}/DEBIAN" \
    "${pkg_dir}/usr/bin" \
    "${pkg_dir}/usr/share/applications" \
    "${pkg_dir}/usr/share/icons/hicolor/scalable/apps" \
    "${pkg_dir}/usr/share/icons/hicolor/256x256/apps" \
    "${pkg_dir}/usr/lib/systemd/user" \
    "${pkg_dir}/usr/share/man/man1" \
    "${pkg_dir}/usr/share/metainfo" \
    "${pkg_dir}/usr/share/doc/purrcat-desktop"

  (
    cd "${ROOT}/pc-agent-native"
    CGO_ENABLED=0 GOOS=linux GOARCH="${arch}" \
      "${GO_BIN}" build -trimpath -ldflags="-s -w" \
      -o "${pkg_dir}/usr/bin/purrcat-desktop" .
  )
  chmod 0755 "${pkg_dir}/usr/bin/purrcat-desktop"
  ln -s "purrcat-desktop" "${pkg_dir}/usr/bin/galiais-desktop"

  cat > "${pkg_dir}/usr/share/icons/hicolor/scalable/apps/purrcat-desktop.svg" <<'SVG'
<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 128 128">
  <rect width="128" height="128" rx="30" fill="#B87333"/>
  <path d="M28 54L34 26L54 42C60 39 68 39 74 42L94 26L100 54C104 62 106 70 104 80C100 96 84 106 64 106C44 106 28 96 24 80C22 70 24 62 28 54Z" fill="#FFF8F0"/>
  <circle cx="48" cy="68" r="6" fill="#231D1A"/>
  <circle cx="80" cy="68" r="6" fill="#231D1A"/>
  <path d="M56 80Q64 87 72 80" fill="none" stroke="#B87333" stroke-width="5" stroke-linecap="round"/>
  <path d="M35 88Q64 98 93 88" fill="none" stroke="#E0A458" stroke-width="4" stroke-linecap="round" opacity="0.65"/>
</svg>
SVG
  chmod 0644 "${pkg_dir}/usr/share/icons/hicolor/scalable/apps/purrcat-desktop.svg"

  if [[ -f "${BRAND_PNG}" ]]; then
    cp "${BRAND_PNG}" "${pkg_dir}/usr/share/icons/hicolor/256x256/apps/purrcat-desktop.png"
    chmod 0644 "${pkg_dir}/usr/share/icons/hicolor/256x256/apps/purrcat-desktop.png"
  fi

  cat > "${pkg_dir}/usr/share/applications/purrcat-desktop.desktop" <<'DESKTOP'
[Desktop Entry]
Type=Application
Version=1.0
Name=PurrCat Desktop Agent
Name[zh_CN]=PurrCat 电脑代理
GenericName=Desktop Control & Agent Bridge
GenericName[zh_CN]=电脑操控与桌面 Agent 桥接代理
Comment=Sol Atomic Desktop Agent for PurrCat Computer Use, USB Auto-Pair, and Codex/Claude/Antigravity Bridge
Comment[zh_CN]=基于 Sol 原子组件库的 PurrCat 电脑操控、USB 自动配对与桌面 Agent 直连桥接代理
Exec=/usr/bin/purrcat-desktop --open-or-start
Icon=purrcat-desktop
Terminal=false
Categories=Utility;System;Network;
Keywords=PurrCat;Galiais;Codex;Claude;Antigravity;ComputerUse;ADB;
StartupNotify=false
Actions=open-console;start-tray;

[Desktop Action open-console]
Name=Open Sol Console
Name[zh_CN]=打开 Sol 控制台
Exec=/usr/bin/purrcat-desktop --open-or-start

[Desktop Action start-tray]
Name=Start Background Tray
Name[zh_CN]=后台托盘模式启动
Exec=/usr/bin/purrcat-desktop --tray
DESKTOP
  chmod 0644 "${pkg_dir}/usr/share/applications/purrcat-desktop.desktop"

  cat > "${pkg_dir}/usr/lib/systemd/user/purrcat-desktop.service" <<'UNIT'
[Unit]
Description=PurrCat Desktop Agent (Sol Linux S0/S1)
After=graphical-session.target network-online.target
PartOf=graphical-session.target

[Service]
Type=simple
ExecStart=/usr/bin/purrcat-desktop --tray
Restart=on-failure
RestartSec=3

[Install]
WantedBy=graphical-session.target
UNIT
  chmod 0644 "${pkg_dir}/usr/lib/systemd/user/purrcat-desktop.service"

  cat > "${pkg_dir}/usr/share/metainfo/com.purrcat.desktop.metainfo.xml" <<META
<?xml version="1.0" encoding="UTF-8"?>
<component type="desktop-application">
  <id>com.purrcat.desktop</id>
  <metadata_license>MIT</metadata_license>
  <project_license>MIT</project_license>
  <name>PurrCat Desktop Agent</name>
  <name xml:lang="zh-CN">PurrCat 电脑代理</name>
  <summary>Sol Atomic Linux Desktop Companion for PurrCat</summary>
  <summary xml:lang="zh-CN">基于 Sol 原子组件库的 PurrCat 电脑操控、USB 自动配对与桌面 Agent 桥接代理</summary>
  <description>
    <p>Pure-Go Linux desktop agent for PurrCat featuring a live Sol Atomic local web console, USB ADB direct auto-pairing, Codex/Claude/Antigravity bridge discovery, and GTK 3 system tray integration.</p>
  </description>
  <launchable type="desktop-id">purrcat-desktop.desktop</launchable>
  <releases>
    <release version="${VERSION}" date="2026-12-16"/>
  </releases>
</component>
META
  chmod 0644 "${pkg_dir}/usr/share/metainfo/com.purrcat.desktop.metainfo.xml"

  cat <<'MAN' | gzip -9 -n > "${pkg_dir}/usr/share/man/man1/purrcat-desktop.1.gz"
.TH PURRCAT-DESKTOP 1 "2026-12" "PurrCat 2.2.1" "User Commands"
.SH NAME
purrcat-desktop \- Sol Atomic Linux Desktop Agent for PurrCat
.SH SYNOPSIS
.B purrcat-desktop
[\fIOPTIONS\fR]
.SH DESCRIPTION
.B purrcat-desktop
(also linked as \fBgaliais-desktop\fR) provides secure HMAC-SHA256 Computer Use,
USB ADB loopback auto-pairing, a live Sol Atomic local web console, GTK 3 /
AyatanaAppIndicator3 tray integration, Linux S0/S1 environment self-diagnostics,
and one-click Codex WebSocket direct bridge + SSH quick-connect discovery for
PurrCat mobile clients.
.SH OPTIONS
.TP
.B \-\-open\-or\-start
Open the running instance's Sol Console, or start the agent in tray mode and open the console.
.TP
.B \-\-tray
Start with GTK 3 / AyatanaAppIndicator3 system tray integration when a desktop display is active.
.TP
.B \-\-port \fIPORT\fR
Listen port (default 29840).
.TP
.B \-\-permission \fILEVEL\fR
Permission tier: \fBobserve\fR, \fBoperate\fR (default), or \fBadmin\fR.
.TP
.B \-\-install\-service / \-\-uninstall\-service
Install or remove systemd user service and XDG autostart desktop entry.
.TP
.B \-\-status / \-\-stop
Inspect background daemon status or stop a running background instance.
.TP
.B \-\-no\-usb\-autopair
Disable automatic pairing token delivery over USB loopback (adb reverse).
.TP
.B \-\-version
Print version information and exit.
.SH SYSTEMD USER SERVICE
Enable background startup at graphical login:
.PP
.RS
systemctl --user enable --now purrcat-desktop.service
.RE
MAN
  chmod 0644 "${pkg_dir}/usr/share/man/man1/purrcat-desktop.1.gz"

  cat > "${pkg_dir}/usr/share/doc/purrcat-desktop/copyright" <<'COPY'
Format: https://www.debian.org/doc/packaging-manuals/copyright-format/1.0/
Upstream-Name: purrcat-desktop
Source: https://github.com/galiais/PurrCat

Files: *
Copyright: 2025-2026 PurrCat Contributors
License: MIT
 Permission is hereby granted, free of charge, to any person obtaining a copy
 of this software and associated documentation files (the "Software"), to deal
 in the Software without restriction, including without limitation the rights
 to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 copies of the Software, and to permit persons to whom the Software is
 furnished to do so, subject to the following conditions:
 .
 The above copyright notice and this permission notice shall be included in all
 copies or substantial portions of the Software.
 .
 THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT.
COPY
  chmod 0644 "${pkg_dir}/usr/share/doc/purrcat-desktop/copyright"

  cat > "${pkg_dir}/usr/share/doc/purrcat-desktop/README.md" <<'DOC'
# PurrCat Desktop Agent (Linux · Sol Atomic Edition)

- Launch GUI console (or reuse running instance):
  `purrcat-desktop --open-or-start`
- Enable background startup via systemd user unit:
  `systemctl --user enable --now purrcat-desktop.service`
- Compatibility command alias:
  `galiais-desktop` (symlink to `/usr/bin/purrcat-desktop`)
DOC
  chmod 0644 "${pkg_dir}/usr/share/doc/purrcat-desktop/README.md"

  local installed_kb
  installed_kb="$(du -sk "${pkg_dir}/usr" | awk '{print $1}')"

  cat > "${pkg_dir}/DEBIAN/control" <<CONTROL
Package: purrcat-desktop
Version: ${VERSION}
Section: utils
Priority: optional
Architecture: ${arch}
Installed-Size: ${installed_kb}
Maintainer: PurrCat Team <maintainers@purrcat.local>
Homepage: https://github.com/galiais/PurrCat
Provides: galiais-desktop, solbraid-desktop
Replaces: galiais-desktop, solbraid-desktop, galiais-pc-agent
Conflicts: galiais-desktop, solbraid-desktop, galiais-pc-agent
Recommends: adb, xclip | wl-clipboard, scrot | grim, xdotool | ydotool, libnotify-bin, python3-gi, gir1.2-ayatanaappindicator3-0.1 | gir1.2-appindicator3-0.1, python3-pyatspi
Suggests: wmctrl, openssh-server, gnome-screenshot | spectacle, wtype
Description: PurrCat Sol Atomic Linux Desktop Agent
 Pure-Go Linux desktop companion for PurrCat mobile AI workspace.
 Features Sol Atomic Web Console (loopback HTTP, zero cert prompts) with
 live QR pairing, USB ADB direct auto-pairing, one-click Codex WebSocket
 direct bridge and SSH discovery for Codex / Claude Code / Antigravity,
 X11/Wayland Computer Use with AT-SPI password-field protection, and
 GTK 3 / AyatanaAppIndicator3 tray. Automatically replaces legacy
 solbraid-desktop and galiais-desktop packages.
CONTROL
  chmod 0644 "${pkg_dir}/DEBIAN/control"

  cat > "${pkg_dir}/DEBIAN/preinst" <<'PREINST'
#!/bin/sh
set -e
if [ "$1" = "install" ] || [ "$1" = "upgrade" ]; then
  # Remember if a legacy global autostart symlink was active before solbraid-desktop.postrm removes it.
  if [ -L /etc/systemd/user/default.target.wants/solbraid-desktop.service ] || \
     [ -L /etc/systemd/user/graphical-session.target.wants/solbraid-desktop.service ] || \
     [ -L /etc/systemd/user/default.target.wants/galiais-desktop.service ]; then
    touch /run/purrcat-migrate-autostart 2>/dev/null || true
  fi
fi
exit 0
PREINST
  chmod 0755 "${pkg_dir}/DEBIAN/preinst"
  sh -n "${pkg_dir}/DEBIAN/preinst"

  cat > "${pkg_dir}/DEBIAN/postinst" <<'POSTINST'
#!/bin/sh
set -e
if [ "$1" = "configure" ]; then
  # Remove any lingering root-level legacy systemd enable symlinks.
  rm -f \
    /etc/systemd/user/default.target.wants/solbraid-desktop.service \
    /etc/systemd/user/graphical-session.target.wants/solbraid-desktop.service \
    /etc/systemd/user/default.target.wants/galiais-desktop.service \
    /etc/systemd/user/graphical-session.target.wants/galiais-desktop.service \
    /etc/systemd/user/default.target.wants/galiais-pc-agent.service \
    /etc/systemd/user/graphical-session.target.wants/galiais-pc-agent.service \
    2>/dev/null || true

  MIGRATE_AUTOSTART=0
  if [ -f /run/purrcat-migrate-autostart ]; then
    MIGRATE_AUTOSTART=1
    rm -f /run/purrcat-migrate-autostart 2>/dev/null || true
  fi

  if command -v update-desktop-database >/dev/null 2>&1; then
    update-desktop-database -q /usr/share/applications || true
  fi
  if command -v gtk-update-icon-cache >/dev/null 2>&1; then
    gtk-update-icon-cache -q -t -f /usr/share/icons/hicolor || true
  fi

  # Discover desktop user(s): SUDO_USER, PKEXEC_UID, plus active /run/user/<uid>=1000+ sessions.
  USERS=""
  add_user() {
    u="$1"
    [ -n "$u" ] && [ "$u" != "root" ] || return 0
    case " ${USERS} " in
      *" ${u} "*) return 0 ;;
    esac
    USERS="${USERS} ${u}"
  }

  if [ -n "${SUDO_USER:-}" ]; then
    add_user "${SUDO_USER}"
  fi
  if [ -n "${PKEXEC_UID:-}" ]; then
    add_user "$(id -nu "${PKEXEC_UID}" 2>/dev/null || true)"
  fi
  for runtime_dir in /run/user/*; do
    [ -d "${runtime_dir}" ] || continue
    uid="${runtime_dir##*/}"
    case "${uid}" in
      ''|*[!0-9]*) continue ;;
    esac
    [ "${uid}" -ge 1000 ] 2>/dev/null || continue
    [ -S "${runtime_dir}/bus" ] || continue
    add_user "$(getent passwd "${uid}" 2>/dev/null | cut -d: -f1 || true)"
  done

  for TARGET_USER in ${USERS}; do
    TARGET_UID="$(id -u "${TARGET_USER}" 2>/dev/null || true)"
    TARGET_HOME="$(getent passwd "${TARGET_USER}" 2>/dev/null | cut -d: -f6 || true)"
    if [ -n "${TARGET_UID}" ] && [ "${TARGET_UID}" -ge 1000 ] 2>/dev/null && [ -n "${TARGET_HOME}" ] && [ -d "${TARGET_HOME}" ]; then
      echo "PurrCat: 正在为用户 ${TARGET_USER} 自动清理旧版程序与服务，并接管启动新版代理…"
      su -s /bin/sh "${TARGET_USER}" -c "MIGRATE_AUTO='${MIGRATE_AUTOSTART}'; "'
        UID_NUM="$(id -u)"
        export XDG_RUNTIME_DIR="/run/user/${UID_NUM}"
        export DBUS_SESSION_BUS_ADDRESS="unix:path=${XDG_RUNTIME_DIR}/bus"
        export PURRCAT_NO_ERROR_DIALOG=1
        WANT_ENABLE="${MIGRATE_AUTO}"
        if command -v systemctl >/dev/null 2>&1 && [ -S "${XDG_RUNTIME_DIR}/bus" ]; then
          for s in purrcat-desktop.service solbraid-desktop.service galiais-desktop.service galiais-pc-agent.service; do
            if systemctl --user is-enabled --quiet "${s}" >/dev/null 2>&1; then
              WANT_ENABLE=1
            fi
          done
          systemctl --user disable --now galiais-pc-agent.service galiais-desktop.service solbraid-desktop.service >/dev/null 2>&1 || true
          systemctl --user reset-failed galiais-pc-agent.service galiais-desktop.service solbraid-desktop.service >/dev/null 2>&1 || true
          systemctl --user stop purrcat-desktop.service >/dev/null 2>&1 || true
          systemctl --user reset-failed purrcat-desktop.service >/dev/null 2>&1 || true
          ENV_TMP="$(mktemp 2>/dev/null || true)"
          if [ -n "${ENV_TMP}" ]; then
            systemctl --user show-environment >"${ENV_TMP}" 2>/dev/null || true
            while IFS= read -r kv; do
              case "${kv}" in
                DISPLAY=*|WAYLAND_DISPLAY=*|XAUTHORITY=*|XDG_CURRENT_DESKTOP=*|DESKTOP_SESSION=*|XDG_SESSION_TYPE=*)
                  export "${kv}"
                  ;;
              esac
            done <"${ENV_TMP}"
            rm -f "${ENV_TMP}"
          fi
        fi
        # Clean user-level legacy residue and shadowing user systemd unit overrides.
        /usr/bin/purrcat-desktop --cleanup-legacy </dev/null >/dev/null 2>&1 || true
        if command -v systemctl >/dev/null 2>&1 && [ -S "${XDG_RUNTIME_DIR}/bus" ]; then
          systemctl --user daemon-reload >/dev/null 2>&1 || true
          if [ "${WANT_ENABLE}" = "1" ]; then
            systemctl --user enable purrcat-desktop.service >/dev/null 2>&1 || true
          fi
        fi
        if [ -z "${DISPLAY:-}" ] && [ -z "${WAYLAND_DISPLAY:-}" ] && [ -S /tmp/.X11-unix/X0 ]; then
          export DISPLAY=:0
        fi
        if command -v timeout >/dev/null 2>&1; then
          timeout 10 /usr/bin/purrcat-desktop --open-or-start </dev/null >/dev/null 2>&1 || true
        else
          /usr/bin/purrcat-desktop --open-or-start </dev/null >/dev/null 2>&1 || true
        fi
      ' </dev/null >/dev/null 2>&1 || true
    fi
  done

  echo "PurrCat Desktop Agent installed (v2.2.1-sol)."
  echo "  已自动清理旧版 Solbraid/Galiais 软件包与自启残留，并启动新版代理（免证书告警本地控制台）。"
  echo "  手动打开控制台：purrcat-desktop --open-or-start"
  echo "  配置开机自启：  systemctl --user enable purrcat-desktop.service"
fi
exit 0
POSTINST
  chmod 0755 "${pkg_dir}/DEBIAN/postinst"
  sh -n "${pkg_dir}/DEBIAN/postinst"

  cat > "${pkg_dir}/DEBIAN/prerm" <<'PRERM'
#!/bin/sh
set -e
if [ "$1" = "remove" ] || [ "$1" = "purge" ]; then
  for runtime_dir in /run/user/*; do
    [ -d "${runtime_dir}" ] || continue
    uid="${runtime_dir##*/}"
    case "${uid}" in
      ''|*[!0-9]*) continue ;;
    esac
    [ "${uid}" -ge 1000 ] 2>/dev/null || continue
    username="$(getent passwd "${uid}" 2>/dev/null | cut -d: -f1 || true)"
    [ -n "${username}" ] || continue
    su -s /bin/sh "${username}" -c '
      UID_NUM="$(id -u)"
      export XDG_RUNTIME_DIR="/run/user/${UID_NUM}"
      export DBUS_SESSION_BUS_ADDRESS="unix:path=${XDG_RUNTIME_DIR}/bus"
      if command -v systemctl >/dev/null 2>&1 && [ -S "${XDG_RUNTIME_DIR}/bus" ]; then
        systemctl --user stop purrcat-desktop.service >/dev/null 2>&1 || true
        systemctl --user reset-failed purrcat-desktop.service >/dev/null 2>&1 || true
      fi
      if [ -x /usr/bin/purrcat-desktop ]; then
        /usr/bin/purrcat-desktop --stop </dev/null >/dev/null 2>&1 || true
      fi
    ' </dev/null >/dev/null 2>&1 || true
  done
fi
exit 0
PRERM
  chmod 0755 "${pkg_dir}/DEBIAN/prerm"
  sh -n "${pkg_dir}/DEBIAN/prerm"

  cat > "${pkg_dir}/DEBIAN/postrm" <<'POSTRM'
#!/bin/sh
set -e
if [ "$1" = "remove" ] || [ "$1" = "purge" ]; then
  rm -f \
    /etc/systemd/user/default.target.wants/purrcat-desktop.service \
    /etc/systemd/user/graphical-session.target.wants/purrcat-desktop.service \
    2>/dev/null || true
  if command -v update-desktop-database >/dev/null 2>&1; then
    update-desktop-database -q /usr/share/applications || true
  fi
  if command -v gtk-update-icon-cache >/dev/null 2>&1; then
    gtk-update-icon-cache -q -t -f /usr/share/icons/hicolor || true
  fi
fi
exit 0
POSTRM
  chmod 0755 "${pkg_dir}/DEBIAN/postrm"
  sh -n "${pkg_dir}/DEBIAN/postrm"

  dpkg-deb --root-owner-group --build "${pkg_dir}" "${deb_file}" >/dev/null
  (
    cd "${OUT_DIR}"
    sha256sum "$(basename "${deb_file}")" > "$(basename "${deb_file}").sha256"
  )
  echo "[deb] Built ${deb_file} ($(stat -c '%s' "${deb_file}") bytes)"
}

for arch in "${ARCHES[@]}"; do
  build_arch_deb "${arch}"
done

echo "[deb] Done."
