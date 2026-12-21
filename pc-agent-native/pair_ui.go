package main

import (
	"crypto/subtle"
	"encoding/json"
	"fmt"
	"html"
	"io"
	"net"
	"net/http"
	"os"
	"runtime"
	"strings"
)

func isLoopbackRemoteAddr(remoteAddr string) bool {
	host, _, err := net.SplitHostPort(strings.TrimSpace(remoteAddr))
	if err != nil {
		host = strings.TrimSpace(remoteAddr)
	}
	host = strings.Trim(host, "[]")
	if strings.EqualFold(host, "localhost") {
		return true
	}
	ip := net.ParseIP(host)
	return ip != nil && ip.IsLoopback()
}

func isLoopbackHostHeader(hostHeader string) bool {
	h := strings.TrimSpace(hostHeader)
	if h == "" {
		return true
	}
	return isLoopbackRemoteAddr(h)
}

func hasBlockedUsbPairHeaders(h http.Header) bool {
	for _, key := range []string{
		"Origin", "Referer", "Sec-Fetch-Site", "Sec-Fetch-Mode", "Sec-Fetch-Dest",
		"X-Forwarded-For", "Forwarded", "X-Real-IP", "Via",
	} {
		if strings.TrimSpace(h.Get(key)) != "" {
			return true
		}
	}
	return false
}

func sanitizeHostID(hostname string) string {
	id := strings.ToLower(hostname)
	var clean strings.Builder
	for _, r := range id {
		if (r >= 'a' && r <= 'z') || (r >= '0' && r <= '9') || r == '-' {
			clean.WriteRune(r)
		} else {
			clean.WriteRune('-')
		}
	}
	hostID := strings.Trim(clean.String(), "-")
	if hostID == "" {
		return "desktop"
	}
	return hostID
}

func (a *DesktopAgent) surfaceStatus() string {
	if a.stopFileExists() {
		return solPaused + " · 急停保护已开启"
	}
	return solReady
}

func (a *DesktopAgent) localPairUIURL() string {
	if a.uiPort > 0 {
		return fmt.Sprintf("http://127.0.0.1:%d/pair-ui?k=%s", a.uiPort, a.uiSecret)
	}
	cfg := a.configSnapshot()
	scheme := "http"
	if cfg.TLS {
		scheme = "https"
	}
	return fmt.Sprintf("%s://127.0.0.1:%d/pair-ui?k=%s", scheme, cfg.Port, a.uiSecret)
}

// handleUsbHello serves non-secret host metadata strictly over loopback (127.0.0.1 / ::1)
// so a USB-connected PurrCat phone (via adb reverse) can auto-recognize this PC instantly.
func (a *DesktopAgent) handleUsbHello(w http.ResponseWriter, r *http.Request) {
	if !isLoopbackRemoteAddr(r.RemoteAddr) {
		http.Error(w, `{"ok":false,"error":"loopback only"}`, http.StatusForbidden)
		return
	}
	cfg := a.configSnapshot()
	host, _ := os.Hostname()
	nets := collectNetworks()
	lanIP := ""
	mac := ""
	if len(nets) > 0 {
		lanIP = nets[0].Address
		mac = nets[0].MAC
	}
	w.Header().Set("content-type", "application/json; charset=utf-8")
	w.Header().Set("cache-control", "no-store")
	_ = json.NewEncoder(w).Encode(map[string]any{
		"ok":                  true,
		"magic":               "GALIAIS_USB_V1",
		"id":                  sanitizeHostID(host),
		"name":                host,
		"hostname":            host,
		"os":                  runtime.GOOS,
		"arch":                runtime.GOARCH,
		"port":                cfg.Port,
		"lanAddress":          lanIP,
		"mac":                 mac,
		"tls":                 cfg.TLS,
		"tlsFingerprint":      a.tlsFingerprint,
		"pairId":              cfg.PairID,
		"permissionLevel":     cfg.PermissionLevel,
		"emergencyStopActive": a.stopFileExists(),
		"usbAutoPair":         !cfg.DisableUsbAutoPair,
		"installedAgents":     a.agentBridge.InstalledAgentIDs(),
		"codexBridge":         a.agentBridge.CodexState(false),
		"engine":              "native-go",
		"version":             agentVersion,
		"usbDevices":          a.usbDevicesSnapshot(),
	})
}

// handleUsbPairToken provides the pairing token strictly to a USB direct loopback client
// (over adb reverse on 127.0.0.1 / ::1). Non-loopback LAN/remote clients, proxied requests,
// and browser cross-site requests are unconditionally rejected.
func (a *DesktopAgent) handleUsbPairToken(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("content-type", "application/json; charset=utf-8")
	w.Header().Set("cache-control", "no-store")
	if r.Method != http.MethodPost {
		http.Error(w, `{"ok":false,"error":"method not allowed"}`, http.StatusMethodNotAllowed)
		return
	}
	cfg := a.configSnapshot()
	if cfg.DisableUsbAutoPair {
		http.Error(w, `{"ok":false,"error":"usb auto-pair disabled"}`, http.StatusForbidden)
		return
	}
	if !isLoopbackRemoteAddr(r.RemoteAddr) || !isLoopbackHostHeader(r.Host) || hasBlockedUsbPairHeaders(r.Header) {
		http.Error(w, `{"ok":false,"error":"usb loopback only"}`, http.StatusForbidden)
		return
	}
	if strings.TrimSpace(r.Header.Get("X-Galiais-Usb-Pair")) != "1" {
		http.Error(w, `{"ok":false,"error":"missing usb pair header"}`, http.StatusForbidden)
		return
	}
	if a.stopFileExists() {
		http.Error(w, `{"ok":false,"error":"急停文件生效中"}`, http.StatusForbidden)
		return
	}
	if r.Body != nil {
		raw, _ := io.ReadAll(io.LimitReader(r.Body, 4096))
		if trimmed := strings.TrimSpace(string(raw)); trimmed != "" {
			var body struct {
				PairID string `json:"pairId"`
			}
			if err := json.Unmarshal([]byte(trimmed), &body); err != nil {
				http.Error(w, `{"ok":false,"error":"invalid json"}`, http.StatusBadRequest)
				return
			}
			reqPair := strings.TrimSpace(body.PairID)
			if reqPair != "" && cfg.PairID != "" && subtle.ConstantTimeCompare([]byte(reqPair), []byte(cfg.PairID)) != 1 {
				http.Error(w, `{"ok":false,"error":"pairId mismatch"}`, http.StatusForbidden)
				return
			}
		}
	}
	host, _ := os.Hostname()
	nets := collectNetworks()
	lanIP := ""
	mac := ""
	if len(nets) > 0 {
		lanIP = nets[0].Address
		mac = nets[0].MAC
	}
	go a.logAudit(map[string]any{"method": "usb/pair_token", "ok": true})
	_ = json.NewEncoder(w).Encode(map[string]any{
		"ok":              true,
		"magic":           "GALIAIS_USB_PAIR_V1",
		"id":              sanitizeHostID(host),
		"name":            host,
		"hostname":        host,
		"os":              runtime.GOOS,
		"arch":            runtime.GOARCH,
		"port":            cfg.Port,
		"lanAddress":      lanIP,
		"mac":             mac,
		"tls":             cfg.TLS,
		"tlsFingerprint":  a.tlsFingerprint,
		"pairId":          cfg.PairID,
		"permissionLevel": cfg.PermissionLevel,
		"engine":          "native-go",
		"version":         agentVersion,
		"token":           cfg.Token,
	})
}

// handlePairUI renders the Sol Atomic Component Library local desktop console & pairing workbench.
func (a *DesktopAgent) handlePairUI(w http.ResponseWriter, r *http.Request) {
	if !isLoopbackRemoteAddr(r.RemoteAddr) {
		http.Error(w, "Forbidden", http.StatusForbidden)
		return
	}
	if strings.EqualFold(r.Header.Get("Sec-Fetch-Site"), "cross-site") {
		http.Error(w, "Forbidden", http.StatusForbidden)
		return
	}
	key := r.URL.Query().Get("k")
	if a.uiSecret == "" || subtle.ConstantTimeCompare([]byte(key), []byte(a.uiSecret)) != 1 {
		http.Error(w, "请从电脑代理重新打开配对页", http.StatusForbidden)
		return
	}

	cfg := a.configSnapshot()
	host, _ := os.Hostname()
	pairJSON := buildPairingJSON(&cfg, a.tlsFingerprint)
	pairQR := renderQRSVG(pairJSON, "PurrCat 电脑配对二维码")
	usbDevs := a.usbDevicesSnapshot()
	var usbRows strings.Builder
	if len(usbDevs) == 0 {
		usbRows.WriteString(`<div class="sol-empty">暂未检测到 USB 手机。请用数据线连接已开启 USB 调试的手机，系统将自动建立反向通道并自动填入配对令牌。</div>`)
	} else {
		for _, d := range usbDevs {
			label := d.Model
			if label == "" {
				label = d.Serial
			}
			badge := "已连接"
			cls := ""
			if d.GaliaisRunning && d.Reversed {
				badge = "PurrCat 运行中 · USB 直连就绪"
				cls = " ok"
			} else if d.GaliaisInstalled && d.Reversed {
				badge = "已安装 PurrCat · 通道就绪"
				cls = " ok"
			} else if d.Reversed {
				badge = "USB 通道已建立"
				cls = " ok"
			} else if d.State != "" {
				badge = d.State
			}
			usbRows.WriteString(fmt.Sprintf(
				`<div class="sol-list-row"><div class="sol-setting-copy"><span class="sol-setting-title">%s</span><span class="sol-caption sol-mono">%s</span></div><span class="sol-badge%s">%s</span></div>`,
				html.EscapeString(label),
				html.EscapeString(d.Serial),
				cls,
				html.EscapeString(badge),
			))
		}
	}

	paused := a.stopFileExists()
	pillClass := "ok"
	stopBtnClass := "danger"
	stopBtnText := "按住开启急停"
	if paused {
		pillClass = "danger"
		stopBtnClass = "solid"
		stopBtnText = "按住解除急停"
	}
	autostartInstalled := isAutostartInstalled()
	autostartLabel := "未开启"
	if autostartInstalled {
		autostartLabel = "已开启，登录后后台运行"
	}
	stopLabel := a.surfaceStatus()
	permSel := func(level string) string {
		if cfg.PermissionLevel == level {
			return "true"
		}
		return "false"
	}

	w.Header().Set("content-type", "text/html; charset=utf-8")
	w.Header().Set("cache-control", "no-store")
	w.Header().Set("x-frame-options", "DENY")
	w.Header().Set("content-security-policy", "default-src 'self' 'unsafe-inline'; frame-ancestors 'none'")

	page := fmt.Sprintf(`<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="utf-8" />
<meta name="viewport" content="width=device-width,initial-scale=1" />
<meta name="sol-key" content="%s" />
<title>PurrCat 电脑代理 · %s</title>
<style>
%s
%s
</style>
</head>
<body>
<header class="sol-topbar">
  <div class="sol-topbar-inner">
    <div class="sol-brand">
      <span class="sol-brand-mark" aria-hidden="true">
        <svg viewBox="0 0 24 24" width="18" height="18" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M5 9L7 4l4 3h2l4-3 2 5c1 3 0 8-7 10C5 17 4 12 5 9z"/><circle cx="9.5" cy="11.5" r=".9" fill="currentColor"/><circle cx="14.5" cy="11.5" r=".9" fill="currentColor"/></svg>
      </span>
      <div class="sol-setting-copy">
        <span class="sol-setting-title">PurrCat 电脑代理</span>
        <span class="sol-caption">%s · %s (%s/%s)</span>
      </div>
    </div>
    <div class="sol-row">
      <span class="sol-badge %s" id="phasePill" role="status"><span class="sol-dot" aria-hidden="true"></span><span id="phasePillText">%s</span></span>
      <button type="button" class="sol-btn solid" data-copy="token" aria-describedby="tokmsg">复制配对令牌</button>
      <span class="sol-live" aria-live="polite" id="tokmsg"></span>
      <button type="button" class="sol-btn sm" id="btnCmdOpen" aria-label="打开命令面板">命令 <span class="sol-kbd">Ctrl K</span></button>
    </div>
  </div>
</header>

<div class="sol-shell">
  <aside class="sol-nav" role="tablist" aria-label="控制台分区">
    <button type="button" class="sol-nav-btn" role="tab" data-tab="pair" aria-selected="true" tabindex="0"><span>配对与连接</span></button>
    <button type="button" class="sol-nav-btn" role="tab" data-tab="bridge" aria-selected="false" tabindex="-1"><span>桌面 Agent 桥接</span></button>
    <button type="button" class="sol-nav-btn" role="tab" data-tab="control" aria-selected="false" tabindex="-1"><span>安全与设置</span></button>
    <button type="button" class="sol-nav-btn" role="tab" data-tab="diag" aria-selected="false" tabindex="-1"><span>Linux 环境自检</span></button>
    <button type="button" class="sol-nav-btn" role="tab" data-tab="audit" aria-selected="false" tabindex="-1"><span>审计日志</span></button>
  </aside>

  <main class="sol-main">
    <section class="sol-panel" role="tabpanel" data-panel="pair">
      <div class="sol-hero" id="heroCard" data-paused="%t">
        <div class="sol-row">
          <span class="sol-eyebrow">SOL DESKTOP AGENT</span>
          <span class="sol-spacer"></span>
          <button type="button" class="sol-btn sm" id="btnRefreshState">刷新状态</button>
          <button type="button" class="sol-btn %s" id="btnHoldStop">%s</button>
        </div>
        <h1 class="sol-title">%s</h1>
        <div class="sol-grid-2">
          <div class="sol-kv"><div class="sol-kv-k">监听地址</div><div class="sol-kv-v" id="kvAddr">%s</div></div>
          <div class="sol-kv"><div class="sol-kv-k">运行状态</div><div class="sol-kv-v" id="kvState">%s</div></div>
          <div class="sol-kv"><div class="sol-kv-k">权限档位</div><div class="sol-kv-v" id="kvPerm">%s</div></div>
          <div class="sol-kv"><div class="sol-kv-k">开机自启</div><div class="sol-kv-v" id="kvAuto">%s</div></div>
        </div>
        <span class="sol-caption" id="kvBackend">后端：%s</span>
      </div>

      <div class="sol-card">
        <div class="sol-card-head">
          <h2>扫码快速配对</h2>
          <button type="button" class="sol-btn sm danger" id="btnHoldRotate">按住轮换令牌</button>
        </div>
        <div class="sol-grid-pair">
          <div class="sol-qr-box">
            <div id="pairQrSvg">%s</div>
            <span class="sol-caption">用手机 PurrCat「电脑操控 → 扫码」直接导入</span>
          </div>
          <div class="sol-main">
            <div>
              <div class="sol-kv-k">配对令牌（USB 直连自动填入，局域网/中继手动输入）</div>
              <pre class="sol-code" tabindex="0" id="token">%s</pre>
            </div>
            <div>
              <div class="sol-kv-k">手机端配对 JSON</div>
              <pre class="sol-code" tabindex="0" id="pair">%s</pre>
              <div class="sol-row" style="margin-top:8px">
                <button type="button" class="sol-btn tonal" data-copy="pair" aria-describedby="msg">复制配对 JSON</button>
                <span class="sol-live" aria-live="polite" id="msg"></span>
              </div>
            </div>
          </div>
        </div>
      </div>

      <div class="sol-card">
        <div class="sol-card-head">
          <h2>USB 手机自动识别</h2>
          <button type="button" class="sol-btn sm" id="btnRescanUsb">立即扫描 USB</button>
        </div>
        <div id="usbList">%s</div>
        <div class="sol-setting-row">
          <div class="sol-setting-copy">
            <span class="sol-setting-title">USB 直连自动填入配对令牌</span>
            <span class="sol-caption">仅允许本机回环（adb reverse）自动获取令牌，局域网与公网连接始终需要手动配对</span>
          </div>
          <button type="button" class="sol-switch" role="switch" id="swUsbAutoPair" aria-checked="%t" aria-label="USB 直连自动填入配对令牌"></button>
        </div>
      </div>
    </section>

    <section class="sol-panel" role="tabpanel" data-panel="bridge" hidden>
      <div class="sol-card">
        <div class="sol-card-head">
          <h2>Codex 桌面直连桥接（WebSocket）</h2>
          <span class="sol-badge" id="codexBridgeStatus">未启动</span>
        </div>
        <p class="sol-caption" id="codexBridgeDetail">启动后直接生成 PurrCat 可扫码的 Codex WebSocket 直连二维码，支持局域网 SHA-256 令牌鉴权与 USB 零配置直连。</p>
        <div class="sol-row">
          <label class="sol-caption" for="codexPort">端口</label>
          <input class="sol-input sol-mono" id="codexPort" type="number" min="1024" max="65535" value="4500" style="width:96px" />
          <button type="button" class="sol-btn solid" id="btnStartCodexLan">启动局域网桥接</button>
          <button type="button" class="sol-btn tonal" id="btnStartCodexUsb">启动 USB 桥接</button>
          <button type="button" class="sol-btn danger" id="btnStopCodex" hidden>停止桥接</button>
        </div>
        <div id="codexQrWrap" class="sol-grid-pair" hidden>
          <div class="sol-qr-box">
            <div id="codexQrSvg"></div>
            <span class="sol-caption">在 PurrCat「连接桌面 Agent → 扫码」直接连入</span>
          </div>
          <div class="sol-main">
            <div class="sol-kv-k">Codex 直连地址（含令牌）</div>
            <pre class="sol-code" tabindex="0" id="codexConnectUrl"></pre>
            <div class="sol-row">
              <button type="button" class="sol-btn tonal" data-copy="codexConnectUrl" aria-describedby="codexCopyMsg">复制连接地址</button>
              <span class="sol-live" aria-live="polite" id="codexCopyMsg"></span>
            </div>
          </div>
        </div>
        <div id="codexLogsWrap" hidden>
          <div class="sol-kv-k">桥接日志</div>
          <pre class="sol-code" tabindex="0" id="codexLogs"></pre>
        </div>
      </div>

      <div class="sol-card">
        <div class="sol-card-head">
          <h2>本机已安装桌面 Agent 与 SSH 快连</h2>
        </div>
        <div id="agentCliList" class="sol-main">
          <div class="sol-empty">正在检测本机 Codex / Claude Code / Antigravity CLI…</div>
        </div>
      </div>
    </section>

    <section class="sol-panel" role="tabpanel" data-panel="control" hidden>
      <div class="sol-card">
        <div class="sol-card-head"><h2>安全权限档位</h2></div>
        <div class="sol-tablist" role="group" aria-label="权限档位">
          <button type="button" class="sol-tab" data-perm="observe" aria-selected="%s">只读观察</button>
          <button type="button" class="sol-tab" data-perm="operate" aria-selected="%s">常规操控</button>
          <button type="button" class="sol-tab" data-perm="admin" aria-selected="%s">完全管理</button>
        </div>
        <p class="sol-caption">修改立即生效并持久化到 config.json（0600）。密码框与凭据管理器始终受 AT-SPI 硬拒绝保护。</p>
      </div>

      <div class="sol-card">
        <div class="sol-card-head"><h2>Linux 桌面集成（S1）</h2></div>
        <div class="sol-setting-row">
          <div class="sol-setting-copy">
            <span class="sol-setting-title">登录自动启动（systemd --user / XDG）</span>
            <span class="sol-caption">登录后自动在托盘后台启动并监听 USB 手机接入</span>
          </div>
          <button type="button" class="sol-switch" role="switch" id="swAutostart" aria-checked="%t" aria-label="登录自动启动"></button>
        </div>
        <div class="sol-row">
          <button type="button" class="sol-btn" id="btnTestNotify">测试桌面通知</button>
          <button type="button" class="sol-btn" id="btnOpenCfgDir">打开配置目录</button>
          <button type="button" class="sol-btn danger" id="btnHoldQuit">按住退出代理</button>
        </div>
      </div>

      <div class="sol-card" id="legacyCard">
        <div class="sol-card-head">
          <h2>旧版程序清理（Solbraid / Galiais）</h2>
          <span class="sol-badge ok" id="legacyBadge">检测中</span>
        </div>
        <p class="sol-caption" id="legacySummary">正在扫描旧版桌面代理软件包、自启服务与迁移前配置目录…</p>
        <div id="legacyList" class="sol-main"></div>
        <div class="sol-row" id="legacyActions" hidden>
          <button type="button" class="sol-btn tonal" id="btnCleanupLegacy">一键清理用户级残留</button>
        </div>
        <div id="legacySysBox" hidden>
          <div class="sol-kv-k">移除旧版系统级软件包（需管理员权限）</div>
          <pre class="sol-code" tabindex="0" id="legacySysCmd"></pre>
          <div class="sol-row" style="margin-top:8px">
            <button type="button" class="sol-btn tonal" data-copy="legacySysCmd" aria-describedby="legacyCopyMsg">复制卸载命令</button>
            <span class="sol-live" aria-live="polite" id="legacyCopyMsg"></span>
          </div>
        </div>
      </div>

      <div class="sol-card">
        <div class="sol-card-head"><h2>Sol 外观与无障碍偏好</h2></div>
        <div class="sol-setting-row">
          <div class="sol-setting-copy"><span class="sol-setting-title">主题配色</span><span class="sol-caption">使用 Sol DTCG 令牌，高对比度模式满足 WCAG AAA</span></div>
          <select class="sol-select" id="prefTheme" aria-label="主题配色">
            <option value="">跟随系统</option>
            <option value="light">浅色</option>
            <option value="dark">深色</option>
            <option value="contrast">高对比度</option>
          </select>
        </div>
        <div class="sol-setting-row">
          <div class="sol-setting-copy"><span class="sol-setting-title">触控大目标间距（48px）</span></div>
          <button type="button" class="sol-switch" role="switch" id="swTouch" aria-checked="false" aria-label="触控大目标间距"></button>
        </div>
        <div class="sol-setting-row">
          <div class="sol-setting-copy"><span class="sol-setting-title">减少动态效果</span></div>
          <button type="button" class="sol-switch" role="switch" id="swReduce" aria-checked="false" aria-label="减少动态效果"></button>
        </div>
      </div>
    </section>

    <section class="sol-panel" role="tabpanel" data-panel="diag" hidden>
      <div class="sol-card">
        <div class="sol-card-head">
          <h2>Linux S0/S1 能力自检</h2>
          <span class="sol-caption" id="diagSummary">正在检测…</span>
        </div>
        <div id="diagList" class="sol-main"></div>
        <div id="diagFixBox" hidden>
          <div class="sol-kv-k">一键补齐缺失依赖（Debian / Ubuntu）</div>
          <pre class="sol-code" tabindex="0" id="diagInstallCmd"></pre>
          <div class="sol-row" style="margin-top:8px">
            <button type="button" class="sol-btn tonal" data-copy="diagInstallCmd" aria-describedby="diagCopyMsg">复制安装命令</button>
            <span class="sol-live" aria-live="polite" id="diagCopyMsg"></span>
          </div>
        </div>
      </div>
    </section>

    <section class="sol-panel" role="tabpanel" data-panel="audit" hidden>
      <div class="sol-card">
        <div class="sol-card-head">
          <h2>实时操作审计日志</h2>
          <input class="sol-input" id="auditFilter" type="search" placeholder="筛选方法或结果" aria-label="筛选审计日志" />
        </div>
        <div id="auditList" class="sol-main"></div>
      </div>
    </section>
  </main>
</div>

<dialog class="sol-dialog" id="cmdDlg" aria-labelledby="cmdTitle">
  <div class="sol-dialog-head">
    <h2 id="cmdTitle" style="font-size:15px">命令面板</h2>
    <button type="button" class="sol-btn sm" id="cmdClose">关闭</button>
  </div>
  <input class="sol-input" id="cmdInput" type="search" placeholder="搜索页面或操作…" aria-label="搜索命令" style="width:100%%" />
  <div class="sol-cmd-list" id="cmdList"></div>
</dialog>

<dialog class="sol-dialog" id="confirmDlg" aria-labelledby="confirmTitle">
  <div class="sol-dialog-head"><h2 id="confirmTitle" style="font-size:15px">确认操作</h2></div>
  <p class="sol-subtitle" id="confirmBody" style="margin-bottom:14px"></p>
  <div class="sol-row" style="justify-content:flex-end">
    <button type="button" class="sol-btn" id="confirmCancel">取消</button>
    <button type="button" class="sol-btn danger" id="confirmOk">确认</button>
  </div>
</dialog>

<div class="sol-toasts" id="toasts" aria-live="polite"></div>

<script>
%s
%s
%s
</script>
</body>
</html>`,
		html.EscapeString(a.uiSecret),
		html.EscapeString(host),
		solCSS,
		solAtomsCSS,
		html.EscapeString(host),
		html.EscapeString(agentVersion),
		html.EscapeString(runtime.GOOS),
		html.EscapeString(runtime.GOARCH),
		pillClass,
		html.EscapeString(stopLabel),
		paused,
		stopBtnClass,
		stopBtnText,
		html.EscapeString(host),
		html.EscapeString(formatBannerAddr(&cfg, a.tlsFingerprint)),
		html.EscapeString(stopLabel),
		html.EscapeString(cfg.PermissionLevel),
		html.EscapeString(autostartLabel),
		html.EscapeString(a.backend.Name()),
		pairQR,
		html.EscapeString(cfg.Token),
		html.EscapeString(pairJSON),
		usbRows.String(),
		!cfg.DisableUsbAutoPair,
		permSel("observe"),
		permSel("operate"),
		permSel("admin"),
		autostartInstalled,
		solClipboard,
		solInteractions,
		solConsoleScript,
	)
	_, _ = w.Write([]byte(page))
}
