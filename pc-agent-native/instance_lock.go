package main

import (
	"encoding/json"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"time"
)

const maxLogFileBytes = 2 * 1024 * 1024 // 2 MiB rotation threshold

// InstanceState is persisted to ~/.galiais-pc-agent/agent.pid for single-instance protection & CLI control.
type InstanceState struct {
	PID       int    `json:"pid"`
	Host      string `json:"host"`
	Port      int    `json:"port"`
	TLS       bool   `json:"tls"`
	Tray      bool   `json:"tray"`
	Version   string `json:"version"`
	StartedAt int64  `json:"startedAt"`
}

// InstanceLock owns the single-instance PID file while the daemon is active.
type InstanceLock struct {
	pidPath string
	state   InstanceState
	owned   bool
}

func pidFilePath(cfgDir string) string {
	return filepath.Join(cfgDir, "agent.pid")
}

func logFilePath(cfgDir string) string {
	return filepath.Join(cfgDir, "agent.log")
}

func uiURLFilePath(cfgDir string) string {
	return filepath.Join(cfgDir, "ui.url")
}

func writeLocalUIURL(cfgDir, rawURL string) {
	if cfgDir == "" || rawURL == "" {
		return
	}
	_ = os.WriteFile(uiURLFilePath(cfgDir), []byte(rawURL+"\n"), 0o600)
}

func readLocalUIURL(cfgDir string) string {
	raw, err := os.ReadFile(uiURLFilePath(cfgDir))
	if err != nil {
		return ""
	}
	return strings.TrimSpace(string(raw))
}

// readInstanceState loads the persisted daemon PID info if present.
func readInstanceState(cfgDir string) (*InstanceState, error) {
	raw, err := os.ReadFile(pidFilePath(cfgDir))
	if err != nil {
		return nil, err
	}
	var st InstanceState
	if err := json.Unmarshal(raw, &st); err != nil {
		return nil, err
	}
	return &st, nil
}

// acquireInstanceLock ensures only one background desktop agent runs per config directory.
func acquireInstanceLock(cfgDir string, cfg *AgentConfig, tray bool) (*InstanceLock, error) {
	if err := os.MkdirAll(cfgDir, 0o700); err != nil {
		return nil, err
	}
	p := pidFilePath(cfgDir)
	if existing, err := readInstanceState(cfgDir); err == nil && existing.PID > 0 && existing.PID != os.Getpid() {
		if isProcessAlive(existing.PID) {
			return nil, fmt.Errorf("电脑代理已在后台运行 · PID %d · %s:%d。重启前请执行 --stop", existing.PID, existing.Host, existing.Port)
		}
		_ = os.Remove(p)
	}
	st := InstanceState{
		PID:       os.Getpid(),
		Host:      cfg.Host,
		Port:      cfg.Port,
		TLS:       cfg.TLS,
		Tray:      tray,
		Version:   agentVersion,
		StartedAt: time.Now().UnixMilli(),
	}
	lock := &InstanceLock{pidPath: p, state: st, owned: true}
	if err := lock.write(); err != nil {
		return nil, err
	}
	return lock, nil
}

func (l *InstanceLock) write() error {
	if l == nil || !l.owned {
		return nil
	}
	raw, err := json.MarshalIndent(l.state, "", "  ")
	if err != nil {
		return err
	}
	return os.WriteFile(l.pidPath, append(raw, '\n'), 0o600)
}

func (l *InstanceLock) UpdatePort(port int) {
	if l == nil || !l.owned {
		return
	}
	l.state.Port = port
	_ = l.write()
}

func (l *InstanceLock) Release() {
	if l == nil || !l.owned {
		return
	}
	l.owned = false
	// Only remove the PID file if it still points to our own PID.
	if existing, err := readInstanceState(filepath.Dir(l.pidPath)); err == nil && existing.PID == os.Getpid() {
		_ = os.Remove(l.pidPath)
		_ = os.Remove(uiURLFilePath(filepath.Dir(l.pidPath)))
	}
}

// stopRunningInstance gracefully terminates an existing background daemon if one is running.
func stopRunningInstance(cfgDir string) (bool, int, error) {
	st, err := readInstanceState(cfgDir)
	if err != nil {
		if os.IsNotExist(err) {
			return false, 0, nil
		}
		return false, 0, err
	}
	if st.PID <= 0 || !isProcessAlive(st.PID) {
		_ = os.Remove(pidFilePath(cfgDir))
		return false, st.PID, nil
	}
	if err := terminateProcessByPID(st.PID); err != nil {
		return false, st.PID, err
	}
	deadline := time.Now().Add(4 * time.Second)
	for time.Now().Before(deadline) {
		if !isProcessAlive(st.PID) {
			break
		}
		time.Sleep(120 * time.Millisecond)
	}
	_ = os.Remove(pidFilePath(cfgDir))
	return true, st.PID, nil
}

// openBoundedLogFile opens agent.log and rotates it to agent.log.old if it exceeds maxLogFileBytes.
func openBoundedLogFile(path string) (*os.File, error) {
	_ = os.MkdirAll(filepath.Dir(path), 0o700)
	if info, err := os.Stat(path); err == nil && info.Size() > maxLogFileBytes {
		_ = os.Remove(path + ".old")
		_ = os.Rename(path, path+".old")
	}
	return os.OpenFile(path, os.O_CREATE|os.O_APPEND|os.O_WRONLY, 0o600)
}
