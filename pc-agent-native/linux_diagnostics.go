//go:build linux

package main

import (
	"context"
	"fmt"
	"os"
	"os/exec"
	"strings"
	"sync"
	"time"
)

var (
	diagCacheMu   sync.Mutex
	diagCachedVal PlatformDiagnostics
	diagCachedAt  time.Time
)

func invalidateDiagnosticsCache() {
	diagCacheMu.Lock()
	diagCachedAt = time.Time{}
	diagCacheMu.Unlock()
}

func collectPlatformDiagnosticsCached(force bool) PlatformDiagnostics {
	diagCacheMu.Lock()
	if !force && !diagCachedAt.IsZero() && time.Since(diagCachedAt) < 30*time.Second {
		val := diagCachedVal
		diagCacheMu.Unlock()
		return val
	}
	diagCacheMu.Unlock()

	val := collectPlatformDiagnostics()
	diagCacheMu.Lock()
	diagCachedVal = val
	diagCachedAt = time.Now()
	diagCacheMu.Unlock()
	return val
}

type DiagnosticItem struct {
	ID       string `json:"id"`
	Label    string `json:"label"`
	Category string `json:"category"`
	Status   string `json:"status"` // "ok" | "warn" | "missing"
	Detail   string `json:"detail"`
	Package  string `json:"package,omitempty"`
}

type PlatformDiagnostics struct {
	SessionType    string           `json:"sessionType"`
	DesktopEnv     string           `json:"desktopEnv"`
	Items          []DiagnosticItem `json:"items"`
	InstallCommand string           `json:"installCommand,omitempty"`
}

func probeAtspiReady() (bool, bool) {
	if !hasBin("python3") {
		return false, false
	}
	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
	defer cancel()
	const check = `import pyatspi
d = pyatspi.Registry.getDesktop(0)
print("ok" if d is not None else "no_desktop")`
	out, err := exec.CommandContext(ctx, "python3", "-I", "-c", check).Output()
	if err != nil {
		return false, false
	}
	return true, strings.TrimSpace(string(out)) == "ok"
}

func probeLinuxIndicator() string {
	if !hasBin("python3") {
		return ""
	}
	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
	defer cancel()
	const check = `import gi
gi.require_version("Gtk", "3.0")
for name in ("AyatanaAppIndicator3", "AppIndicator3"):
    try:
        gi.require_version(name, "0.1")
        print(name)
        break
    except Exception:
        pass`
	out, err := exec.CommandContext(ctx, "python3", "-I", "-c", check).Output()
	if err != nil {
		return ""
	}
	return strings.TrimSpace(string(out))
}

func collectPlatformDiagnostics() PlatformDiagnostics {
	isWayland := strings.TrimSpace(os.Getenv("WAYLAND_DISPLAY")) != ""
	isX11 := strings.TrimSpace(os.Getenv("DISPLAY")) != ""
	desktopEnv := strings.TrimSpace(os.Getenv("XDG_CURRENT_DESKTOP"))
	if desktopEnv == "" {
		desktopEnv = strings.TrimSpace(os.Getenv("DESKTOP_SESSION"))
	}
	sessionType := "headless"
	switch {
	case isWayland:
		sessionType = "wayland"
	case isX11:
		sessionType = "x11"
	}

	var items []DiagnosticItem
	missingPkgs := make(map[string]bool)
	addMissing := func(pkg string) {
		if pkg != "" {
			missingPkgs[pkg] = true
		}
	}

	// 1. Display session
	if sessionType == "headless" {
		items = append(items, DiagnosticItem{
			ID: "display", Label: "图形显示会话", Category: "S0 窗口", Status: "warn",
			Detail: "未检测到 DISPLAY / WAYLAND_DISPLAY，仅命令行、文件与 Agent 桥接可用",
		})
	} else {
		detail := strings.ToUpper(sessionType)
		if desktopEnv != "" {
			detail += " · " + desktopEnv
		}
		items = append(items, DiagnosticItem{
			ID: "display", Label: "图形显示会话", Category: "S0 窗口", Status: "ok", Detail: detail,
		})
	}

	// 2. Screen capture
	lowDE := strings.ToLower(desktopEnv)
	isGNOME := strings.Contains(lowDE, "gnome") || strings.Contains(lowDE, "ubuntu")
	isKDE := strings.Contains(lowDE, "kde") || strings.Contains(lowDE, "plasma")
	switch {
	case isWayland && !isGNOME && !isKDE && hasBin("grim"):
		items = append(items, DiagnosticItem{ID: "screenshot", Label: "截屏驱动", Category: "桌面操控", Status: "ok", Detail: "grim (Wayland)"})
	case isWayland && isKDE && hasBin("spectacle"):
		items = append(items, DiagnosticItem{ID: "screenshot", Label: "截屏驱动", Category: "桌面操控", Status: "ok", Detail: "spectacle (KDE Wayland)"})
	case isWayland && isGNOME && hasBin("gnome-screenshot"):
		items = append(items, DiagnosticItem{ID: "screenshot", Label: "截屏驱动", Category: "桌面操控", Status: "ok", Detail: "gnome-screenshot (GNOME Wayland)"})
	case isWayland && isGNOME && hasBin("scrot"):
		items = append(items, DiagnosticItem{ID: "screenshot", Label: "截屏驱动", Category: "桌面操控", Status: "warn", Detail: "GNOME Wayland 下 X11 scrot 仅可截取黑屏或 XWayland 窗口；建议切至 X11 会话，或使用浏览器 CDP / 终端 / Agent 桥接"})
	case isWayland && isGNOME:
		items = append(items, DiagnosticItem{ID: "screenshot", Label: "截屏驱动", Category: "桌面操控", Status: "warn", Detail: "GNOME Wayland 禁用第三方直接截屏（grim 不受 Mutter 支持）；建议切至 X11 会话或安装 gnome-screenshot"})
	case !isWayland && hasBin("scrot"):
		items = append(items, DiagnosticItem{ID: "screenshot", Label: "截屏驱动", Category: "桌面操控", Status: "ok", Detail: "scrot (X11)"})
	case !isWayland && hasBin("import"):
		items = append(items, DiagnosticItem{ID: "screenshot", Label: "截屏驱动", Category: "桌面操控", Status: "ok", Detail: "ImageMagick import"})
	case isWayland && hasBin("grim"):
		items = append(items, DiagnosticItem{ID: "screenshot", Label: "截屏驱动", Category: "桌面操控", Status: "ok", Detail: "grim (Wayland)"})
	default:
		pkg := "scrot"
		if isWayland {
			pkg = "grim"
		}
		addMissing(pkg)
		items = append(items, DiagnosticItem{ID: "screenshot", Label: "截屏驱动", Category: "桌面操控", Status: "missing", Detail: "缺少截屏工具（" + pkg + "）", Package: pkg})
	}

	// 3. Input injection
	switch {
	case isWayland && hasBin("ydotool") && hasBin("wtype"):
		items = append(items, DiagnosticItem{ID: "input", Label: "键鼠控制驱动", Category: "桌面操控", Status: "ok", Detail: "ydotool + wtype (Wayland)"})
	case isWayland && hasBin("ydotool"):
		items = append(items, DiagnosticItem{ID: "input", Label: "键鼠控制驱动", Category: "桌面操控", Status: "ok", Detail: "ydotool (Wayland)"})
	case isWayland && hasBin("wtype"):
		items = append(items, DiagnosticItem{ID: "input", Label: "键鼠控制驱动", Category: "桌面操控", Status: "warn", Detail: "wtype 仅支持键盘，建议安装 ydotool 以支持鼠标", Package: "ydotool"})
		addMissing("ydotool")
	case isWayland && hasBin("xdotool"):
		addMissing("ydotool")
		items = append(items, DiagnosticItem{ID: "input", Label: "键鼠控制驱动", Category: "桌面操控", Status: "warn", Detail: "Wayland 下 xdotool 仅对 XWayland 窗口生效，建议安装 ydotool", Package: "ydotool"})
	case hasBin("xdotool"):
		items = append(items, DiagnosticItem{ID: "input", Label: "键鼠控制驱动", Category: "桌面操控", Status: "ok", Detail: "xdotool (X11)"})
	default:
		pkg := "xdotool"
		if isWayland {
			pkg = "ydotool"
		}
		addMissing(pkg)
		items = append(items, DiagnosticItem{ID: "input", Label: "键鼠控制驱动", Category: "桌面操控", Status: "missing", Detail: "缺少输入注入工具（" + pkg + "）", Package: pkg})
	}

	// 4. Clipboard (S0)
	switch {
	case isWayland && hasBin("wl-copy") && hasBin("wl-paste"):
		items = append(items, DiagnosticItem{ID: "clipboard", Label: "系统剪贴板", Category: "S0 剪贴板", Status: "ok", Detail: "wl-clipboard (Wayland)"})
	case hasBin("xclip"):
		items = append(items, DiagnosticItem{ID: "clipboard", Label: "系统剪贴板", Category: "S0 剪贴板", Status: "ok", Detail: "xclip (X11)"})
	case hasBin("xsel"):
		items = append(items, DiagnosticItem{ID: "clipboard", Label: "系统剪贴板", Category: "S0 剪贴板", Status: "ok", Detail: "xsel (X11)"})
	default:
		pkg := "xclip"
		if isWayland {
			pkg = "wl-clipboard"
		}
		addMissing(pkg)
		items = append(items, DiagnosticItem{ID: "clipboard", Label: "系统剪贴板", Category: "S0 剪贴板", Status: "missing", Detail: "缺少剪贴板工具（" + pkg + "）", Package: pkg})
	}

	// 5. AT-SPI security guard
	if imported, desktopOK := probeAtspiReady(); imported && desktopOK {
		items = append(items, DiagnosticItem{ID: "atspi", Label: "AT-SPI 安全守卫", Category: "安全策略", Status: "ok", Detail: "python3-pyatspi 就绪，可识别密码框与敏感凭据应用"})
	} else if imported {
		items = append(items, DiagnosticItem{ID: "atspi", Label: "AT-SPI 安全守卫", Category: "安全策略", Status: "warn", Detail: "已安装 python3-pyatspi，但当前会话未连接到 AT-SPI 桌面总线"})
	} else {
		addMissing("python3-pyatspi")
		items = append(items, DiagnosticItem{ID: "atspi", Label: "AT-SPI 安全守卫", Category: "安全策略", Status: "missing", Detail: "未安装 python3-pyatspi，桌面安全核实将拦截自动化操控", Package: "python3-pyatspi"})
	}

	// 6. Tray (S1)
	if ind := probeLinuxIndicator(); ind != "" {
		items = append(items, DiagnosticItem{ID: "tray", Label: "系统托盘菜单", Category: "S1 系统集成", Status: "ok", Detail: "GTK 3 + " + ind})
	} else {
		addMissing("python3-gi")
		addMissing("gir1.2-ayatanaappindicator3-0.1")
		items = append(items, DiagnosticItem{ID: "tray", Label: "系统托盘菜单", Category: "S1 系统集成", Status: "warn", Detail: "缺少 GTK 3 / AyatanaAppIndicator3，将回退控制台与终端入口", Package: "python3-gi gir1.2-ayatanaappindicator3-0.1"})
	}

	// 7. Notifications (S1)
	if hasBin("notify-send") {
		items = append(items, DiagnosticItem{ID: "notify", Label: "系统桌面通知", Category: "S1 系统集成", Status: "ok", Detail: "notify-send 就绪"})
	} else {
		addMissing("libnotify-bin")
		items = append(items, DiagnosticItem{ID: "notify", Label: "系统桌面通知", Category: "S1 系统集成", Status: "warn", Detail: "未安装 notify-send，将回退控制台内提示", Package: "libnotify-bin"})
	}

	// 8. ADB USB phone bridge
	if hasBin("adb") {
		items = append(items, DiagnosticItem{ID: "adb", Label: "USB 手机自动识别", Category: "连接通道", Status: "ok", Detail: "adb 就绪，插线自动建立反向隧道并自动填入配对令牌"})
	} else {
		addMissing("adb")
		items = append(items, DiagnosticItem{ID: "adb", Label: "USB 手机自动识别", Category: "连接通道", Status: "warn", Detail: "未安装 adb，仅局域网与中继模式可用", Package: "adb"})
	}

	// 9. Legacy Solbraid / Galiais residue check
	legacy := inspectLegacyArtifacts("")
	if legacy.Clean {
		items = append(items, DiagnosticItem{ID: "legacy", Label: "旧版程序残留检测", Category: "升级卫生", Status: "ok", Detail: "未检测到旧版 Solbraid / Galiais 残留软件包或服务"})
	} else {
		detailParts := []string{}
		if len(legacy.LegacyPackages) > 0 {
			detailParts = append(detailParts, "旧软件包："+strings.Join(legacy.LegacyPackages, ", "))
		}
		if len(legacy.UserItems) > 0 {
			detailParts = append(detailParts, fmt.Sprintf("%d 项用户级残留", len(legacy.UserItems)))
		}
		if len(legacy.SystemItems) > 0 && len(legacy.LegacyPackages) == 0 {
			detailParts = append(detailParts, fmt.Sprintf("%d 项系统级残留", len(legacy.SystemItems)))
		}
		items = append(items, DiagnosticItem{ID: "legacy", Label: "旧版程序残留检测", Category: "升级卫生", Status: "warn", Detail: "发现 " + strings.Join(detailParts, "；") + "，可在「安全与设置」中清理"})
	}

	installCmd := ""
	if len(missingPkgs) > 0 {
		ordered := []string{"grim", "scrot", "ydotool", "xdotool", "wl-clipboard", "xclip", "python3-pyatspi", "python3-gi", "gir1.2-ayatanaappindicator3-0.1", "libnotify-bin", "adb"}
		var pkgs []string
		for _, p := range ordered {
			if missingPkgs[p] {
				pkgs = append(pkgs, p)
			}
		}
		if len(pkgs) > 0 {
			installCmd = "sudo apt update && sudo apt install -y " + strings.Join(pkgs, " ")
		}
	}

	return PlatformDiagnostics{
		SessionType:    sessionType,
		DesktopEnv:     desktopEnv,
		Items:          items,
		InstallCommand: installCmd,
	}
}
