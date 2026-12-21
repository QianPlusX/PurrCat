package main

import (
	"crypto/tls"
	"encoding/json"
	"fmt"
	"io"
	"net"
	"net/http"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"time"
)

func probeLocalAgentHealth(port int, useTLS bool) (string, bool) {
	if port <= 0 || port > 65535 {
		return "", false
	}
	scheme := "http"
	if useTLS {
		scheme = "https"
	}
	client := &http.Client{
		Timeout: 700 * time.Millisecond,
		Transport: &http.Transport{
			TLSClientConfig: &tls.Config{InsecureSkipVerify: true},
		},
	}
	resp, err := client.Get(fmt.Sprintf("%s://127.0.0.1:%d/health", scheme, port))
	if err != nil {
		return "", false
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return "", false
	}
	var body struct {
		OK      bool   `json:"ok"`
		Version string `json:"version"`
	}
	if err := json.NewDecoder(io.LimitReader(resp.Body, 8192)).Decode(&body); err != nil {
		return "", false
	}
	return strings.TrimSpace(body.Version), body.OK
}

// probeLocalAgentOnPort checks whether a PurrCat / Galiais / Solbraid desktop agent
// (including the legacy Node galiais-pc-agent.mjs or native binary) is listening on
// 127.0.0.1:port over HTTP or HTTPS. Returns (version, isOwnedAgent, isLegacyVersion)
// ONLY when the response matches our agent's /health or /usb-hello protocol signature.
func probeLocalAgentOnPort(port int) (string, bool, bool) {
	return probeLocalAgentOnPortPreferTLS(port, false)
}

func probeLocalAgentOnPortPreferTLS(port int, preferTLS bool) (string, bool, bool) {
	if port <= 0 || port > 65535 {
		return "", false, false
	}
	client := &http.Client{
		Timeout: 600 * time.Millisecond,
		Transport: &http.Transport{
			TLSClientConfig: &tls.Config{InsecureSkipVerify: true},
		},
	}
	schemes := []string{"http", "https"}
	if preferTLS {
		schemes = []string{"https", "http"}
	}
	for _, scheme := range schemes {
		if resp, err := client.Get(fmt.Sprintf("%s://127.0.0.1:%d/health", scheme, port)); err == nil {
			var body struct {
				OK              bool   `json:"ok"`
				Engine          string `json:"engine"`
				Version         string `json:"version"`
				PermissionLevel string `json:"permissionLevel"`
			}
			_ = json.NewDecoder(io.LimitReader(resp.Body, 8192)).Decode(&body)
			_ = resp.Body.Close()
			if resp.StatusCode == http.StatusOK && body.OK && body.PermissionLevel != "" &&
				(body.Engine == "node" || body.Engine == "native-go") {
				ver := strings.TrimSpace(body.Version)
				return ver, true, ver != agentVersion
			}
		}
		if resp, err := client.Get(fmt.Sprintf("%s://127.0.0.1:%d/usb-hello", scheme, port)); err == nil {
			var body struct {
				OK      bool   `json:"ok"`
				Magic   string `json:"magic"`
				Version string `json:"version"`
			}
			_ = json.NewDecoder(io.LimitReader(resp.Body, 8192)).Decode(&body)
			_ = resp.Body.Close()
			if resp.StatusCode == http.StatusOK && body.OK &&
				(body.Magic == "GALIAIS_USB_V1" || body.Magic == "SOLBRAID_USB_V1") {
				ver := strings.TrimSpace(body.Version)
				return ver, true, ver != agentVersion
			}
		}
	}
	return "", false, false
}

func probeLocalLegacyAgentPreferTLS(port int, preferTLS bool) (string, bool) {
	ver, isOwned, isLegacy := probeLocalAgentOnPortPreferTLS(port, preferTLS)
	return ver, isOwned && isLegacy
}

func resolveLauncherConfigTLS(cfgDir string) bool {
	if raw, err := os.ReadFile(filepath.Join(cfgDir, "config.json")); err == nil {
		var cfg struct {
			TLS     bool `json:"tls"`
			AutoTLS bool `json:"autoTls"`
		}
		if json.Unmarshal(raw, &cfg) == nil {
			return cfg.TLS || cfg.AutoTLS
		}
	}
	return false
}

func probeLocalLegacyAgent(port int) (string, bool) {
	ver, isOwned, isLegacy := probeLocalAgentOnPort(port)
	return ver, isOwned && isLegacy
}

func stopOwnedLegacyAgentsForPort(cfgDir string, port int, includeCurrentService bool) {
	stopLinuxUserUnits(includeCurrentService)
	_, _, _ = stopRunningInstance(cfgDir)
	if home, err := os.UserHomeDir(); err == nil && home != "" {
		_, _, _ = stopRunningInstance(filepath.Join(home, previousDesktop))
	}
	_ = stopOwnLegacyAgentProcesses()
	waitUntilPortFree(port, 3500*time.Millisecond)
}

func resolveLauncherTargetPort(cfgDir string, extraArgs []string) int {
	for i := 0; i < len(extraArgs)-1; i++ {
		if extraArgs[i] == "--port" || extraArgs[i] == "-port" {
			if p, err := strconv.Atoi(extraArgs[i+1]); err == nil && p > 0 && p <= 65535 {
				return p
			}
		}
	}
	if raw, err := os.ReadFile(filepath.Join(cfgDir, "config.json")); err == nil {
		var cfg struct {
			Port int `json:"port"`
		}
		if json.Unmarshal(raw, &cfg) == nil && cfg.Port > 0 && cfg.Port <= 65535 {
			return cfg.Port
		}
	}
	return 29840
}

func waitUntilPortFree(port int, timeout time.Duration) {
	if port <= 0 || port > 65535 {
		return
	}
	deadline := time.Now().Add(timeout)
	for time.Now().Before(deadline) {
		ln, err := net.Listen("tcp", fmt.Sprintf("127.0.0.1:%d", port))
		if err == nil {
			_ = ln.Close()
			return
		}
		time.Sleep(100 * time.Millisecond)
	}
}

func readLastLogHint(logPath string) string {
	f, err := os.Open(logPath)
	if err != nil {
		return ""
	}
	defer f.Close()
	st, err := f.Stat()
	if err != nil || st.Size() == 0 {
		return ""
	}
	const tailBytes = 4096
	offset := int64(0)
	if st.Size() > tailBytes {
		offset = st.Size() - tailBytes
	}
	buf := make([]byte, st.Size()-offset)
	n, _ := f.ReadAt(buf, offset)
	lines := strings.Split(strings.ReplaceAll(string(buf[:n]), "\r\n", "\n"), "\n")
	for i := len(lines) - 1; i >= 0; i-- {
		line := strings.TrimSpace(lines[i])
		if line == "" || strings.HasPrefix(line, "===") || strings.HasPrefix(line, "---") {
			continue
		}
		lower := strings.ToLower(line)
		if strings.Contains(lower, "token") || strings.Contains(lower, "relaysecret") || strings.Contains(lower, "/pair-ui?k=") || strings.Contains(line, "配对令牌") || strings.HasPrefix(line, "{\"v\":") {
			continue
		}
		if len(line) > 220 {
			line = line[:220]
		}
		return line
	}
	return ""
}

// runOpenOrStart is the GUI/desktop launcher entrypoint (`purrcat-desktop --open-or-start`).
// It reuses a healthy current-version instance, smoothly stops & replaces conflicting legacy
// instances (which lacked ui.url or ran older versions), waits until the local HTTP server is
// actually reachable, opens the Sol Console from the caller's desktop session, and surfaces
// visible desktop error alerts if startup fails (e.g., port conflict).
func runOpenOrStart(cfgDir, defaultCfgDir string, extraArgs []string) error {
	if st, err := readInstanceState(cfgDir); err == nil && st != nil && st.PID > 0 && isProcessAlive(st.PID) {
		existingURL := readLocalUIURL(cfgDir)
		ver, healthy := probeLocalAgentHealth(st.Port, st.TLS)
		if healthy && existingURL != "" && (ver == agentVersion || st.Version == agentVersion) {
			if err := openURLInBrowserErr(existingURL); err != nil {
				msg := fmt.Sprintf("代理已在后台运行（PID %d），但自动打开浏览器失败：%v", st.PID, err)
				showDesktopErrorAlert("PurrCat 电脑代理", msg)
				fmt.Fprintln(os.Stderr, msg)
				return nil
			}
			fmt.Printf("已在浏览器打开运行中的 Sol 控制台 · PID %d\n", st.PID)
			return nil
		}
		fmt.Printf("检测到旧版或未就绪后台实例 · PID %d（版本 %q），正在平滑接管升级…\n", st.PID, st.Version)
		stopLinuxUserUnits(false)
		_, _, _ = stopRunningInstance(cfgDir)
		_ = os.Remove(uiURLFilePath(cfgDir))
	} else {
		_ = os.Remove(uiURLFilePath(cfgDir))
	}

	// If any PurrCat/Galiais/Solbraid desktop agent (legacy Node galiais-pc-agent.mjs, older native
	// binary, or an orphaned instance missing ui.url) is still occupying the target port, verify its
	// protocol signature via /health or /usb-hello and safely replace it.
	targetPort := resolveLauncherTargetPort(cfgDir, extraArgs)
	preferTLS := resolveLauncherConfigTLS(cfgDir)
	if ver, isOwned, _ := probeLocalAgentOnPortPreferTLS(targetPort, preferTLS); isOwned {
		fmt.Printf("检测到旧版或未绑定控制台的电脑代理占用端口 %d（版本 %q），正在自动停止并平滑接管…\n", targetPort, ver)
		stopOwnedLegacyAgentsForPort(cfgDir, targetPort, true)
	} else {
		// Ensure no stale systemd unit is crash-looping before spawning our detached daemon.
		stopLinuxUserUnits(true)
	}

	exe, err := os.Executable()
	if err != nil {
		msg := fmt.Sprintf("无法定位当前程序路径: %v", err)
		showDesktopErrorAlert("PurrCat 电脑代理启动失败", msg)
		return fmt.Errorf("%s", msg)
	}
	exe, _ = filepath.Abs(exe)
	bgArgs := []string{"--tray"}
	if cfgDir != defaultCfgDir {
		bgArgs = append(bgArgs, "--config-dir", cfgDir)
	}
	bgArgs = append(bgArgs, extraArgs...)

	logPath := logFilePath(cfgDir)
	pid, err := startDetachedSelf(exe, bgArgs, logPath)
	if err != nil {
		msg := fmt.Sprintf("启动后台代理失败: %v", err)
		showDesktopErrorAlert("PurrCat 电脑代理启动失败", msg)
		return fmt.Errorf("%s", msg)
	}

	deadline := time.Now().Add(4500 * time.Millisecond)
	for time.Now().Before(deadline) {
		if uiURL := readLocalUIURL(cfgDir); uiURL != "" {
			if st, err := readInstanceState(cfgDir); err == nil && st != nil && st.PID > 0 && isProcessAlive(st.PID) {
				if _, ok := probeLocalAgentHealth(st.Port, st.TLS); ok {
					if err := openURLInBrowserErr(uiURL); err != nil {
						fmt.Printf("PurrCat 电脑代理已在后台启动 · PID %d（打开浏览器失败: %v）\n", st.PID, err)
						showDesktopErrorAlert("PurrCat 电脑代理已启动", fmt.Sprintf("服务已就绪（端口 %d），但自动打开浏览器失败：%v", st.Port, err))
					} else {
						fmt.Printf("PurrCat 电脑代理已在后台启动并打开控制台 · PID %d\n", st.PID)
					}
					return nil
				}
			}
		}
		if childProcessExited(pid) {
			time.Sleep(60 * time.Millisecond)
			hint := readLastLogHint(logPath)
			msg := "后台代理启动后异常退出，请查看日志：" + logPath
			if strings.Contains(strings.ToLower(hint), "address already in use") {
				msg = "端口已被其他程序占用（" + hint + "）。请执行 ss -ltnp 'sport = :29840' 查看占用进程并停止后重试。"
			} else if hint != "" {
				msg = "启动失败：" + hint + "（详情见 " + logPath + "）"
			}
			showDesktopErrorAlert("PurrCat 电脑代理启动失败", msg)
			return fmt.Errorf("%s", msg)
		}
		time.Sleep(80 * time.Millisecond)
	}

	if uiURL := readLocalUIURL(cfgDir); uiURL != "" {
		_ = openURLInBrowserErr(uiURL)
		fmt.Printf("PurrCat 电脑代理已在后台启动 · PID %d（日志: %s）\n", pid, logPath)
		return nil
	}
	hint := readLastLogHint(logPath)
	msg := "后台代理启动超时且未就绪，请查看日志：" + logPath
	if hint != "" {
		msg = "启动未就绪：" + hint + "（详情见 " + logPath + "）"
	}
	showDesktopErrorAlert("PurrCat 电脑代理启动失败", msg)
	return fmt.Errorf("%s", msg)
}
