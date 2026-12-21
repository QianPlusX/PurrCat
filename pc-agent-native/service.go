package main

import (
	"bytes"
	"encoding/xml"
	"fmt"
	"os"
	"os/exec"
	"os/user"
	"path/filepath"
	"runtime"
	"strings"
	"sync"
	"time"
	"unicode/utf16"
)

var (
	autostartCacheMu   sync.Mutex
	autostartCachedVal bool
	autostartCachedAt  time.Time
)

func setAutostartCache(val bool) {
	autostartCacheMu.Lock()
	autostartCachedVal = val
	autostartCachedAt = time.Now()
	autostartCacheMu.Unlock()
}

const (
	winTaskName         = "GaliaisDesktopAgent"
	winRunRegKey        = `HKCU\Software\Microsoft\Windows\CurrentVersion\Run`
	winRunRegValueName  = "GaliaisDesktopAgent"
	macLaunchAgentLabel = "com.galiais.desktop"
	linuxServiceName       = "purrcat-desktop.service"
	linuxDesktopFile       = "purrcat-desktop.desktop"
	linuxLegacyServiceName = "galiais-desktop.service"
	linuxLegacyDesktopFile = "galiais-desktop.desktop"
)

var linuxLegacyServices = []string{
	"galiais-desktop.service",
	"galiais-pc-agent.service",
	"solbraid-desktop.service",
}

var linuxLegacyDesktopFiles = []string{
	"galiais-desktop.desktop",
	"galiais-pc-agent.desktop",
	"solbraid-desktop.desktop",
}

func stopLinuxUserUnits(includeCurrent bool) {
	if runtime.GOOS != "linux" {
		return
	}
	if _, err := exec.LookPath("systemctl"); err != nil {
		return
	}
	for _, svc := range linuxLegacyServices {
		_ = exec.Command("systemctl", "--user", "stop", svc).Run()
		_ = exec.Command("systemctl", "--user", "reset-failed", svc).Run()
	}
	if includeCurrent {
		_ = exec.Command("systemctl", "--user", "stop", linuxServiceName).Run()
		_ = exec.Command("systemctl", "--user", "reset-failed", linuxServiceName).Run()
	}
}

type LegacyArtifactReport struct {
	Clean              bool     `json:"clean"`
	UserItems          []string `json:"userItems,omitempty"`
	SystemItems        []string `json:"systemItems,omitempty"`
	LegacyPackages     []string `json:"legacyPackages,omitempty"`
	SystemCleanCommand string   `json:"systemCleanCommand,omitempty"`
}

func isDebianPackageInstalled(pkg string) bool {
	if runtime.GOOS != "linux" {
		return false
	}
	if _, err := exec.LookPath("dpkg-query"); err != nil {
		return false
	}
	out, err := exec.Command("dpkg-query", "-W", "-f=${Status}", pkg).Output()
	if err != nil {
		return false
	}
	return strings.Contains(string(out), "install ok installed")
}

// inspectLegacyArtifacts checks for leftover Solbraid/Galiais user-level and system-level desktop
// agent files, systemd units, and Debian packages.
func inspectLegacyArtifacts(home string) LegacyArtifactReport {
	if runtime.GOOS != "linux" {
		return LegacyArtifactReport{Clean: true}
	}
	if home == "" {
		home, _ = os.UserHomeDir()
	}
	rep := LegacyArtifactReport{}

	if home != "" {
		// Legacy ~/.solbraid-pc-agent is only safe to clean once ~/.galiais-pc-agent/config.json exists.
		oldCfgDir := filepath.Join(home, previousDesktop)
		newCfgFile := filepath.Join(home, desktopDir, "config.json")
		if st, err := os.Lstat(oldCfgDir); err == nil && st.IsDir() {
			if _, err2 := os.Stat(newCfgFile); err2 == nil {
				rep.UserItems = append(rep.UserItems, oldCfgDir)
			}
		}

		unitDir := filepath.Join(home, ".config", "systemd", "user")
		for _, svc := range linuxLegacyServices {
			for _, cand := range []string{
				filepath.Join(unitDir, svc),
				filepath.Join(unitDir, "default.target.wants", svc),
				filepath.Join(unitDir, "graphical-session.target.wants", svc),
			} {
				if _, err := os.Lstat(cand); err == nil {
					rep.UserItems = append(rep.UserItems, cand)
				}
			}
		}
		// Detect shadowing user unit when packaged /usr/lib/systemd/user/purrcat-desktop.service exists.
		if _, sysErr := os.Stat("/usr/lib/systemd/user/" + linuxServiceName); sysErr == nil {
			userOverride := filepath.Join(unitDir, linuxServiceName)
			if raw, err := os.ReadFile(userOverride); err == nil && strings.Contains(string(raw), "/usr/bin/purrcat-desktop") {
				rep.UserItems = append(rep.UserItems, userOverride+"（覆盖系统单元的重复配置）")
			}
		}

		autostartDir := filepath.Join(home, ".config", "autostart")
		for _, desk := range linuxLegacyDesktopFiles {
			cand := filepath.Join(autostartDir, desk)
			if _, err := os.Lstat(cand); err == nil {
				rep.UserItems = append(rep.UserItems, cand)
			}
		}
		tmpLog := fmt.Sprintf("/tmp/solbraid-desktop-%d.log", os.Getuid())
		if _, err := os.Lstat(tmpLog); err == nil {
			rep.UserItems = append(rep.UserItems, tmpLog)
		}
	}

	for _, pkg := range []string{"solbraid-desktop", "galiais-desktop", "galiais-pc-agent"} {
		if isDebianPackageInstalled(pkg) {
			rep.LegacyPackages = append(rep.LegacyPackages, pkg)
		}
	}
	for _, sysPath := range []string{
		"/usr/bin/solbraid-desktop",
		"/usr/bin/solbraid-desktop-pair",
		"/usr/share/applications/solbraid-desktop.desktop",
		"/usr/lib/systemd/user/solbraid-desktop.service",
		"/etc/systemd/user/default.target.wants/solbraid-desktop.service",
		"/etc/systemd/user/graphical-session.target.wants/solbraid-desktop.service",
		"/etc/systemd/user/default.target.wants/galiais-desktop.service",
		"/etc/systemd/user/default.target.wants/galiais-pc-agent.service",
	} {
		if _, err := os.Lstat(sysPath); err == nil {
			rep.SystemItems = append(rep.SystemItems, sysPath)
		}
	}

	if len(rep.LegacyPackages) > 0 {
		rep.SystemCleanCommand = "sudo apt purge -y " + strings.Join(rep.LegacyPackages, " ")
	} else if len(rep.SystemItems) > 0 {
		var wants []string
		for _, p := range rep.SystemItems {
			if strings.HasPrefix(p, "/etc/systemd/user/") {
				wants = append(wants, p)
			}
		}
		if len(wants) > 0 {
			rep.SystemCleanCommand = "sudo rm -f " + strings.Join(wants, " ")
		}
	}

	rep.Clean = len(rep.UserItems) == 0 && len(rep.SystemItems) == 0 && len(rep.LegacyPackages) == 0
	return rep
}

// cleanupUserLegacyArtifacts safely removes user-owned legacy Solbraid/Galiais units, autostart
// entries, temp logs, duplicate user-unit overrides, and already-migrated ~/.solbraid-pc-agent.
func cleanupUserLegacyArtifacts(home string) ([]string, error) {
	if runtime.GOOS != "linux" {
		return nil, nil
	}
	if home == "" {
		var err error
		home, err = os.UserHomeDir()
		if err != nil || home == "" {
			return nil, err
		}
	}
	var cleaned []string
	hasSystemctl := false
	if _, err := exec.LookPath("systemctl"); err == nil {
		hasSystemctl = true
	}

	unitDir := filepath.Join(home, ".config", "systemd", "user")
	for _, svc := range linuxLegacyServices {
		if hasSystemctl {
			_ = exec.Command("systemctl", "--user", "disable", "--now", svc).Run()
			_ = exec.Command("systemctl", "--user", "reset-failed", svc).Run()
		}
		for _, cand := range []string{
			filepath.Join(unitDir, svc),
			filepath.Join(unitDir, "default.target.wants", svc),
			filepath.Join(unitDir, "graphical-session.target.wants", svc),
		} {
			if _, err := os.Lstat(cand); err == nil {
				if os.Remove(cand) == nil {
					cleaned = append(cleaned, cand)
				}
			}
		}
	}

	// Clean redundant user-level override of purrcat-desktop.service if packaged unit exists.
	if _, sysErr := os.Stat("/usr/lib/systemd/user/" + linuxServiceName); sysErr == nil {
		userOverride := filepath.Join(unitDir, linuxServiceName)
		if raw, err := os.ReadFile(userOverride); err == nil && strings.Contains(string(raw), "/usr/bin/purrcat-desktop") {
			wasEnabled := hasSystemctl && exec.Command("systemctl", "--user", "is-enabled", "--quiet", linuxServiceName).Run() == nil
			if hasSystemctl {
				_ = exec.Command("systemctl", "--user", "disable", linuxServiceName).Run()
			}
			_ = os.Remove(filepath.Join(unitDir, "default.target.wants", linuxServiceName))
			if os.Remove(userOverride) == nil {
				cleaned = append(cleaned, userOverride)
			}
			if hasSystemctl {
				_ = exec.Command("systemctl", "--user", "daemon-reload").Run()
				_ = exec.Command("systemctl", "--user", "reset-failed", linuxServiceName).Run()
				if wasEnabled {
					_ = exec.Command("systemctl", "--user", "enable", linuxServiceName).Run()
				}
			}
		}
	}

	autostartDir := filepath.Join(home, ".config", "autostart")
	for _, desk := range linuxLegacyDesktopFiles {
		cand := filepath.Join(autostartDir, desk)
		if _, err := os.Lstat(cand); err == nil {
			if os.Remove(cand) == nil {
				cleaned = append(cleaned, cand)
			}
		}
	}

	tmpLog := fmt.Sprintf("/tmp/solbraid-desktop-%d.log", os.Getuid())
	if _, err := os.Lstat(tmpLog); err == nil {
		if os.Remove(tmpLog) == nil {
			cleaned = append(cleaned, tmpLog)
		}
	}

	// Only remove ~/.solbraid-pc-agent if it's a real directory (not a symlink) and migration already succeeded.
	oldCfgDir := filepath.Join(home, previousDesktop)
	newCfgFile := filepath.Join(home, desktopDir, "config.json")
	if st, err := os.Lstat(oldCfgDir); err == nil && st.IsDir() && st.Mode()&os.ModeSymlink == 0 {
		if _, err2 := os.Stat(newCfgFile); err2 == nil {
			if os.RemoveAll(oldCfgDir) == nil {
				cleaned = append(cleaned, oldCfgDir)
			}
		}
	}

	if hasSystemctl {
		_ = exec.Command("systemctl", "--user", "daemon-reload").Run()
	}
	setAutostartCache(probeAutostartInstalled())
	return cleaned, nil
}

func xmlEscape(s string) string {
	var b bytes.Buffer
	_ = xml.EscapeText(&b, []byte(s))
	return b.String()
}

// buildAutostartArgs constructs non-secret CLI arguments for login autostart services.
// Secrets (token, relaySecret) are ALWAYS loaded from 0600 config.json and never placed on command lines.
func buildAutostartArgs(cfg *AgentConfig, targetOS string) []string {
	args := []string{
		"--host", cfg.Host,
		"--port", fmt.Sprintf("%d", cfg.Port),
		"--permission", cfg.PermissionLevel,
	}
	if targetOS == "windows" || targetOS == "linux" {
		args = append(args, "--tray")
	}
	if cfg.AutoTLS || cfg.TLS {
		args = append(args, "--auto-tls")
	}
	if cfg.RelayURL != "" {
		args = append(args, "--relay", cfg.RelayURL, "--pair-id", cfg.PairID)
	}
	if cfg.DisableDiscover {
		args = append(args, "--no-discovery")
	}
	if cfg.DisableUsbWatch {
		args = append(args, "--no-usb-watch")
	}
	return args
}

func quoteWindowsArg(a string) string {
	if a == "" {
		return `""`
	}
	if !strings.ContainsAny(a, " \t\"") {
		return a
	}
	return `"` + strings.ReplaceAll(a, `"`, `\"`) + `"`
}

func encodeUTF16LEWithBOM(s string) []byte {
	u16 := utf16.Encode([]rune(s))
	buf := make([]byte, 2+len(u16)*2)
	buf[0] = 0xFF
	buf[1] = 0xFE
	for i, v := range u16 {
		buf[2+i*2] = byte(v)
		buf[2+i*2+1] = byte(v >> 8)
	}
	return buf
}

func buildWindowsTaskXML(exe string, args []string) string {
	argParts := make([]string, 0, len(args))
	for _, a := range args {
		argParts = append(argParts, quoteWindowsArg(a))
	}
	argLine := strings.Join(argParts, " ")
	workDir := filepath.Dir(exe)
	userIDTag := ""
	if u, err := user.Current(); err == nil {
		id := strings.TrimSpace(u.Uid)
		if id == "" {
			id = strings.TrimSpace(u.Username)
		}
		if id != "" {
			userIDTag = fmt.Sprintf("\n      <UserId>%s</UserId>", xmlEscape(id))
		}
	}
	return fmt.Sprintf(`<?xml version="1.0" encoding="UTF-16"?>
<Task version="1.2" xmlns="http://schemas.microsoft.com/windows/2004/02/mit/task">
  <RegistrationInfo>
    <Description>PurrCat Native Desktop Computer Use Agent (Background Tray + Auto USB Recognition)</Description>
  </RegistrationInfo>
  <Triggers>
    <LogonTrigger>
      <Enabled>true</Enabled>%s
    </LogonTrigger>
  </Triggers>
  <Principals>
    <Principal id="Author">%s
      <LogonType>InteractiveToken</LogonType>
      <RunLevel>LeastPrivilege</RunLevel>
    </Principal>
  </Principals>
  <Settings>
    <MultipleInstancesPolicy>IgnoreNew</MultipleInstancesPolicy>
    <DisallowStartIfOnBatteries>false</DisallowStartIfOnBatteries>
    <StopIfGoingOnBatteries>false</StopIfGoingOnBatteries>
    <AllowHardTerminate>true</AllowHardTerminate>
    <StartWhenAvailable>true</StartWhenAvailable>
    <RunOnlyIfNetworkAvailable>false</RunOnlyIfNetworkAvailable>
    <AllowStartOnDemand>true</AllowStartOnDemand>
    <Enabled>true</Enabled>
    <Hidden>true</Hidden>
    <RunOnlyIfIdle>false</RunOnlyIfIdle>
    <ExecutionTimeLimit>PT0S</ExecutionTimeLimit>
    <Priority>7</Priority>
    <RestartOnFailure>
      <Interval>PT1M</Interval>
      <Count>3</Count>
    </RestartOnFailure>
  </Settings>
  <Actions Context="Author">
    <Exec>
      <Command>%s</Command>
      <Arguments>%s</Arguments>
      <WorkingDirectory>%s</WorkingDirectory>
    </Exec>
  </Actions>
</Task>
`, userIDTag, userIDTag, xmlEscape(exe), xmlEscape(argLine), xmlEscape(workDir))
}

// isAutostartInstalled reports whether login autostart is currently enabled on this OS.
// Cached in memory for 60s so hot endpoints (/health, agent/ping) never spawn schtasks.exe per request.
func isAutostartInstalled() bool {
	autostartCacheMu.Lock()
	if !autostartCachedAt.IsZero() && time.Since(autostartCachedAt) < 60*time.Second {
		val := autostartCachedVal
		autostartCacheMu.Unlock()
		return val
	}
	autostartCacheMu.Unlock()

	val := probeAutostartInstalled()
	setAutostartCache(val)
	return val
}

func probeAutostartInstalled() bool {
	switch runtime.GOOS {
	case "windows":
		cmd := exec.Command("schtasks.exe", "/Query", "/TN", winTaskName)
		configureHiddenCmd(cmd)
		if cmd.Run() == nil {
			return true
		}
		reg := exec.Command("reg.exe", "query", winRunRegKey, "/v", winRunRegValueName)
		configureHiddenCmd(reg)
		return reg.Run() == nil

	case "darwin":
		home, _ := os.UserHomeDir()
		plist := filepath.Join(home, "Library", "LaunchAgents", macLaunchAgentLabel+".plist")
		_, err := os.Stat(plist)
		return err == nil

	default:
		home, _ := os.UserHomeDir()
		if _, err := exec.LookPath("systemctl"); err == nil {
			if exec.Command("systemctl", "--user", "is-enabled", "--quiet", linuxServiceName).Run() == nil {
				return true
			}
		} else {
			if _, err := os.Stat(filepath.Join(home, ".config", "systemd", "user", linuxServiceName)); err == nil {
				return true
			}
		}
		if _, err := os.Stat(filepath.Join(home, ".config", "autostart", linuxDesktopFile)); err == nil {
			return true
		}
		return false
	}
}

// manageAutostartService installs or removes OS-native login autostart for purrcat-desktop.
func manageAutostartService(action string, cfg *AgentConfig) error {
	return manageAutostartServiceOpts(action, cfg, true)
}

// manageAutostartServiceOpts installs or removes login autostart. When startNow is false
// (e.g. toggled from inside an already-running Sol Console), Linux systemd units are enabled
// or disabled without `--now` so systemd never spawns a competing duplicate process or kills
// the active session.
func manageAutostartServiceOpts(action string, cfg *AgentConfig, startNow bool) error {
	exe, err := os.Executable()
	if err != nil {
		return err
	}
	exe, _ = filepath.Abs(exe)
	args := buildAutostartArgs(cfg, runtime.GOOS)

	switch runtime.GOOS {
	case "windows":
		if action == "uninstall" {
			delTask := exec.Command("schtasks.exe", "/Delete", "/TN", winTaskName, "/F")
			configureHiddenCmd(delTask)
			errTask := delTask.Run()

			delReg := exec.Command("reg.exe", "delete", winRunRegKey, "/v", winRunRegValueName, "/f")
			configureHiddenCmd(delReg)
			errReg := delReg.Run()

			if errTask != nil && errReg != nil {
				return fmt.Errorf("未找到已注册的 Windows 开机自启项")
			}
			setAutostartCache(false)
			fmt.Println("已卸载 Windows 开机自启任务")
			return nil
		}

		// Preferred: Scheduled Task XML (hidden window, runs on battery, auto-restarts on failure, no UAC prompt).
		tmpXML := filepath.Join(os.TempDir(), "galiais-desktop-task.xml")
		xmlContent := buildWindowsTaskXML(exe, args)
		taskErr := os.WriteFile(tmpXML, encodeUTF16LEWithBOM(xmlContent), 0o600)
		if taskErr == nil {
			defer os.Remove(tmpXML)
			createCmd := exec.Command("schtasks.exe", "/Create", "/TN", winTaskName, "/XML", tmpXML, "/F")
			configureHiddenCmd(createCmd)
			taskErr = createCmd.Run()
		}
		quoted := make([]string, 0, len(args)+1)
		quoted = append(quoted, quoteWindowsArg(exe))
		for _, a := range args {
			quoted = append(quoted, quoteWindowsArg(a))
		}
		fullCmdLine := strings.Join(quoted, " ")
		if taskErr != nil {
			// Second choice: standard non-elevated per-user ONLOGON scheduled task via /TR.
			onLogonCmd := exec.Command("schtasks.exe", "/Create", "/TN", winTaskName, "/TR", fullCmdLine, "/SC", "ONLOGON", "/F")
			configureHiddenCmd(onLogonCmd)
			taskErr = onLogonCmd.Run()
		}
		if taskErr != nil {
			// Fallback: HKCU Run registry key (works even if Task Scheduler service is restricted).
			regCmd := exec.Command("reg.exe", "add", winRunRegKey, "/v", winRunRegValueName, "/t", "REG_SZ", "/d", fullCmdLine, "/f")
			configureHiddenCmd(regCmd)
			if regErr := regCmd.Run(); regErr != nil {
				return fmt.Errorf("注册 Windows 自启失败。schtasks 返回 %v，reg 返回 %v", taskErr, regErr)
			}
			setAutostartCache(true)
			fmt.Printf("已通过注册表安装 Windows 开机自启项: %s\n", winRunRegValueName)
			return nil
		}
		// Remove legacy HKCU Run duplicate if Scheduled Task succeeded cleanly.
		cleanReg := exec.Command("reg.exe", "delete", winRunRegKey, "/v", winRunRegValueName, "/f")
		configureHiddenCmd(cleanReg)
		_ = cleanReg.Run()
		setAutostartCache(true)
		fmt.Printf("已设置 Windows 登录后自动在托盘运行 · %s\n", winTaskName)
		return nil

	case "darwin":
		home, _ := os.UserHomeDir()
		plistDir := filepath.Join(home, "Library", "LaunchAgents")
		plist := filepath.Join(plistDir, macLaunchAgentLabel+".plist")
		logPath := filepath.Join(home, ".galiais-pc-agent", "agent.log")
		if action == "uninstall" {
			_ = exec.Command("launchctl", "unload", plist).Run()
			_ = os.Remove(plist)
			fmt.Println("已卸载 macOS LaunchAgent")
			return nil
		}
		_ = os.MkdirAll(plistDir, 0o755)
		_ = os.MkdirAll(filepath.Dir(logPath), 0o700)
		var xmlArgs strings.Builder
		xmlArgs.WriteString(fmt.Sprintf("    <string>%s</string>\n", xmlEscape(exe)))
		for _, a := range args {
			xmlArgs.WriteString(fmt.Sprintf("    <string>%s</string>\n", xmlEscape(a)))
		}
		content := fmt.Sprintf(`<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0"><dict>
  <key>Label</key><string>%s</string>
  <key>ProgramArguments</key><array>
%s  </array>
  <key>RunAtLoad</key><true/>
  <key>KeepAlive</key><true/>
  <key>ProcessType</key><string>Background</string>
  <key>StandardOutPath</key><string>%s</string>
  <key>StandardErrorPath</key><string>%s</string>
</dict></plist>
`, macLaunchAgentLabel, xmlArgs.String(), xmlEscape(logPath), xmlEscape(logPath))
		if err := os.WriteFile(plist, []byte(content), 0o600); err != nil {
			return err
		}
		_ = exec.Command("launchctl", "unload", plist).Run()
		if err := exec.Command("launchctl", "load", "-w", plist).Run(); err != nil {
			return err
		}
		fmt.Printf("已安装并启动 macOS LaunchAgent: %s\n", plist)
		return nil

	default:
		home, _ := os.UserHomeDir()
		unitDir := filepath.Join(home, ".config", "systemd", "user")
		unit := filepath.Join(unitDir, linuxServiceName)
		autostartDir := filepath.Join(home, ".config", "autostart")
		desktopPath := filepath.Join(autostartDir, linuxDesktopFile)
		if action == "uninstall" {
			if startNow {
				_ = exec.Command("systemctl", "--user", "disable", "--now", linuxServiceName).Run()
			} else {
				_ = exec.Command("systemctl", "--user", "disable", linuxServiceName).Run()
				// If a stale systemd unit was crash-looping in activating/failed state, stop & clear it without touching our detached process.
				if out, err := exec.Command("systemctl", "--user", "is-active", linuxServiceName).Output(); err == nil || strings.TrimSpace(string(out)) == "activating" || strings.TrimSpace(string(out)) == "failed" {
					state := strings.TrimSpace(string(out))
					if state == "activating" || state == "failed" {
						_ = exec.Command("systemctl", "--user", "stop", linuxServiceName).Run()
					}
				}
			}
			_ = exec.Command("systemctl", "--user", "reset-failed", linuxServiceName).Run()
			_ = os.Remove(unit)
			_ = os.Remove(filepath.Join(unitDir, "default.target.wants", linuxServiceName))
			_ = os.Remove(filepath.Join(unitDir, "graphical-session.target.wants", linuxServiceName))
			_ = os.Remove(desktopPath)
			for _, svc := range linuxLegacyServices {
				_ = exec.Command("systemctl", "--user", "disable", "--now", svc).Run()
				_ = exec.Command("systemctl", "--user", "reset-failed", svc).Run()
				_ = os.Remove(filepath.Join(unitDir, svc))
				_ = os.Remove(filepath.Join(unitDir, "default.target.wants", svc))
				_ = os.Remove(filepath.Join(unitDir, "graphical-session.target.wants", svc))
			}
			for _, desk := range linuxLegacyDesktopFiles {
				_ = os.Remove(filepath.Join(autostartDir, desk))
			}
			_ = exec.Command("systemctl", "--user", "daemon-reload").Run()
			setAutostartCache(false)
			fmt.Println("已卸载 Linux 开机自启服务")
			return nil
		}
		// Clean up all legacy galiais/solbraid units & autostart entries so two services never race for port 29840.
		for _, svc := range linuxLegacyServices {
			_ = exec.Command("systemctl", "--user", "disable", "--now", svc).Run()
			_ = exec.Command("systemctl", "--user", "reset-failed", svc).Run()
			_ = os.Remove(filepath.Join(unitDir, svc))
			_ = os.Remove(filepath.Join(unitDir, "default.target.wants", svc))
			_ = os.Remove(filepath.Join(unitDir, "graphical-session.target.wants", svc))
		}
		for _, desk := range linuxLegacyDesktopFiles {
			_ = os.Remove(filepath.Join(autostartDir, desk))
		}

		execLine := fmt.Sprintf(`"%s"`, exe)
		for _, a := range args {
			execLine += fmt.Sprintf(` "%s"`, a)
		}

		// Prefer the packaged /usr/lib/systemd/user/purrcat-desktop.service when installed at /usr/bin/purrcat-desktop
		// so there is never a stale shadowing copy in ~/.config/systemd/user/.
		usePackagedUnit := exe == "/usr/bin/purrcat-desktop"
		if usePackagedUnit {
			if _, err := os.Stat("/usr/lib/systemd/user/" + linuxServiceName); err != nil {
				usePackagedUnit = false
			}
		}
		if usePackagedUnit {
			_ = os.Remove(unit)
			_ = os.Remove(filepath.Join(unitDir, "default.target.wants", linuxServiceName))
		} else {
			_ = os.MkdirAll(unitDir, 0o755)
			unitText := fmt.Sprintf(`[Unit]
Description=PurrCat Desktop Agent (Sol Linux S0/S1)
After=graphical-session.target network-online.target
PartOf=graphical-session.target

[Service]
Type=simple
ExecStart=%s
Restart=on-failure
RestartSec=3

[Install]
WantedBy=graphical-session.target
`, execLine)
			if err := os.WriteFile(unit, []byte(unitText), 0o600); err != nil {
				return err
			}
		}

		_ = exec.Command("systemctl", "--user", "daemon-reload").Run()
		_ = exec.Command("systemctl", "--user", "reset-failed", linuxServiceName).Run()
		enableArgs := []string{"--user", "enable", linuxServiceName}
		if startNow {
			enableArgs = []string{"--user", "enable", "--now", linuxServiceName}
		}
		if err := exec.Command("systemctl", enableArgs...).Run(); err == nil {
			_ = os.Remove(desktopPath)
			setAutostartCache(true)
			if usePackagedUnit {
				fmt.Printf("已启用 Linux systemd 服务: /usr/lib/systemd/user/%s\n", linuxServiceName)
			} else {
				fmt.Printf("已安装并启用 Linux systemd 服务: %s\n", unit)
			}
			return nil
		}

		// XDG Desktop Autostart fallback (e.g., WSL / non-systemd desktop sessions).
		_ = os.MkdirAll(autostartDir, 0o755)
		desktopText := fmt.Sprintf(`[Desktop Entry]
Type=Application
Name=PurrCat Desktop Agent
Comment=PurrCat Computer Use Background Agent
Exec=%s
Terminal=false
Hidden=false
NoDisplay=true
X-GNOME-Autostart-enabled=true
`, execLine)
		if err := os.WriteFile(desktopPath, []byte(desktopText), 0o600); err != nil {
			return err
		}
		setAutostartCache(true)
		fmt.Printf("已写入 XDG 登录自启配置: %s\n", desktopPath)
		return nil
	}
}
