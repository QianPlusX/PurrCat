package main

import (
	"context"
	"crypto/tls"
	"encoding/json"
	"flag"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"os"
	"os/exec"
	"os/signal"
	"path/filepath"
	"runtime"
	"strconv"
	"strings"
	"sync"
	"syscall"
	"time"
)

const agentVersion = "2.2.1-sol"

type DesktopAgent struct {
	cfg              *AgentConfig
	cfgMu            sync.RWMutex
	cfgDir           string
	stopFile         string
	auditFile        string
	ephemeral        bool
	dedicatedDesktop bool
	tlsFingerprint   string
	uiSecret         string
	uiPort           int
	startedAt        int64
	auth             *AuthVerifier
	backend          OSBackend
	usbWatcher       *UsbPhoneWatcher
	agentBridge      *AgentBridgeManager
	tray             *TrayController
	quitFn           func()
	auditMu          sync.Mutex
	streamSem        chan struct{}
}

func newDesktopAgent(cfg *AgentConfig, cfgDir string, ephemeral bool, backend OSBackend) *DesktopAgent {
	return &DesktopAgent{
		cfg:         cfg,
		cfgDir:      cfgDir,
		stopFile:    filepath.Join(cfgDir, "STOP"),
		auditFile:   filepath.Join(cfgDir, "audit.jsonl"),
		ephemeral:   ephemeral,
		uiSecret:    randomHex(24),
		startedAt:   time.Now().UnixMilli(),
		auth:        NewAuthVerifier(cfg.Token),
		backend:     backend,
		agentBridge: newAgentBridgeManager(),
		streamSem:   make(chan struct{}, 4),
	}
}

func (a *DesktopAgent) configSnapshot() AgentConfig {
	a.cfgMu.RLock()
	defer a.cfgMu.RUnlock()
	if a.cfg == nil {
		return AgentConfig{}
	}
	return *a.cfg
}

func (a *DesktopAgent) saveConfigLocked() error {
	if a.ephemeral || a.cfgDir == "" || a.cfg == nil {
		return nil
	}
	if err := os.MkdirAll(a.cfgDir, 0o700); err != nil {
		return err
	}
	raw, err := json.MarshalIndent(a.cfg, "", "  ")
	if err != nil {
		return err
	}
	return os.WriteFile(filepath.Join(a.cfgDir, "config.json"), append(raw, '\n'), 0o600)
}

func (a *DesktopAgent) toggleEmergencyStop() (bool, error) {
	if a.stopFileExists() {
		if err := os.Remove(a.stopFile); err != nil && !os.IsNotExist(err) {
			return true, err
		}
		go a.logAudit(map[string]any{"method": "console/emergency_stop", "active": false, "ok": true})
		return false, nil
	}
	if err := os.MkdirAll(filepath.Dir(a.stopFile), 0o700); err != nil {
		return false, err
	}
	if err := os.WriteFile(a.stopFile, []byte("stopped-by-user\n"), 0o600); err != nil {
		return false, err
	}
	go a.logAudit(map[string]any{"method": "console/emergency_stop", "active": true, "ok": true})
	return true, nil
}

func (a *DesktopAgent) usbDevicesSnapshot() []UsbPhoneInfo {
	if a.usbWatcher == nil {
		return nil
	}
	return a.usbWatcher.Snapshot()
}

func (a *DesktopAgent) usbReadyCount() int {
	if a.usbWatcher == nil {
		return 0
	}
	return a.usbWatcher.ReadyGaliaisCount()
}

func (a *DesktopAgent) logAudit(entry map[string]any) {
	if a.ephemeral {
		return
	}
	entry["ts"] = time.Now().UnixMilli()
	raw, err := json.Marshal(entry)
	if err != nil {
		return
	}
	a.auditMu.Lock()
	defer a.auditMu.Unlock()
	f, err := os.OpenFile(a.auditFile, os.O_CREATE|os.O_APPEND|os.O_WRONLY, 0o600)
	if err != nil {
		return
	}
	_, _ = f.Write(append(raw, '\n'))
	_ = f.Close()
}

func (a *DesktopAgent) stopFileExists() bool {
	_, err := os.Stat(a.stopFile)
	return err == nil
}

func (a *DesktopAgent) dispatchRPC(method string, params map[string]any) (int, any, error) {
	if a.stopFileExists() && method != "agent/ping" && method != "agent/capabilities" {
		return http.StatusForbidden, nil, fmt.Errorf("电脑端已急停。删除 %s 后可恢复操控", a.stopFile)
	}
	if action, ok := strings.CutPrefix(method, "workspace/"); ok {
		if !a.dedicatedDesktop {
			return http.StatusForbidden, nil, fmt.Errorf("请在专用电脑或虚拟机内以 --dedicated-desktop 启动 PC Agent")
		}
		switch action {
		case "screenshot", "ui_tree", "window", "mouse", "keyboard":
			method = "pc/" + action
		default:
			return http.StatusNotFound, nil, fmt.Errorf("未知独立桌面操作")
		}
	}
	bypassSensitiveGuard := paramBool(params, "bypassSensitiveAppGuard", false)
	if !bypassSensitiveGuard {
		if err := checkDesktopAppTier(method, params); err != nil {
			return http.StatusForbidden, nil, err
		}
	}
	pol := requiredPolicyFor(method, params)
	cfgSnap := a.configSnapshot()
	if tierRank(cfgSnap.PermissionLevel) < tierRank(pol.Tier) {
		return http.StatusForbidden, nil, fmt.Errorf("电脑端当前权限档位为 %s，拒绝执行需要 %s 权限的 %s", cfgSnap.PermissionLevel, pol.Tier, method)
	}
	if pol.HighRisk && !paramBool(params, "confirmHighRisk", false) {
		return http.StatusForbidden, nil, fmt.Errorf("电脑端拒绝未确认的高危操作：%s", method)
	}
	if requiresDesktopSecurity(method) && !bypassSensitiveGuard {
		if err := a.checkObservedDesktopSecurity(method); err != nil {
			return http.StatusForbidden, nil, err
		}
	}

	switch method {
	case "agent/ping":
		host, _ := os.Hostname()
		user := os.Getenv("USERNAME")
		if user == "" {
			user = os.Getenv("USER")
		}
		return http.StatusOK, map[string]any{
			"ok":                  true,
			"version":             agentVersion,
			"engine":              "native-go",
			"backend":             a.backend.Name(),
			"platform":            runtime.GOOS,
			"arch":                runtime.GOARCH,
			"hostname":            host,
			"user":                user,
			"permissionLevel":     cfgSnap.PermissionLevel,
			"emergencyStopActive": a.stopFileExists(),
			"pairId":              cfgSnap.PairID,
			"tls":                 cfgSnap.TLS,
			"tlsFingerprint":      a.tlsFingerprint,
			"mjpegStream":         true,
			"dedicatedDesktop":    a.dedicatedDesktop,
			"webmcp":              true,
			"cdpPipe":             runtime.GOOS != "windows",
			"appTierGuard":        true,
			"usbAutoDetect":       !cfgSnap.DisableUsbWatch,
			"usbAutoPair":         !cfgSnap.DisableUsbAutoPair,
			"usbDevices":          a.usbDevicesSnapshot(),
			"installedAgents":     a.agentBridge.InstalledAgentIDs(),
			"codexBridge":         a.agentBridge.CodexState(false),
			"trayActive":          a.tray != nil && a.tray.Active(),
			"autostart":           isAutostartInstalled(),
		}, nil

	case "agent/capabilities":
		return http.StatusOK, map[string]any{
			"ok":               true,
			"version":          agentVersion,
			"engine":           "native-go",
			"backend":          a.backend.Name(),
			"platform":         runtime.GOOS,
			"arch":             runtime.GOARCH,
			"mjpegStream":      true,
			"autoTls":          a.cfg.TLS,
			"dedicatedDesktop": a.dedicatedDesktop,
			"webmcp":           true,
			"cdpPipe":          runtime.GOOS != "windows",
			"appTierGuard":     true,
		}, nil

	case "pc/screenshot":
		res, err := a.backend.CaptureScreen(params)
		if err != nil {
			return http.StatusInternalServerError, nil, err
		}
		return http.StatusOK, captureResultToRPC(res), nil

	case "pc/ui_tree":
		res, err := a.backend.UITree(params)
		return statusFromErr(res, err)
	case "pc/window":
		res, err := a.backend.WindowAction(params)
		return statusFromErr(res, err)
	case "pc/mouse":
		res, err := a.backend.MouseAction(params)
		return statusFromErr(res, err)
	case "pc/keyboard":
		res, err := a.backend.KeyboardAction(params)
		return statusFromErr(res, err)
	case "pc/shell":
		res, err := runShellCommand(params)
		return statusFromErr(res, err)
	case "pc/process":
		res, err := a.backend.ProcessAction(params)
		return statusFromErr(res, err)
	case "pc/system":
		res, err := a.backend.SystemAction(params)
		return statusFromErr(res, err)
	case "pc/files":
		res, err := handleFilesAction(params)
		return statusFromErr(res, err)
	case "pc/clipboard":
		res, err := a.backend.ClipboardAction(params)
		return statusFromErr(res, err)
	case "pc/browser", "pc/background_browser":
		res, err := handleBrowserCDPMode(params, a.cfg.CDPPort, method == "pc/background_browser")
		return statusFromErr(res, err)
	case "pc/debug":
		res, err := handleDebugAction(params)
		return statusFromErr(res, err)
	default:
		return http.StatusNotFound, nil, fmt.Errorf("未知电脑代理方法：%s", method)
	}
}

func statusFromErr(res map[string]any, err error) (int, any, error) {
	if err != nil {
		return http.StatusInternalServerError, nil, err
	}
	return http.StatusOK, res, nil
}

func (a *DesktopAgent) handleSignedRPC(headers map[string]string, rawBody []byte) (int, []byte) {
	if st, msg := a.auth.Verify(headers, rawBody); st != http.StatusOK {
		b, _ := json.Marshal(map[string]any{"ok": false, "error": msg})
		return st, b
	}
	var req struct {
		ID           any            `json:"id"`
		Method       string         `json:"method"`
		Params       map[string]any `json:"params"`
		ResponseAuth int            `json:"responseAuth"`
	}
	if err := json.Unmarshal(rawBody, &req); err != nil {
		b, _ := json.Marshal(map[string]any{"ok": false, "error": "无效 JSON 请求体"})
		return http.StatusBadRequest, b
	}
	if req.Params == nil {
		req.Params = map[string]any{}
	}
	reply := func(status int, result map[string]any) (int, []byte) {
		payload, err := json.Marshal(result)
		if err != nil {
			status = http.StatusInternalServerError
			payload, _ = json.Marshal(map[string]any{"ok": false, "id": req.ID, "error": "无法编码电脑代理响应"})
		}
		if req.ResponseAuth != 1 {
			return status, payload
		}
		signature := computeHMAC(a.auth.Token(), fmt.Sprintf("response.%s.%d.%s", strings.TrimSpace(headers["x-galiais-nonce"]), status, payload))
		envelope, _ := json.Marshal(map[string]string{"payload": string(payload), "signature": signature})
		return status, envelope
	}
	started := time.Now()
	status, data, err := a.dispatchRPC(req.Method, req.Params)
	ms := time.Since(started).Milliseconds()
	if err != nil {
		go a.logAudit(map[string]any{"method": req.Method, "ok": false, "status": status, "ms": ms, "error": err.Error()})
		return reply(status, map[string]any{"ok": false, "id": req.ID, "error": err.Error()})
	}
	if req.Method != "agent/ping" && req.Method != "agent/capabilities" {
		go a.logAudit(map[string]any{"method": req.Method, "ok": true, "ms": ms})
	}
	return reply(http.StatusOK, map[string]any{"ok": true, "id": req.ID, "data": data})
}

// handleMJPEGStream serves an HMAC-authenticated continuous multipart/x-mixed-replace JPEG stream.
func (a *DesktopAgent) handleMJPEGStream(w http.ResponseWriter, r *http.Request) {
	// Authenticate via headers signed over query string (or empty body).
	sigBody := []byte(r.URL.RawQuery)
	if st, msg := a.auth.Verify(extractLowerHeaders(r.Header), sigBody); st != http.StatusOK {
		http.Error(w, msg, st)
		return
	}
	if a.stopFileExists() {
		http.Error(w, "急停文件生效中", http.StatusForbidden)
		return
	}
	select {
	case a.streamSem <- struct{}{}:
		defer func() { <-a.streamSem }()
	default:
		http.Error(w, "最多同时传输 4 路实时画面", http.StatusTooManyRequests)
		return
	}
	q := r.URL.Query()
	fps, _ := strconv.Atoi(q.Get("fps"))
	if fps < 1 {
		fps = 10
	}
	if fps > 30 {
		fps = 30
	}
	maxWidth, _ := strconv.Atoi(q.Get("maxWidth"))
	if maxWidth < 320 || maxWidth > 2560 {
		maxWidth = 1024
	}
	quality, _ := strconv.Atoi(q.Get("quality"))
	if quality < 25 || quality > 95 {
		quality = 62
	}
	capParams := map[string]any{"maxWidth": maxWidth, "quality": quality}
	if monStr := q.Get("monitor"); monStr != "" {
		if m, err := strconv.Atoi(monStr); err == nil {
			capParams["monitor"] = m
		}
	}

	if err := a.checkObservedDesktopSecurity("pc/screenshot"); err != nil {
		http.Error(w, err.Error(), http.StatusForbidden)
		return
	}
	flusher, ok := w.(http.Flusher)
	if !ok {
		http.Error(w, "streaming unsupported", http.StatusInternalServerError)
		return
	}
	w.Header().Set("Content-Type", "multipart/x-mixed-replace; boundary=galiaisframe")
	w.Header().Set("Cache-Control", "no-store")
	w.Header().Set("X-Content-Type-Options", "nosniff")

	interval := time.Second / time.Duration(fps)
	ticker := time.NewTicker(interval)
	defer ticker.Stop()

	ctx := r.Context()
	for {
		if a.stopFileExists() {
			return
		}
		if err := a.checkObservedDesktopSecurity("pc/screenshot"); err != nil {
			return
		}
		frame, err := a.backend.CaptureScreen(capParams)
		if err == nil && len(frame.JPEG) > 0 {
			header := fmt.Sprintf("--galiaisframe\r\nContent-Type: image/jpeg\r\nContent-Length: %d\r\nX-Screen-Width: %d\r\nX-Screen-Height: %d\r\n\r\n",
				len(frame.JPEG), frame.ScreenWidth, frame.ScreenHeight)
			if _, wErr := io.WriteString(w, header); wErr != nil {
				return
			}
			if _, wErr := w.Write(frame.JPEG); wErr != nil {
				return
			}
			if _, wErr := io.WriteString(w, "\r\n"); wErr != nil {
				return
			}
			flusher.Flush()
		}
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
		}
	}
}

func (a *DesktopAgent) localUIHandler() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("/pair-ui", a.handlePairUI)
	mux.HandleFunc("/pair-ui/api/state", a.handleConsoleState)
	mux.HandleFunc("/pair-ui/api/action", a.handleConsoleAction)
	return mux
}

type filteredHTTPLogWriter struct {
	dst io.Writer
}

func (w filteredHTTPLogWriter) Write(p []byte) (int, error) {
	msg := string(p)
	// Suppress benign loopback HTTP-to-HTTPS probe handshakes (e.g. USB/launcher discovery).
	if strings.Contains(msg, "TLS handshake error from 127.0.0.1:") ||
		strings.Contains(msg, "TLS handshake error from [::1]:") {
		if strings.Contains(msg, "HTTP request to an HTTPS server") || strings.Contains(msg, "EOF") {
			return len(p), nil
		}
	}
	return w.dst.Write(p)
}

func isStdoutTerminal() bool {
	st, err := os.Stdout.Stat()
	return err == nil && st != nil && (st.Mode()&os.ModeCharDevice) != 0
}

func (a *DesktopAgent) httpHandler() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("/health", func(w http.ResponseWriter, r *http.Request) {
		host, _ := os.Hostname()
		cfgSnap := a.configSnapshot()
		w.Header().Set("content-type", "application/json")
		_ = json.NewEncoder(w).Encode(map[string]any{
			"ok":              true,
			"version":         agentVersion,
			"engine":          "native-go",
			"backend":         a.backend.Name(),
			"platform":        runtime.GOOS,
			"arch":            runtime.GOARCH,
			"hostname":        host,
			"permissionLevel": cfgSnap.PermissionLevel,
			"tls":             cfgSnap.TLS,
			"tlsFingerprint":  a.tlsFingerprint,
			"usbAutoDetect":   !cfgSnap.DisableUsbWatch,
			"usbAutoPair":     !cfgSnap.DisableUsbAutoPair,
			"usbReadyCount":   a.usbReadyCount(),
			"usbDevices":      a.usbDevicesSnapshot(),
			"installedAgents": a.agentBridge.InstalledAgentIDs(),
			"codexBridge":     a.agentBridge.CodexState(false),
			"trayActive":      a.tray != nil && a.tray.Active(),
			"autostart":       isAutostartInstalled(),
		})
	})
	mux.HandleFunc("/usb-hello", a.handleUsbHello)
	mux.HandleFunc("/usb-pair-token", a.handleUsbPairToken)
	mux.HandleFunc("/pair-ui", a.handlePairUI)
	mux.HandleFunc("/pair-ui/api/state", a.handleConsoleState)
	mux.HandleFunc("/pair-ui/api/action", a.handleConsoleAction)
	mux.HandleFunc("/rpc", func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodPost {
			http.Error(w, `{"ok":false,"error":"Method Not Allowed"}`, http.StatusMethodNotAllowed)
			return
		}
		rawBody, err := io.ReadAll(io.LimitReader(r.Body, 48*1024*1024))
		if err != nil {
			http.Error(w, `{"ok":false,"error":"read error"}`, http.StatusBadRequest)
			return
		}
		status, respBody := a.handleSignedRPC(extractLowerHeaders(r.Header), rawBody)
		w.Header().Set("content-type", "application/json; charset=utf-8")
		w.WriteHeader(status)
		_, _ = w.Write(respBody)
	})
	mux.HandleFunc("/stream", a.handleMJPEGStream)
	return mux
}

func loadOrInitConfig(cfgDir string, cli map[string]any, ephemeral bool) (*AgentConfig, error) {
	if err := os.MkdirAll(cfgDir, 0o700); err != nil {
		return nil, err
	}
	cfgFile := filepath.Join(cfgDir, "config.json")
	cfg := &AgentConfig{
		Host:            "127.0.0.1",
		Port:            29840,
		PermissionLevel: "operate",
		CDPPort:         9222,
		DiscoveryPort:   29841,
	}
	if raw, err := os.ReadFile(cfgFile); err == nil {
		if err := json.Unmarshal(raw, cfg); err != nil {
			return nil, fmt.Errorf("电脑端配置格式无效: %w", err)
		}
	} else if !os.IsNotExist(err) {
		return nil, err
	}
	if v, ok := cli["host"].(string); ok && v != "" {
		cfg.Host = v
	}
	if v, ok := cli["port"].(int); ok && v >= 0 {
		cfg.Port = v
	}
	if v, ok := cli["token"].(string); ok && v != "" {
		cfg.Token = v
	}
	if cfg.Token == "" {
		cfg.Token = randomHex(32)
	}
	if v, ok := cli["permission"].(string); ok && (v == "observe" || v == "operate" || v == "admin") {
		cfg.PermissionLevel = v
	}
	if v, ok := cli["relay"].(string); ok && v != "" {
		cfg.RelayURL = v
	}
	if v, ok := cli["relaySecret"].(string); ok && v != "" {
		cfg.RelaySecret = v
	}
	if cfg.RelayURL != "" && strings.TrimSpace(cfg.RelaySecret) == "" {
		return nil, fmt.Errorf("公网中继需要 --relay-secret，请填写中继服务器使用的密钥")
	}
	if v, ok := cli["pairId"].(string); ok && v != "" {
		cfg.PairID = v
	}
	if cfg.PairID == "" {
		host, _ := os.Hostname()
		cfg.PairID = strings.ToLower(strings.ReplaceAll(host, " ", "-")) + "-" + randomHex(3)
	}
	if v, ok := cli["autoTls"].(bool); ok && v {
		cfg.TLS = true
		cfg.AutoTLS = true
	}
	if v, ok := cli["tls"].(bool); ok && v {
		cfg.TLS = true
	}
	if v, ok := cli["cert"].(string); ok && v != "" {
		cfg.CertFile = v
	}
	if v, ok := cli["key"].(string); ok && v != "" {
		cfg.KeyFile = v
	}
	if v, ok := cli["noDiscovery"].(bool); ok && v {
		cfg.DisableDiscover = true
	}
	if v, ok := cli["noUsbWatch"].(bool); ok && v {
		cfg.DisableUsbWatch = true
	}
	if v, ok := cli["noUsbAutoPair"].(bool); ok && v {
		cfg.DisableUsbAutoPair = true
	}
	if !ephemeral {
		raw, _ := json.MarshalIndent(cfg, "", "  ")
		_ = os.WriteFile(cfgFile, append(raw, '\n'), 0o600)
	}
	return cfg, nil
}

func main() {
	home, _ := os.UserHomeDir()
	defaultCfgDir := filepath.Join(home, desktopDir)

	hostFlag := flag.String("host", "", "监听地址，例如 127.0.0.1 或 0.0.0.0")
	portFlag := flag.Int("port", -1, "监听端口")
	tokenFlag := flag.String("token", "", "256-bit 配对令牌")
	tokenStdinFlag := flag.Bool("token-stdin", false, "从标准输入读取配对令牌，避免在命令行暴露")
	permFlag := flag.String("permission", "", "权限档位: observe | operate | admin")
	relayFlag := flag.String("relay", "", "公网中继 URL")
	relaySecretFlag := flag.String("relay-secret", "", "公网中继通道鉴权密钥")
	pairIDFlag := flag.String("pair-id", "", "公网中继配对 ID")
	tlsFlag := flag.Bool("tls", false, "启用 TLS")
	autoTLSFlag := flag.Bool("auto-tls", false, "自动生成并持久化自签 ECDSA TLS 证书")
	certFlag := flag.String("cert", "", "TLS 证书 PEM 路径")
	keyFlag := flag.String("key", "", "TLS 私钥 PEM 路径")
	cfgDirFlag := flag.String("config-dir", defaultCfgDir, "配置与急停文件目录")
	ephemeralFlag := flag.Bool("ephemeral", false, "临时运行，不落盘 config/audit")
	noDiscFlag := flag.Bool("no-discovery", false, "关闭局域网 UDP 发现广播")
	noUsbWatchFlag := flag.Bool("no-usb-watch", false, "关闭 USB 手机插线自动识别与 adb reverse")
	noUsbAutoPairFlag := flag.Bool("no-usb-autopair", false, "关闭 USB 直连自动填入配对令牌")
	pairUI := flag.Bool("pair-ui", false, "启动后打开本机配对与状态页")
	openOrStart := flag.Bool("open-or-start", false, "若代理已在后台运行则直接打开 Sol 控制台，否则自动在托盘后台启动并打开控制台")
	trayFlag := flag.Bool("tray", false, "在系统托盘后台运行，Windows 会自动隐藏控制台")
	bgFlag := flag.Bool("background", false, "以独立后台守护进程启动并立即返回")
	fgFlag := flag.Bool("foreground", false, "强制在前台保留终端窗口")
	installAllFlag := flag.Bool("install", false, "安装开机自启并立即在后台驻留启动")
	installSvc := flag.Bool("install-service", false, "注册并启用开机自启服务")
	uninstallSvc := flag.Bool("uninstall-service", false, "停止后台进程并卸载开机自启服务")
	statusFlag := flag.Bool("status", false, "查看当前后台驻留状态与开机自启配置")
	stopFlag := flag.Bool("stop", false, "停止正在后台驻留的 PurrCat 电脑代理")
	cleanupLegacyFlag := flag.Bool("cleanup-legacy", false, "检测并清理用户级旧版 Solbraid / Galiais 残留配置与服务")
	printPairJSON := flag.Bool("print-pair-json", false, "仅输出当前配对 JSON 后退出")
	versionFlag := flag.Bool("version", false, "打印版本号")
	dedicated := flag.Bool("dedicated-desktop", false, "将本次运行所在的桌面专供已配对的 Agent 操作")
	newSandbox := flag.Bool("windows-sandbox", false, "在本机启动新的 Windows Sandbox 并在其中运行 PC Agent")
	flag.Parse()

	isCliInvocation := *versionFlag || *statusFlag || *stopFlag || *cleanupLegacyFlag || *printPairJSON || *installAllFlag || *installSvc || *uninstallSvc || *bgFlag || *fgFlag || *newSandbox || *openOrStart
	if isCliInvocation {
		attachParentConsoleIfCLI()
	}

	if *versionFlag {
		fmt.Printf("purrcat-desktop %s · %s/%s\n", agentVersion, runtime.GOOS, runtime.GOARCH)
		return
	}
	if *cfgDirFlag == defaultCfgDir && !*ephemeralFlag {
		if err := importDesktopState(home); err != nil {
			fmt.Fprintln(os.Stderr, "迁移电脑端配置失败", err)
			os.Exit(1)
		}
	}
	if *cleanupLegacyFlag {
		cleaned, err := cleanupUserLegacyArtifacts(home)
		if err != nil {
			fmt.Fprintf(os.Stderr, "清理旧版残留失败: %v\n", err)
			os.Exit(1)
		}
		if len(cleaned) == 0 {
			fmt.Println("未发现可自动清理的用户级旧版残留。")
		} else {
			fmt.Printf("已清理 %d 项用户级旧版残留:\n", len(cleaned))
			for _, item := range cleaned {
				fmt.Printf("  - %s\n", item)
			}
		}
		rep := inspectLegacyArtifacts(home)
		if len(rep.LegacyPackages) > 0 || len(rep.SystemItems) > 0 {
			fmt.Println("检测到需要 root 权限卸载的系统级旧程序：")
			for _, pkg := range rep.LegacyPackages {
				fmt.Printf("  - 软件包: %s\n", pkg)
			}
			for _, item := range rep.SystemItems {
				fmt.Printf("  - 文件: %s\n", item)
			}
			if rep.SystemCleanCommand != "" {
				fmt.Printf("可执行以下命令彻底移除：\n  %s\n", rep.SystemCleanCommand)
			}
		}
		return
	}
	if *openOrStart {
		var extraArgs []string
		if *hostFlag != "" {
			extraArgs = append(extraArgs, "--host", *hostFlag)
		}
		if *portFlag >= 0 {
			extraArgs = append(extraArgs, "--port", fmt.Sprintf("%d", *portFlag))
		}
		if *noDiscFlag {
			extraArgs = append(extraArgs, "--no-discovery")
		}
		if *noUsbWatchFlag {
			extraArgs = append(extraArgs, "--no-usb-watch")
		}
		if err := runOpenOrStart(*cfgDirFlag, defaultCfgDir, extraArgs); err != nil {
			fmt.Fprintf(os.Stderr, "%v\n", err)
			os.Exit(1)
		}
		return
	}
	if *statusFlag {
		st, err := readInstanceState(*cfgDirFlag)
		running := err == nil && st != nil && isProcessAlive(st.PID)
		if running {
			scheme := "http"
			if st.TLS {
				scheme = "https"
			}
			fmt.Printf("运行状态: 运行中 · PID %d, %s://%s:%d, 托盘=%v\n", st.PID, scheme, st.Host, st.Port, st.Tray)
		} else {
			fmt.Println("运行状态: 未运行")
		}
		fmt.Printf("开机自启: %v\n", isAutostartInstalled())
		if cfg, err := loadOrInitConfig(*cfgDirFlag, map[string]any{}, true); err == nil && cfg.Token != "" {
			fmt.Printf("配对令牌: %s\n", cfg.Token)
		}
		fmt.Printf("配置目录: %s\n", *cfgDirFlag)
		fmt.Printf("日志文件: %s\n", logFilePath(*cfgDirFlag))
		return
	}
	if *stopFlag {
		stopLinuxUserUnits(true)
		stopped, pid, err := stopRunningInstance(*cfgDirFlag)
		if err != nil {
			fmt.Fprintf(os.Stderr, "停止后台进程失败: %v\n", err)
			os.Exit(1)
		}
		if stopped {
			fmt.Printf("已停止后台驻留的 PurrCat 电脑代理 · PID %d\n", pid)
		} else {
			fmt.Println("当前没有正在后台运行的 PurrCat 电脑代理")
		}
		return
	}
	if *newSandbox {
		if err := launchWindowsSandbox(); err != nil {
			fmt.Fprintln(os.Stderr, err)
			os.Exit(1)
		}
		return
	}

	tokVal := *tokenFlag
	if *tokenStdinFlag {
		rawTok, _ := io.ReadAll(io.LimitReader(os.Stdin, 1024))
		lines := strings.Split(strings.ReplaceAll(string(rawTok), "\r\n", "\n"), "\n")
		if len(lines) > 0 && strings.TrimSpace(lines[0]) != "" {
			tokVal = strings.TrimSpace(lines[0])
		}
	} else if tokVal == "" {
		if envTok := strings.TrimSpace(os.Getenv("GALIAIS_TOKEN")); envTok != "" {
			tokVal = envTok
		}
	}

	cli := map[string]any{
		"host": *hostFlag, "token": tokVal, "permission": *permFlag,
		"relay": *relayFlag, "relaySecret": *relaySecretFlag, "pairId": *pairIDFlag,
		"tls": *tlsFlag, "autoTls": *autoTLSFlag, "cert": *certFlag, "key": *keyFlag,
		"noDiscovery": *noDiscFlag, "noUsbWatch": *noUsbWatchFlag, "noUsbAutoPair": *noUsbAutoPairFlag,
	}
	if *portFlag >= 0 {
		cli["port"] = *portFlag
	}
	cfg, err := loadOrInitConfig(*cfgDirFlag, cli, *ephemeralFlag)
	if err != nil {
		fmt.Fprintf(os.Stderr, "加载配置失败: %v\n", err)
		os.Exit(1)
	}

	var tlsCfg *tls.Config
	tlsFP := ""
	if cfg.TLS {
		cFile, kFile := cfg.CertFile, cfg.KeyFile
		if cFile == "" || kFile == "" || cfg.AutoTLS {
			cFile, kFile, tlsFP, err = ensureSelfSignedTLS(*cfgDirFlag)
			if err != nil {
				fmt.Fprintf(os.Stderr, "生成自签 TLS 证书失败: %v\n", err)
				os.Exit(1)
			}
		}
		tlsCfg, tlsFP, err = loadTLSConfig(cFile, kFile)
		if err != nil {
			fmt.Fprintf(os.Stderr, "加载 TLS 证书失败: %v\n", err)
			os.Exit(1)
		}
	}

	if *printPairJSON {
		fmt.Println(buildPairingJSON(cfg, tlsFP))
		return
	}
	if *installAllFlag {
		_, _, _ = stopRunningInstance(*cfgDirFlag)
		if err := manageAutostartService("install", cfg); err != nil {
			fmt.Fprintf(os.Stderr, "安装自启服务失败: %v\n", err)
			os.Exit(1)
		}
		// On Windows and XDG-only Linux, also launch immediately in background tray mode so installation takes effect right away.
		if runtime.GOOS == "windows" {
			var pid int
			runTask := exec.Command("schtasks.exe", "/Run", "/TN", winTaskName)
			configureHiddenCmd(runTask)
			if runTask.Run() == nil {
				deadline := time.Now().Add(2500 * time.Millisecond)
				for time.Now().Before(deadline) {
					if st, err := readInstanceState(*cfgDirFlag); err == nil && st != nil && st.PID > 0 && isProcessAlive(st.PID) {
						pid = st.PID
						break
					}
					time.Sleep(100 * time.Millisecond)
				}
			}
			if pid == 0 {
				exe, _ := os.Executable()
				exe, _ = filepath.Abs(exe)
				bgArgs := buildAutostartArgs(cfg, runtime.GOOS)
				if *cfgDirFlag != defaultCfgDir {
					bgArgs = append(bgArgs, "--config-dir", *cfgDirFlag)
				}
				var err error
				pid, err = startDetachedSelf(exe, bgArgs, logFilePath(*cfgDirFlag))
				if err != nil {
					fmt.Fprintf(os.Stderr, "后台启动失败: %v\n", err)
					os.Exit(1)
				}
			}
			fmt.Printf("已在后台启动并最小化到系统托盘 · PID %d\n", pid)
		} else {
			if st, err := readInstanceState(*cfgDirFlag); err != nil || st == nil || !isProcessAlive(st.PID) {
				exe, _ := os.Executable()
				exe, _ = filepath.Abs(exe)
				bgArgs := buildAutostartArgs(cfg, runtime.GOOS)
				if *cfgDirFlag != defaultCfgDir {
					bgArgs = append(bgArgs, "--config-dir", *cfgDirFlag)
				}
				if pid, err := startDetachedSelf(exe, bgArgs, logFilePath(*cfgDirFlag)); err == nil {
					fmt.Printf("已在后台驻留启动 · PID %d\n", pid)
				}
			}
		}
		fmt.Printf("配对令牌: %s\n", cfg.Token)
		fmt.Println("手机端配对 JSON:")
		fmt.Println(buildPairingJSON(cfg, tlsFP))
		return
	}
	if *installSvc {
		if err := manageAutostartService("install", cfg); err != nil {
			fmt.Fprintf(os.Stderr, "安装自启服务失败: %v\n", err)
			os.Exit(1)
		}
		return
	}
	if *uninstallSvc {
		stopped, pid, _ := stopRunningInstance(*cfgDirFlag)
		if stopped {
			fmt.Printf("已停止后台进程 · PID %d\n", pid)
		}
		if err := manageAutostartService("uninstall", cfg); err != nil {
			fmt.Fprintf(os.Stderr, "卸载自启服务失败: %v\n", err)
			os.Exit(1)
		}
		return
	}
	if *bgFlag {
		exe, err := os.Executable()
		if err != nil {
			fmt.Fprintf(os.Stderr, "无法定位当前程序路径: %v\n", err)
			os.Exit(1)
		}
		exe, _ = filepath.Abs(exe)
		bgArgs := buildAutostartArgs(cfg, runtime.GOOS)
		if *cfgDirFlag != defaultCfgDir {
			bgArgs = append(bgArgs, "--config-dir", *cfgDirFlag)
		}
		if *dedicated {
			bgArgs = append(bgArgs, "--dedicated-desktop")
		}
		pid, err := startDetachedSelf(exe, bgArgs, logFilePath(*cfgDirFlag))
		if err != nil {
			fmt.Fprintf(os.Stderr, "后台启动失败: %v\n", err)
			os.Exit(1)
		}
		fmt.Printf("PurrCat 电脑代理已在后台驻留启动 · PID %d\n", pid)
		fmt.Printf("日志文件: %s\n", logFilePath(*cfgDirFlag))
		return
	}

	autoTrayOnWin := runtime.GOOS == "windows" && !*fgFlag && !*ephemeralFlag && (*trayFlag || isStandaloneDoubleClick())
	trayMode := *trayFlag || autoTrayOnWin
	if autoTrayOnWin {
		setConsoleVisible(false)
		st, statErr := os.Stdout.Stat()
		if statErr != nil || st == nil || (st.Mode()&os.ModeCharDevice) != 0 {
			if logF, err := openBoundedLogFile(logFilePath(*cfgDirFlag)); err == nil {
				os.Stdout = logF
				os.Stderr = logF
				defer logF.Close()
			}
		}
	}

	var instanceLock *InstanceLock
	if !*ephemeralFlag {
		if legacyVer, isLegacy := probeLocalLegacyAgentPreferTLS(cfg.Port, cfg.TLS); isLegacy {
			fmt.Printf("检测到旧版电脑代理占用端口 %d（版本 %q），正在自动停止并升级接管…\n", cfg.Port, legacyVer)
			stopOwnedLegacyAgentsForPort(*cfgDirFlag, cfg.Port, false)
		}
		instanceLock, err = acquireInstanceLock(*cfgDirFlag, cfg, false)
		if err != nil {
			fmt.Fprintf(os.Stderr, "%v\n", err)
			os.Exit(1)
		}
		defer instanceLock.Release()
	}

	backend := newOSBackend()
	defer backend.Close()
	agent := newDesktopAgent(cfg, *cfgDirFlag, *ephemeralFlag, backend)
	agent.dedicatedDesktop = *dedicated
	agent.tlsFingerprint = tlsFP

	ln, err := net.Listen("tcp", fmt.Sprintf("%s:%d", cfg.Host, cfg.Port))
	if err != nil {
		fmt.Fprintf(os.Stderr, "监听端口失败: %v\n", err)
		os.Exit(1)
	}
	if tcpAddr, ok := ln.Addr().(*net.TCPAddr); ok {
		cfg.Port = tcpAddr.Port
		instanceLock.UpdatePort(cfg.Port)
	}

	srv := &http.Server{
		Handler:           agent.httpHandler(),
		ReadHeaderTimeout: 10 * time.Second,
		ErrorLog:          log.New(filteredHTTPLogWriter{dst: os.Stderr}, "", log.LstdFlags),
	}
	if tlsCfg != nil {
		ln = tls.NewListener(ln, tlsCfg)
	}

	// When TLS is enabled on the main RPC listener, bind a dedicated loopback-only plain HTTP
	// listener strictly for the local Sol Console (/pair-ui & /pair-ui/api/*) so browsers open
	// it instantaneously without self-signed certificate warnings.
	var uiSrv *http.Server
	if tlsCfg != nil {
		if uiLn, uiErr := net.Listen("tcp", "127.0.0.1:0"); uiErr == nil {
			if tcpAddr, ok := uiLn.Addr().(*net.TCPAddr); ok {
				agent.uiPort = tcpAddr.Port
			}
			uiSrv = &http.Server{
				Handler:           agent.localUIHandler(),
				ReadHeaderTimeout: 10 * time.Second,
			}
			go func() {
				_ = uiSrv.Serve(uiLn)
			}()
		}
	}

	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()

	var stopDisc func()
	if !cfg.DisableDiscover {
		stopDisc, _ = startLanDiscovery(cfg, tlsFP, agentVersion)
		if stopDisc != nil {
			defer stopDisc()
		}
	}
	if cfg.RelayURL != "" {
		go agent.runRelayLoop(ctx)
	}

	quitCh := make(chan struct{})
	var quitOnce sync.Once
	triggerQuit := func() {
		quitOnce.Do(func() { close(quitCh) })
	}
	agent.quitFn = triggerQuit

	go func() {
		if err := srv.Serve(ln); err != nil && err != http.ErrServerClosed {
			fmt.Fprintf(os.Stderr, "服务异常退出: %v\n", err)
			triggerQuit()
		}
	}()

	if !*ephemeralFlag {
		writeLocalUIURL(*cfgDirFlag, agent.localPairUIURL())
	}

	var trayDone <-chan struct{}
	if trayMode && !*ephemeralFlag {
		agent.tray = startSystemTray(agent, !autoTrayOnWin, triggerQuit)
		if agent.tray != nil && agent.tray.Active() {
			defer agent.tray.Stop()
			trayDone = agent.tray.doneCh
			instanceLock.state.Tray = true
			_ = instanceLock.write()
		} else {
			if autoTrayOnWin {
				setConsoleVisible(true)
			}
			fmt.Fprintln(os.Stderr, "系统托盘不可用，保留终端入口。启动时可加 --pair-ui 打开配对页。")
		}
	}

	if !cfg.DisableUsbWatch && !*ephemeralFlag {
		agent.usbWatcher = newUsbPhoneWatcher(cfg.Port, func(devices []UsbPhoneInfo, newlyDetected *UsbPhoneInfo) {
			if agent.tray != nil {
				agent.tray.Refresh()
			}
			if newlyDetected != nil {
				label := newlyDetected.Model
				if label == "" {
					label = newlyDetected.Serial
				}
				stateDesc := "已自动建立 USB 直连通道"
				if newlyDetected.GaliaisRunning {
					stateDesc = "检测到正在运行 PurrCat，已自动建立 USB 直连并唤醒识别"
				}
				fmt.Printf("[USB] 已识别手机 %s · %s：%s · 127.0.0.1:%d\n", label, newlyDetected.Serial, stateDesc, cfg.Port)
				if agent.tray != nil {
					agent.tray.Notify("已识别到 PurrCat 手机", fmt.Sprintf("%s · %s", label, stateDesc))
				} else {
					sendNonWinOrNoopNotify("已识别到 PurrCat 手机", fmt.Sprintf("%s · %s", label, stateDesc))
				}
			}
		})
		go agent.usbWatcher.Run(ctx)
	}

	host, _ := os.Hostname()
	fmt.Println("========================================")
	fmt.Printf("PurrCat Native Desktop Agent %s 已启动\n", agentVersion)
	fmt.Printf("引擎: %s | 平台: %s/%s | 主机: %s\n", backend.Name(), runtime.GOOS, runtime.GOARCH, host)
	if *dedicated {
		fmt.Println("此桌面已设为 Agent 专用。按 Ctrl+C 停止。")
	}
	fmt.Printf("监听: %s | 权限档位: %s\n", formatBannerAddr(cfg, tlsFP), cfg.PermissionLevel)
	fmt.Printf("USB 自动识别: %v | 系统托盘: %v | 开机自启: %v\n", !cfg.DisableUsbWatch && !*ephemeralFlag, agent.tray != nil && agent.tray.Active(), isAutostartInstalled())
	if cfg.RelayURL != "" {
		fmt.Printf("公网中继: %s · pairId=%s\n", cfg.RelayURL, cfg.PairID)
	}
	fmt.Printf("急停方式: 创建 %s 或按 Ctrl+C\n", agent.stopFile)
	if isStdoutTerminal() {
		fmt.Printf("配对令牌: %s\n", cfg.Token)
		fmt.Println("----------------------------------------")
		fmt.Println("手机端配对 JSON:")
		fmt.Println(buildPairingJSON(cfg, tlsFP))
	} else {
		fmt.Println("配对令牌与二维码已隐藏于日志文件；请打开 Sol 控制台或运行 `purrcat-desktop --print-pair-json` 查看。")
	}
	fmt.Println("========================================")

	if *pairUI {
		openURLInBrowser(agent.localPairUIURL())
	}
	sigCh := make(chan os.Signal, 1)
	signal.Notify(sigCh, os.Interrupt, syscall.SIGTERM)
running:
	for {
		select {
		case <-sigCh:
			break running
		case <-quitCh:
			break running
		case <-trayDone:
			trayDone = nil
			instanceLock.state.Tray = false
			_ = instanceLock.write()
			select {
			case <-quitCh:
				break running
			default:
				if autoTrayOnWin {
					setConsoleVisible(true)
				}
				fmt.Fprintln(os.Stderr, "系统托盘连接已断开，电脑代理继续在终端运行。")
			}
		}
	}
	cancel()
	agent.agentBridge.StopCodexWS()
	closeAllCdpPools()
	shutCtx, shutCancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer shutCancel()
	if uiSrv != nil {
		_ = uiSrv.Shutdown(shutCtx)
	}
	_ = srv.Shutdown(shutCtx)
}
