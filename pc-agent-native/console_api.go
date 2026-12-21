package main

import (
	"bufio"
	"crypto/subtle"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"os"
	"runtime"
	"strings"
	"sync"
	"time"
)

var (
	legacyCacheMu   sync.Mutex
	legacyCachedVal LegacyArtifactReport
	legacyCachedAt  time.Time
)

func invalidateLegacyCache() {
	legacyCacheMu.Lock()
	legacyCachedAt = time.Time{}
	legacyCacheMu.Unlock()
}

func inspectLegacyArtifactsCached(force bool) LegacyArtifactReport {
	legacyCacheMu.Lock()
	if !force && !legacyCachedAt.IsZero() && time.Since(legacyCachedAt) < 30*time.Second {
		val := legacyCachedVal
		legacyCacheMu.Unlock()
		return val
	}
	legacyCacheMu.Unlock()

	val := inspectLegacyArtifacts("")
	legacyCacheMu.Lock()
	legacyCachedVal = val
	legacyCachedAt = time.Now()
	legacyCacheMu.Unlock()
	return val
}

func isLoopbackOrigin(raw string) bool {
	s := strings.TrimSpace(raw)
	if s == "" {
		return true
	}
	u, err := url.Parse(s)
	if err != nil || u.Host == "" {
		return false
	}
	return isLoopbackRemoteAddr(u.Host)
}

func (a *DesktopAgent) authorizeConsoleRequest(r *http.Request) bool {
	if !isLoopbackRemoteAddr(r.RemoteAddr) || !isLoopbackHostHeader(r.Host) {
		return false
	}
	site := strings.ToLower(strings.TrimSpace(r.Header.Get("Sec-Fetch-Site")))
	if site == "cross-site" || site == "same-site" {
		return false
	}
	if !isLoopbackOrigin(r.Header.Get("Origin")) {
		return false
	}
	key := strings.TrimSpace(r.Header.Get("X-Sol-Ui-Key"))
	if key == "" && r.Method == http.MethodGet {
		key = strings.TrimSpace(r.URL.Query().Get("k"))
	}
	if a.uiSecret == "" || subtle.ConstantTimeCompare([]byte(key), []byte(a.uiSecret)) != 1 {
		return false
	}
	return true
}

func (a *DesktopAgent) readRecentAudit(limit int) []map[string]any {
	if limit <= 0 {
		limit = 30
	}
	f, err := os.Open(a.auditFile)
	if err != nil {
		return []map[string]any{}
	}
	defer f.Close()
	ring := make([]map[string]any, 0, limit)
	sc := bufio.NewScanner(f)
	sc.Buffer(make([]byte, 0, 16*1024), 256*1024)
	for sc.Scan() {
		line := strings.TrimSpace(sc.Text())
		if line == "" {
			continue
		}
		var item map[string]any
		if json.Unmarshal([]byte(line), &item) != nil {
			continue
		}
		delete(item, "token")
		delete(item, "relaySecret")
		if len(ring) >= limit {
			copy(ring, ring[1:])
			ring[len(ring)-1] = item
		} else {
			ring = append(ring, item)
		}
	}
	// Reverse to newest-first.
	for i, j := 0, len(ring)-1; i < j; i, j = i+1, j-1 {
		ring[i], ring[j] = ring[j], ring[i]
	}
	return ring
}

func (a *DesktopAgent) buildConsoleStatePayload(forceRefresh bool) map[string]any {
	cfg := a.configSnapshot()
	host, _ := os.Hostname()
	pairJSON := buildPairingJSON(&cfg, a.tlsFingerprint)
	paused := a.stopFileExists()
	phase := "ready"
	if paused {
		phase = "paused"
	}
	return map[string]any{
		"ok":                  true,
		"hostname":            host,
		"version":             agentVersion,
		"os":                  runtime.GOOS,
		"arch":                runtime.GOARCH,
		"backend":             a.backend.Name(),
		"listenAddr":          formatBannerAddr(&cfg, a.tlsFingerprint),
		"phase":               phase,
		"phaseLabel":          a.surfaceStatus(),
		"emergencyStopActive": paused,
		"permissionLevel":     cfg.PermissionLevel,
		"usbAutoPair":         !cfg.DisableUsbAutoPair,
		"usbWatch":            !cfg.DisableUsbWatch,
		"lanDiscovery":        !cfg.DisableDiscover,
		"tls":                 cfg.TLS,
		"tlsFingerprint":      a.tlsFingerprint,
		"relayUrl":            cfg.RelayURL,
		"pairId":              cfg.PairID,
		"dedicatedDesktop":    a.dedicatedDesktop,
		"autostart":           isAutostartInstalled(),
		"trayActive":          a.tray != nil && a.tray.Active(),
		"startedAt":           a.startedAt,
		"token":               cfg.Token,
		"pairingJson":         pairJSON,
		"pairingQrSvg":        renderQRSVG(pairJSON, "PurrCat 电脑配对二维码"),
		"networks":            collectNetworks(),
		"usbDevices":          a.usbDevicesSnapshot(),
		"diagnostics":         collectPlatformDiagnosticsCached(forceRefresh),
		"legacy":              inspectLegacyArtifactsCached(forceRefresh),
		"agentBridge":         a.agentBridge.SnapshotCached(true, forceRefresh),
		"audit":               a.readRecentAudit(30),
		"capabilities": map[string]bool{
			"mjpegStream":  true,
			"webmcp":       true,
			"cdpPipe":      runtime.GOOS != "windows",
			"appTierGuard": true,
			"usbAutoPair":  !cfg.DisableUsbAutoPair,
		},
	}
}

func (a *DesktopAgent) handleConsoleState(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("content-type", "application/json; charset=utf-8")
	w.Header().Set("cache-control", "no-store")
	w.Header().Set("x-frame-options", "DENY")
	if r.Method != http.MethodGet {
		http.Error(w, `{"ok":false,"error":"method not allowed"}`, http.StatusMethodNotAllowed)
		return
	}
	if !a.authorizeConsoleRequest(r) {
		http.Error(w, `{"ok":false,"error":"forbidden"}`, http.StatusForbidden)
		return
	}
	forceRefresh := r.URL.Query().Get("refresh") == "1"
	_ = json.NewEncoder(w).Encode(a.buildConsoleStatePayload(forceRefresh))
}

func (a *DesktopAgent) handleConsoleAction(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("content-type", "application/json; charset=utf-8")
	w.Header().Set("cache-control", "no-store")
	w.Header().Set("x-frame-options", "DENY")
	if r.Method != http.MethodPost {
		http.Error(w, `{"ok":false,"error":"method not allowed"}`, http.StatusMethodNotAllowed)
		return
	}
	if !a.authorizeConsoleRequest(r) {
		http.Error(w, `{"ok":false,"error":"forbidden"}`, http.StatusForbidden)
		return
	}
	raw, err := io.ReadAll(io.LimitReader(r.Body, 16*1024))
	if err != nil {
		http.Error(w, `{"ok":false,"error":"read error"}`, http.StatusBadRequest)
		return
	}
	var req struct {
		Action string `json:"action"`
		Value  string `json:"value,omitempty"`
		Mode   string `json:"mode,omitempty"`
		Port   int    `json:"port,omitempty"`
		Enable *bool  `json:"enable,omitempty"`
	}
	if err := json.Unmarshal(raw, &req); err != nil {
		http.Error(w, `{"ok":false,"error":"无效 JSON"}`, http.StatusBadRequest)
		return
	}

	replyErr := func(code int, msg string) {
		w.WriteHeader(code)
		_ = json.NewEncoder(w).Encode(map[string]any{"ok": false, "error": msg})
	}

	var notice string
	switch req.Action {
	case "rescan_usb":
		if a.usbWatcher != nil {
			a.usbWatcher.ForceRescan()
		}
		notice = "已触发 USB 手机重扫"

	case "toggle_emergency_stop":
		paused, err := a.toggleEmergencyStop()
		if err != nil {
			replyErr(http.StatusInternalServerError, err.Error())
			return
		}
		if paused {
			notice = "急停保护已开启，已拦截远程操控"
		} else {
			notice = "已解除急停保护，恢复正常运行"
		}

	case "set_permission":
		if req.Value != "observe" && req.Value != "operate" && req.Value != "admin" {
			replyErr(http.StatusBadRequest, "无效权限档位")
			return
		}
		a.cfgMu.Lock()
		a.cfg.PermissionLevel = req.Value
		saveErr := a.saveConfigLocked()
		a.cfgMu.Unlock()
		if saveErr != nil {
			replyErr(http.StatusInternalServerError, saveErr.Error())
			return
		}
		go a.logAudit(map[string]any{"method": "console/set_permission", "level": req.Value, "ok": true})
		notice = "权限档位已更新为 " + req.Value

	case "toggle_usb_autopair":
		a.cfgMu.Lock()
		if req.Enable != nil {
			a.cfg.DisableUsbAutoPair = !*req.Enable
		} else {
			a.cfg.DisableUsbAutoPair = !a.cfg.DisableUsbAutoPair
		}
		enabled := !a.cfg.DisableUsbAutoPair
		saveErr := a.saveConfigLocked()
		a.cfgMu.Unlock()
		if saveErr != nil {
			replyErr(http.StatusInternalServerError, saveErr.Error())
			return
		}
		go a.logAudit(map[string]any{"method": "console/toggle_usb_autopair", "enabled": enabled, "ok": true})
		if enabled {
			notice = "已开启 USB 直连自动填入配对令牌"
		} else {
			notice = "已关闭 USB 自动填入，需手动配对"
		}

	case "toggle_autostart":
		cfgSnap := a.configSnapshot()
		action := "install"
		if isAutostartInstalled() {
			action = "uninstall"
		}
		if req.Enable != nil {
			if *req.Enable {
				action = "install"
			} else {
				action = "uninstall"
			}
		}
		if err := manageAutostartServiceOpts(action, &cfgSnap, false); err != nil {
			replyErr(http.StatusInternalServerError, err.Error())
			return
		}
		setAutostartCache(action == "install")
		invalidateLegacyCache()
		invalidateDiagnosticsCache()
		if action == "install" {
			notice = "已开启登录自启服务（下次登录自动生效）"
		} else {
			notice = "已关闭登录自启服务"
		}

	case "cleanup_legacy":
		cleaned, err := cleanupUserLegacyArtifacts("")
		if err != nil {
			replyErr(http.StatusInternalServerError, err.Error())
			return
		}
		invalidateLegacyCache()
		invalidateDiagnosticsCache()
		go a.logAudit(map[string]any{"method": "console/cleanup_legacy", "count": len(cleaned), "ok": true})
		if len(cleaned) > 0 {
			notice = fmt.Sprintf("已清理 %d 项用户级旧版残留", len(cleaned))
		} else {
			notice = "未发现可自动清理的用户级旧版残留"
		}

	case "rotate_token":
		newTok := randomHex(32)
		a.cfgMu.Lock()
		a.cfg.Token = newTok
		saveErr := a.saveConfigLocked()
		a.cfgMu.Unlock()
		if saveErr != nil {
			replyErr(http.StatusInternalServerError, saveErr.Error())
			return
		}
		a.auth.UpdateToken(newTok)
		go a.logAudit(map[string]any{"method": "console/rotate_token", "ok": true})
		notice = "已轮换配对令牌并更新二维码"

	case "start_codex_bridge":
		st, err := a.agentBridge.StartCodexWS(req.Mode, req.Port)
		if err != nil {
			replyErr(http.StatusBadRequest, err.Error())
			return
		}
		go a.logAudit(map[string]any{"method": "console/start_codex_bridge", "mode": st.Mode, "port": st.Port, "ok": true})
		notice = "已启动 Codex 桌面直连桥接，请用 PurrCat 扫码连接"

	case "stop_codex_bridge":
		a.agentBridge.StopCodexWS()
		go a.logAudit(map[string]any{"method": "console/stop_codex_bridge", "ok": true})
		notice = "已停止 Codex 桌面直连桥接"

	case "test_notification":
		if err := sendDesktopNotification("PurrCat 电脑代理", "系统通知通道测试成功，Sol 桌面集成已就绪。"); err != nil {
			replyErr(http.StatusBadRequest, "系统通知不可用，请安装 libnotify-bin (notify-send)")
			return
		}
		notice = "已发送 Linux 桌面通知"

	case "open_config_dir":
		openDirectoryInShell(a.cfgDir)
		notice = "已打开配置目录"

	case "shutdown_agent":
		go a.logAudit(map[string]any{"method": "console/shutdown_agent", "ok": true})
		notice = "正在安全停止 PurrCat 电脑代理"
		if a.quitFn != nil {
			defer a.quitFn()
		}

	default:
		replyErr(http.StatusBadRequest, "未知控制台操作")
		return
	}

	payload := a.buildConsoleStatePayload(req.Action == "cleanup_legacy" || req.Action == "toggle_autostart")
	payload["notice"] = notice
	_ = json.NewEncoder(w).Encode(payload)
}
