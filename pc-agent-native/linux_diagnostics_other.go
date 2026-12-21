//go:build !linux

package main

import "runtime"

type DiagnosticItem struct {
	ID       string `json:"id"`
	Label    string `json:"label"`
	Category string `json:"category"`
	Status   string `json:"status"`
	Detail   string `json:"detail"`
	Package  string `json:"package,omitempty"`
}

type PlatformDiagnostics struct {
	SessionType    string           `json:"sessionType"`
	DesktopEnv     string           `json:"desktopEnv"`
	Items          []DiagnosticItem `json:"items"`
	InstallCommand string           `json:"installCommand,omitempty"`
}

func invalidateDiagnosticsCache() {}

func collectPlatformDiagnosticsCached(force bool) PlatformDiagnostics {
	return collectPlatformDiagnostics()
}

func collectPlatformDiagnostics() PlatformDiagnostics {
	return PlatformDiagnostics{
		SessionType: runtime.GOOS,
		DesktopEnv:  runtime.GOOS,
		Items: []DiagnosticItem{
			{ID: "native", Label: "原生桌面后端", Category: "S0 窗口", Status: "ok", Detail: runtime.GOOS + "/" + runtime.GOARCH},
		},
	}
}
