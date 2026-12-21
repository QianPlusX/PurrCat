//go:build windows

package main

import (
	"fmt"
	"os"
	"os/exec"
	"syscall"
	"unsafe"
)

const (
	winCreateNoWindow             = 0x08000000
	winDetachedProcess            = 0x00000008
	winProcessQueryLimitedInfo    = 0x1000
	winProcessTerminate           = 0x0001
	winStillActive                = 259
)

var (
	pGetExitCodeProcess    = modKernel32.NewProc("GetExitCodeProcess")
	pGetConsoleWindow      = modKernel32.NewProc("GetConsoleWindow")
	pGetConsoleProcessList = modKernel32.NewProc("GetConsoleProcessList")
	pAttachConsole         = modKernel32.NewProc("AttachConsole")
)

// attachParentConsoleIfCLI attaches to the parent terminal console (when built with -H=windowsgui
// so background tray/Task Scheduler runs never spawn conhost.exe or WindowsTerminal.exe) if stdout
// is not already redirected to a pipe or file.
func attachParentConsoleIfCLI() {
	if st, err := os.Stdout.Stat(); err == nil && st != nil {
		return
	}
	const attachParentProcess = ^uintptr(0)
	r, _, _ := pAttachConsole.Call(attachParentProcess)
	if r == 0 {
		return
	}
	if out, err := os.OpenFile("CONOUT$", os.O_WRONLY, 0); err == nil {
		os.Stdout = out
		os.Stderr = out
	}
}

func configureHiddenCmd(cmd *exec.Cmd) {
	if cmd == nil {
		return
	}
	cmd.SysProcAttr = &syscall.SysProcAttr{
		HideWindow:    true,
		CreationFlags: winCreateNoWindow,
	}
}

func startDetachedSelf(exe string, args []string, logFile string) (int, error) {
	cmd := exec.Command(exe, args...)
	cmd.SysProcAttr = &syscall.SysProcAttr{
		HideWindow:    true,
		CreationFlags: winCreateNoWindow | winDetachedProcess,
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
	h, _, _ := pOpenProcess.Call(uintptr(winProcessQueryLimitedInfo), 0, uintptr(pid))
	if h == 0 {
		return false
	}
	defer pCloseHandle.Call(h)
	var code uint32
	r, _, _ := pGetExitCodeProcess.Call(h, uintptr(unsafe.Pointer(&code)))
	return r != 0 && code == winStillActive
}

func childProcessExited(pid int) bool {
	return !isProcessAlive(pid)
}

func stopOwnLegacyAgentProcesses() []int {
	return nil
}

func terminateProcessByPID(pid int) error {
	if pid <= 0 {
		return fmt.Errorf("无效 PID: %d", pid)
	}
	h, _, err := pOpenProcess.Call(uintptr(winProcessTerminate), 0, uintptr(pid))
	if h == 0 {
		return fmt.Errorf("无法打开进程 %d: %v", pid, err)
	}
	defer pCloseHandle.Call(h)
	r, _, err2 := pTerminateProcess.Call(h, 0)
	if r == 0 {
		return fmt.Errorf("终止进程 %d 失败: %v", pid, err2)
	}
	return nil
}

func getConsoleHwnd() uintptr {
	h, _, _ := pGetConsoleWindow.Call()
	return h
}

// isStandaloneDoubleClick returns true when Windows created a dedicated console
// solely for this executable (e.g. double-clicked in Explorer or launched via Task Scheduler).
func isStandaloneDoubleClick() bool {
	if getConsoleHwnd() == 0 {
		return true
	}
	var pids [4]uint32
	n, _, _ := pGetConsoleProcessList.Call(uintptr(unsafe.Pointer(&pids[0])), uintptr(len(pids)))
	return n <= 1
}

func setConsoleVisible(visible bool) {
	hwnd := getConsoleHwnd()
	if hwnd == 0 {
		return
	}
	const (
		swHide = 0
		swShow = 5
	)
	if visible {
		pShowWindow.Call(hwnd, swShow)
		pSetForegroundWindow.Call(hwnd)
	} else {
		pShowWindow.Call(hwnd, swHide)
	}
}

func openDirectoryInShell(dir string) {
	if dir == "" {
		return
	}
	_ = os.MkdirAll(dir, 0o700)
	cmd := exec.Command("explorer.exe", dir)
	configureHiddenCmd(cmd)
	_ = cmd.Start()
}

func openURLInBrowser(rawURL string) {
	_ = openURLInBrowserErr(rawURL)
}

func openURLInBrowserErr(rawURL string) error {
	if rawURL == "" {
		return fmt.Errorf("empty URL")
	}
	cmd := exec.Command("rundll32.exe", "url.dll,FileProtocolHandler", rawURL)
	configureHiddenCmd(cmd)
	return cmd.Start()
}

func showDesktopErrorAlert(title, body string) {
	_ = sendDesktopNotification(title, body)
}
