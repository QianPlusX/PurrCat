//go:build !windows

package main

import (
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"strconv"
	"strings"
	"syscall"
)

func configureHiddenCmd(cmd *exec.Cmd) {
	// No hidden console flag needed on Unix.
}

func attachParentConsoleIfCLI() {
	// Unix binaries always inherit stdio directly.
}

func startDetachedSelf(exe string, args []string, logFile string) (int, error) {
	cmd := exec.Command(exe, args...)
	cmd.SysProcAttr = &syscall.SysProcAttr{
		Setsid: true,
	}
	if devNull, err := os.OpenFile(os.DevNull, os.O_RDONLY, 0); err == nil {
		cmd.Stdin = devNull
		defer devNull.Close()
	}
	if logFile != "" {
		if f, err := openBoundedLogFile(logFile); err == nil {
			cmd.Stdout = f
			cmd.Stderr = f
			defer f.Close()
		}
	}
	if err := cmd.Start(); err != nil {
		return 0, err
	}
	pid := cmd.Process.Pid
	_ = cmd.Process.Release()
	return pid, nil
}

func isProcessAlive(pid int) bool {
	if pid <= 0 {
		return false
	}
	err := syscall.Kill(pid, 0)
	if err != nil && err != syscall.EPERM {
		return false
	}
	if runtime.GOOS == "linux" {
		if raw, err := os.ReadFile(fmt.Sprintf("/proc/%d/stat", pid)); err == nil {
			s := string(raw)
			if idx := strings.LastIndex(s, ")"); idx > 0 && idx+2 < len(s) {
				state := s[idx+2]
				if state == 'Z' || state == 'X' {
					return false
				}
			}
		}
	}
	return true
}

// childProcessExited non-blockingly reaps a direct child if it has already exited.
func childProcessExited(pid int) bool {
	if pid <= 0 {
		return true
	}
	var ws syscall.WaitStatus
	wpid, err := syscall.Wait4(pid, &ws, syscall.WNOHANG, nil)
	if err == nil && wpid == pid {
		return true
	}
	return !isProcessAlive(pid)
}

func terminateProcessByPID(pid int) error {
	if pid <= 0 {
		return fmt.Errorf("无效 PID: %d", pid)
	}
	return syscall.Kill(pid, syscall.SIGTERM)
}

func isStandaloneDoubleClick() bool {
	return false
}

func setConsoleVisible(visible bool) {
	// No-op on Unix.
}

func openDirectoryInShell(dir string) {
	if dir == "" {
		return
	}
	_ = os.MkdirAll(dir, 0o700)
	if runtime.GOOS == "darwin" {
		_ = exec.Command("open", dir).Start()
	} else {
		_ = exec.Command("xdg-open", dir).Start()
	}
}

func openURLInBrowser(rawURL string) {
	_ = openURLInBrowserErr(rawURL)
}

func openURLInBrowserErr(rawURL string) error {
	if rawURL == "" {
		return fmt.Errorf("empty URL")
	}
	if runtime.GOOS == "darwin" {
		return exec.Command("open", rawURL).Start()
	}
	if os.Getenv("DISPLAY") == "" && os.Getenv("WAYLAND_DISPLAY") == "" {
		return fmt.Errorf("未检测到图形显示会话（DISPLAY / WAYLAND_DISPLAY）")
	}
	candidates := [][]string{
		{"xdg-open", rawURL},
		{"gio", "open", rawURL},
		{"sensible-browser", rawURL},
		{"x-www-browser", rawURL},
		{"microsoft-edge", rawURL},
		{"microsoft-edge-stable", rawURL},
		{"firefox", rawURL},
		{"google-chrome", rawURL},
		{"chromium", rawURL},
		{"chromium-browser", rawURL},
		{"brave-browser", rawURL},
	}
	var lastErr error
	for _, argv := range candidates {
		bin, err := exec.LookPath(argv[0])
		if err != nil || bin == "" {
			continue
		}
		cmd := exec.Command(bin, argv[1:]...)
		if err := cmd.Start(); err == nil {
			go func() { _ = cmd.Wait() }()
			return nil
		} else {
			lastErr = err
		}
	}
	if lastErr != nil {
		return lastErr
	}
	return fmt.Errorf("未找到可用的浏览器打开工具（xdg-open / gio / firefox / chromium）")
}

// stopOwnLegacyAgentProcesses gracefully sends SIGTERM to older PurrCat/Galiais/Solbraid
// desktop agent processes owned strictly by the current UID (never touching unrelated processes
// or our own PID/PPID). Only called after /health or /usb-hello confirms a legacy agent occupies the port.
func stopOwnLegacyAgentProcesses() []int {
	if runtime.GOOS != "linux" {
		return nil
	}
	entries, err := os.ReadDir("/proc")
	if err != nil {
		return nil
	}
	myUID := uint32(os.Getuid())
	selfPID := os.Getpid()
	parentPID := os.Getppid()
	var stopped []int
	for _, entry := range entries {
		if !entry.IsDir() {
			continue
		}
		pid, err := strconv.Atoi(entry.Name())
		if err != nil || pid <= 1 || pid == selfPID || pid == parentPID {
			continue
		}
		procPath := filepath.Join("/proc", entry.Name())
		info, err := os.Stat(procPath)
		if err != nil {
			continue
		}
		st, ok := info.Sys().(*syscall.Stat_t)
		if !ok || st.Uid != myUID {
			continue
		}
		rawCmd, err := os.ReadFile(filepath.Join(procPath, "cmdline"))
		if err != nil || len(rawCmd) == 0 {
			continue
		}
		args := strings.Split(strings.TrimRight(string(rawCmd), "\x00"), "\x00")
		if !isLegacyDesktopAgentCmdline(args) {
			continue
		}
		if syscall.Kill(pid, syscall.SIGTERM) == nil {
			stopped = append(stopped, pid)
		}
	}
	return stopped
}

func isLegacyDesktopAgentCmdline(args []string) bool {
	if len(args) == 0 {
		return false
	}
	base0 := strings.ToLower(filepath.Base(args[0]))
	if base0 == "galiais-desktop" || base0 == "solbraid-desktop" || base0 == "purrcat-desktop" {
		for _, a := range args[1:] {
			if a == "--open-or-start" || a == "--stop" || a == "--status" || a == "--version" || a == "--cleanup-legacy" {
				return false
			}
		}
		return true
	}
	for _, a := range args {
		low := strings.ToLower(a)
		if strings.HasSuffix(low, "/galiais-pc-agent.mjs") || low == "galiais-pc-agent.mjs" ||
			strings.HasSuffix(low, "/solbraid-pc-agent.mjs") || low == "solbraid-pc-agent.mjs" {
			return true
		}
	}
	return false
}

func showDesktopErrorAlert(title, body string) {
	if title == "" && body == "" {
		return
	}
	if os.Getenv("PURRCAT_NO_ERROR_DIALOG") == "1" {
		return
	}
	_ = sendDesktopNotification(title, body)
	if runtime.GOOS != "linux" || (os.Getenv("DISPLAY") == "" && os.Getenv("WAYLAND_DISPLAY") == "") {
		return
	}
	if bin, err := exec.LookPath("zenity"); err == nil && bin != "" {
		_ = exec.Command(bin, "--error", "--title", title, "--text", body, "--width=420").Start()
		return
	}
	if bin, err := exec.LookPath("kdialog"); err == nil && bin != "" {
		_ = exec.Command(bin, "--title", title, "--error", body).Start()
	}
}
