package main

import (
	"fmt"
	"io"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
)

// 沙盒仅映射临时目录中的代理程序，不共享宿主配置、令牌或剪贴板。
func launchWindowsSandbox() error {
	if runtime.GOOS != "windows" {
		return fmt.Errorf("此选项需要 Windows Sandbox")
	}
	launcher := filepath.Join(os.Getenv("SystemRoot"), "System32", "WindowsSandbox.exe")
	if _, err := os.Stat(launcher); err != nil {
		return fmt.Errorf("请先在 Windows 可选功能中启用 Windows 沙盒：%w", err)
	}
	self, err := os.Executable()
	if err != nil {
		return err
	}
	src, err := os.Open(self)
	if err != nil {
		return err
	}
	defer src.Close()
	dir, err := os.MkdirTemp("", "galiais-workspace-")
	if err != nil {
		return err
	}
	defer os.RemoveAll(dir)
	dst, err := os.OpenFile(filepath.Join(dir, "galiais-desktop.exe"), os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0600)
	if err != nil {
		return err
	}
	_, copyErr := io.Copy(dst, src)
	closeErr := dst.Close()
	if copyErr != nil {
		return copyErr
	}
	if closeErr != nil {
		return closeErr
	}
	config := `<Configuration>
<ClipboardRedirection>Disable</ClipboardRedirection><AudioInput>Disable</AudioInput>
<PrinterRedirection>Disable</PrinterRedirection><VideoInput>Disable</VideoInput>
<MappedFolders><MappedFolder><HostFolder>` + xmlEscape(dir) + `</HostFolder>
<SandboxFolder>C:\Galiais</SandboxFolder><ReadOnly>true</ReadOnly></MappedFolder></MappedFolders>
<LogonCommand><Command>cmd.exe /d /k C:\Galiais\galiais-desktop.exe --dedicated-desktop --host 0.0.0.0 --auto-tls --permission operate</Command></LogonCommand>
</Configuration>`
	wsb := filepath.Join(dir, "Galiais.wsb")
	if err := os.WriteFile(wsb, []byte(config), 0600); err != nil {
		return err
	}
	fmt.Println("在沙盒窗口中查看配对信息，关闭沙盒窗口将结束本次桌面会话。")
	return exec.Command(launcher, wsb).Run()
}
