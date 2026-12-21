package main

import (
	"bufio"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"fmt"
	"net/url"
	"os"
	"os/exec"
	"os/user"
	"path/filepath"
	"runtime"
	"strings"
	"sync"
	"time"
)

type LocalAgentInfo struct {
	ID        string `json:"id"`
	Name      string `json:"name"`
	Installed bool   `json:"installed"`
	Binary    string `json:"binary,omitempty"`
	Version   string `json:"version,omitempty"`
	SshURI    string `json:"sshUri,omitempty"`
	SshQrSvg  string `json:"sshQrSvg,omitempty"`
}

type CodexWsBridgeState struct {
	Running     bool     `json:"running"`
	Mode        string   `json:"mode"` // "lan" | "usb"
	Port        int      `json:"port"`
	ListenURL   string   `json:"listenUrl,omitempty"`
	ConnectURL  string   `json:"connectUrl,omitempty"`
	QrSvg       string   `json:"qrSvg,omitempty"`
	PID         int      `json:"pid,omitempty"`
	StartedAt   int64    `json:"startedAt,omitempty"`
	Error       string   `json:"error,omitempty"`
	UsbReversed bool     `json:"usbReversed,omitempty"`
	Logs        []string `json:"logs,omitempty"`
}

type AgentBridgeSnapshot struct {
	Agents      []LocalAgentInfo   `json:"agents"`
	SshDetected bool               `json:"sshDetected"`
	DefaultCwd  string             `json:"defaultCwd"`
	CodexBridge CodexWsBridgeState `json:"codexBridge"`
}

// AgentBridgeManager discovers local coding CLIs (Codex / Claude / Antigravity)
// and manages an optional direct Codex app-server WebSocket bridge for 1-scan PurrCat pairing.
type AgentBridgeManager struct {
	mu          sync.Mutex
	cmd         *exec.Cmd
	cancel      context.CancelFunc
	mode        string
	port        int
	token       string
	listenURL   string
	startedAt   int64
	lastErr     string
	usbReversed bool
	logs        []string

	scanMu        sync.Mutex
	scannedAgents []LocalAgentInfo
	scannedSSH    bool
	scannedAt     time.Time
}

func newAgentBridgeManager() *AgentBridgeManager {
	return &AgentBridgeManager{mode: "lan", port: 4500}
}

func resolveBinaryWithFallbacks(names ...string) string {
	for _, name := range names {
		if p, err := exec.LookPath(name); err == nil && p != "" {
			return p
		}
	}
	home, _ := os.UserHomeDir()
	if home == "" {
		return ""
	}
	extraDirs := []string{
		filepath.Join(home, ".local", "bin"),
		filepath.Join(home, ".npm-global", "bin"),
		filepath.Join(home, ".cargo", "bin"),
		"/usr/local/bin",
	}
	for _, dir := range extraDirs {
		for _, name := range names {
			cand := filepath.Join(dir, name)
			if st, err := os.Stat(cand); err == nil && !st.IsDir() {
				return cand
			}
		}
	}
	return ""
}

func probeBinaryVersion(bin string) string {
	if bin == "" {
		return ""
	}
	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
	defer cancel()
	out, err := exec.CommandContext(ctx, bin, "--version").CombinedOutput()
	if err != nil {
		return ""
	}
	line := strings.TrimSpace(strings.Split(strings.ReplaceAll(string(out), "\r\n", "\n"), "\n")[0])
	if len(line) > 80 {
		line = line[:80]
	}
	return line
}

func currentUsername() string {
	if u, err := user.Current(); err == nil && strings.TrimSpace(u.Username) != "" {
		return strings.TrimSpace(u.Username)
	}
	if u := strings.TrimSpace(os.Getenv("USER")); u != "" {
		return u
	}
	return strings.TrimSpace(os.Getenv("USERNAME"))
}

func buildSshQuickURI(engine, userName, lanIP, cwd string) string {
	if lanIP == "" {
		return ""
	}
	u := &url.URL{
		Scheme: "ssh",
		Host:   lanIP + ":22",
	}
	if userName != "" {
		u.User = url.User(userName)
	}
	if strings.HasPrefix(cwd, "/") {
		u.Path = cwd
	}
	q := url.Values{}
	q.Set("engine", engine)
	u.RawQuery = q.Encode()
	return u.String()
}

func (m *AgentBridgeManager) scanInstalledAgents(force bool) ([]LocalAgentInfo, bool) {
	m.scanMu.Lock()
	if !force && !m.scannedAt.IsZero() && time.Since(m.scannedAt) < 60*time.Second {
		agentsCopy := append([]LocalAgentInfo(nil), m.scannedAgents...)
		sshCopy := m.scannedSSH
		m.scanMu.Unlock()
		return agentsCopy, sshCopy
	}
	m.scanMu.Unlock()

	sshBin := resolveBinaryWithFallbacks("sshd")
	sshDetected := sshBin != ""
	if !sshDetected && runtime.GOOS == "linux" {
		if _, err := os.Stat("/usr/sbin/sshd"); err == nil {
			sshDetected = true
		}
	}

	specs := []struct {
		id   string
		name string
		bins []string
	}{
		{"codex", "Codex CLI", []string{"codex"}},
		{"claude", "Claude Code", []string{"claude"}},
		{"antigravity", "Antigravity CLI", []string{"agy", "antigravity"}},
	}
	agents := make([]LocalAgentInfo, 0, len(specs))
	for _, sp := range specs {
		bin := resolveBinaryWithFallbacks(sp.bins...)
		info := LocalAgentInfo{
			ID:        sp.id,
			Name:      sp.name,
			Installed: bin != "",
			Binary:    bin,
		}
		if bin != "" {
			info.Version = probeBinaryVersion(bin)
		}
		agents = append(agents, info)
	}

	m.scanMu.Lock()
	m.scannedAgents = append([]LocalAgentInfo(nil), agents...)
	m.scannedSSH = sshDetected
	m.scannedAt = time.Now()
	m.scanMu.Unlock()
	return agents, sshDetected
}

func (m *AgentBridgeManager) InstalledAgentIDs() []string {
	agents, _ := m.scanInstalledAgents(false)
	var ids []string
	for _, ag := range agents {
		if ag.Installed {
			ids = append(ids, ag.ID)
		}
	}
	return ids
}

func (m *AgentBridgeManager) Snapshot(includeSecrets bool) AgentBridgeSnapshot {
	return m.SnapshotCached(includeSecrets, false)
}

func (m *AgentBridgeManager) SnapshotCached(includeSecrets bool, forceRefresh bool) AgentBridgeSnapshot {
	home, _ := os.UserHomeDir()
	lanIP := ""
	if nets := collectNetworks(); len(nets) > 0 {
		lanIP = nets[0].Address
	}
	userName := currentUsername()
	scanned, sshDetected := m.scanInstalledAgents(forceRefresh)

	agents := make([]LocalAgentInfo, 0, len(scanned))
	for _, info := range scanned {
		if info.Installed && lanIP != "" {
			info.SshURI = buildSshQuickURI(info.ID, userName, lanIP, home)
			if includeSecrets && info.SshURI != "" {
				info.SshQrSvg = renderQRSVG(info.SshURI, info.Name+" SSH 连接二维码")
			}
		}
		agents = append(agents, info)
	}

	return AgentBridgeSnapshot{
		Agents:      agents,
		SshDetected: sshDetected,
		DefaultCwd:  home,
		CodexBridge: m.CodexState(includeSecrets),
	}
}

func (m *AgentBridgeManager) CodexState(includeSecrets bool) CodexWsBridgeState {
	m.mu.Lock()
	defer m.mu.Unlock()
	running := m.cmd != nil && m.cmd.Process != nil
	st := CodexWsBridgeState{
		Running:     running,
		Mode:        m.mode,
		Port:        m.port,
		ListenURL:   m.listenURL,
		StartedAt:   m.startedAt,
		Error:       m.lastErr,
		UsbReversed: m.usbReversed,
		Logs:        append([]string(nil), m.logs...),
	}
	if running {
		st.PID = m.cmd.Process.Pid
		if includeSecrets {
			if m.mode == "usb" {
				st.ConnectURL = fmt.Sprintf("ws://127.0.0.1:%d", m.port)
			} else {
				lanIP := "127.0.0.1"
				if nets := collectNetworks(); len(nets) > 0 {
					lanIP = nets[0].Address
				}
				st.ConnectURL = fmt.Sprintf("ws://%s:%d?token=%s", lanIP, m.port, m.token)
			}
			st.QrSvg = renderQRSVG(st.ConnectURL, "Codex 直连二维码")
		}
	}
	return st
}

func (m *AgentBridgeManager) appendLogLocked(line string) {
	line = strings.TrimSpace(line)
	if line == "" {
		return
	}
	if len(line) > 240 {
		line = line[:240]
	}
	m.logs = append(m.logs, line)
	if len(m.logs) > 24 {
		m.logs = m.logs[len(m.logs)-24:]
	}
}

// StartCodexWS launches a managed `codex app-server --listen ws://...` bridge.
// LAN mode enforces capability-token SHA-256 authentication; USB mode binds loopback only and sets up adb reverse.
func (m *AgentBridgeManager) StartCodexWS(mode string, port int) (CodexWsBridgeState, error) {
	if mode != "usb" {
		mode = "lan"
	}
	if port == 0 {
		port = 4500
	}
	if port < 1024 || port > 65535 {
		return m.CodexState(false), fmt.Errorf("端口必须在 1024..65535 之间（收到 %d）", port)
	}
	codexBin := resolveBinaryWithFallbacks("codex")
	if codexBin == "" {
		return m.CodexState(false), fmt.Errorf("未在本机找到 codex CLI，请先安装 Codex 后重试")
	}

	m.StopCodexWS()

	ctx, cancel := context.WithCancel(context.Background())
	token := ""
	listenURL := fmt.Sprintf("ws://127.0.0.1:%d", port)
	args := []string{"app-server", "--listen", listenURL}
	if mode == "lan" {
		token = randomHex(24)
		sum := sha256.Sum256([]byte(token))
		listenURL = fmt.Sprintf("ws://0.0.0.0:%d", port)
		args = []string{
			"app-server",
			"--listen", listenURL,
			"--ws-auth", "capability-token",
			"--ws-token-sha256", hex.EncodeToString(sum[:]),
		}
	}

	cmd := exec.CommandContext(ctx, codexBin, args...)
	configureHiddenCmd(cmd)
	stdout, _ := cmd.StdoutPipe()
	stderr, _ := cmd.StderrPipe()
	if err := cmd.Start(); err != nil {
		cancel()
		m.mu.Lock()
		m.lastErr = err.Error()
		m.mu.Unlock()
		return m.CodexState(false), fmt.Errorf("启动 codex app-server 失败：%w", err)
	}

	usbReversed := false
	if mode == "usb" {
		if adbBin, err := exec.LookPath("adb"); err == nil && adbBin != "" {
			revCtx, revCancel := context.WithTimeout(context.Background(), 3*time.Second)
			if exec.CommandContext(revCtx, adbBin, "reverse", fmt.Sprintf("tcp:%d", port), fmt.Sprintf("tcp:%d", port)).Run() == nil {
				usbReversed = true
			}
			revCancel()
		}
	}

	m.mu.Lock()
	m.cmd = cmd
	m.cancel = cancel
	m.mode = mode
	m.port = port
	m.token = token
	m.listenURL = listenURL
	m.startedAt = time.Now().UnixMilli()
	m.lastErr = ""
	m.usbReversed = usbReversed
	m.logs = nil
	m.appendLogLocked(fmt.Sprintf("已启动 %s (%s)", listenURL, mode))
	m.mu.Unlock()

	readPipe := func(pipe *bufio.Scanner) {
		for pipe.Scan() {
			m.mu.Lock()
			m.appendLogLocked(pipe.Text())
			m.mu.Unlock()
		}
	}
	if stdout != nil {
		go readPipe(bufio.NewScanner(stdout))
	}
	if stderr != nil {
		go readPipe(bufio.NewScanner(stderr))
	}
	go func(watched *exec.Cmd) {
		err := watched.Wait()
		m.mu.Lock()
		defer m.mu.Unlock()
		if m.cmd == watched {
			m.cmd = nil
			m.cancel = nil
			if err != nil && ctx.Err() == nil {
				m.lastErr = fmt.Sprintf("codex app-server 已退出：%v", err)
				m.appendLogLocked(m.lastErr)
			} else {
				m.appendLogLocked("codex app-server 已停止")
			}
		}
	}(cmd)

	return m.CodexState(true), nil
}

func (m *AgentBridgeManager) StopCodexWS() {
	m.mu.Lock()
	cmd := m.cmd
	cancel := m.cancel
	m.cmd = nil
	m.cancel = nil
	m.token = ""
	m.usbReversed = false
	m.mu.Unlock()
	if cancel != nil {
		cancel()
	}
	if cmd != nil && cmd.Process != nil {
		_ = terminateProcessByPID(cmd.Process.Pid)
	}
}
