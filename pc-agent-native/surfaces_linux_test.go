//go:build linux

package main

import (
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"testing"
)

func TestLinuxDiagnosticsSnapshot(t *testing.T) {
	report := collectPlatformDiagnostics()
	if report.SessionType == "" {
		t.Fatal("expected non-empty sessionType")
	}
	if len(report.Items) < 8 {
		t.Fatalf("expected 8 Linux S0/S1 checks, got %d", len(report.Items))
	}
	seen := map[string]bool{}
	for _, c := range report.Items {
		if c.ID == "" || c.Label == "" || c.Status == "" {
			t.Fatalf("invalid check entry: %+v", c)
		}
		seen[c.ID] = true
	}
	for _, req := range []string{"display", "screenshot", "input", "clipboard", "atspi", "tray", "notify", "adb", "legacy"} {
		if !seen[req] {
			t.Errorf("missing Linux diagnostic check %q", req)
		}
	}
	if report.InstallCommand != "" && !strings.HasPrefix(report.InstallCommand, "sudo apt update && sudo apt install -y ") {
		t.Fatalf("unexpected apt command format: %q", report.InstallCommand)
	}
}

func TestLegacyAgentCmdlineAndProbe(t *testing.T) {
	yesCases := [][]string{
		{"node", "/home/user/PurrCat/pc-agent/galiais-pc-agent.mjs", "--port", "29840"},
		{"/usr/local/bin/galiais-desktop", "--tray"},
		{"solbraid-desktop"},
		{"/usr/bin/purrcat-desktop", "--tray"},
	}
	for _, argv := range yesCases {
		if !isLegacyDesktopAgentCmdline(argv) {
			t.Errorf("expected legacy match for %v", argv)
		}
	}
	noCases := [][]string{
		{"node", "/home/user/unrelated-server.js"},
		{"/usr/bin/purrcat-desktop", "--open-or-start"},
		{"/usr/bin/purrcat-desktop", "--status"},
		{"python3", "-m", "http.server"},
	}
	for _, argv := range noCases {
		if isLegacyDesktopAgentCmdline(argv) {
			t.Errorf("must NOT match unrelated/launcher cmdline %v", argv)
		}
	}

	portOf := func(ts *httptest.Server) int {
		parts := strings.Split(ts.URL, ":")
		p, _ := strconv.Atoi(parts[len(parts)-1])
		return p
	}
	legacyNode := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/health" {
			_, _ = w.Write([]byte(`{"ok":true,"engine":"node","version":"1.1.0","permissionLevel":"operate"}`))
		}
	}))
	defer legacyNode.Close()
	if ver, isLegacy := probeLocalLegacyAgent(portOf(legacyNode)); !isLegacy || ver != "1.1.0" {
		t.Fatalf("expected legacy node agent detected, got (%q, %v)", ver, isLegacy)
	}

	unrelated := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		_, _ = w.Write([]byte(`{"ok":true,"service":"other"}`))
	}))
	defer unrelated.Close()
	if ver, isLegacy := probeLocalLegacyAgent(portOf(unrelated)); isLegacy {
		t.Fatalf("unrelated server must NOT be classified as legacy agent: (%q, %v)", ver, isLegacy)
	}
}

func TestLegacyUserCleanupSafety(t *testing.T) {
	fakeHome := t.TempDir()
	oldDir := filepath.Join(fakeHome, previousDesktop)
	if err := os.MkdirAll(oldDir, 0o700); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(oldDir, "config.json"), []byte(`{"token":"old"}`), 0o600); err != nil {
		t.Fatal(err)
	}
	// Before migration (.galiais-pc-agent/config.json absent), .solbraid-pc-agent must NOT be deleted!
	if _, err := cleanupUserLegacyArtifacts(fakeHome); err != nil {
		t.Fatal(err)
	}
	if _, err := os.Stat(oldDir); err != nil {
		t.Fatalf("must preserve %s before migration completes: %v", oldDir, err)
	}

	// After migration + legacy unit/autostart files exist, cleanup must safely remove them.
	newDir := filepath.Join(fakeHome, desktopDir)
	_ = os.MkdirAll(newDir, 0o700)
	_ = os.WriteFile(filepath.Join(newDir, "config.json"), []byte(`{"token":"migrated"}`), 0o600)
	legacyUnit := filepath.Join(fakeHome, ".config", "systemd", "user", "solbraid-desktop.service")
	legacyDesktop := filepath.Join(fakeHome, ".config", "autostart", "galiais-desktop.desktop")
	_ = os.MkdirAll(filepath.Dir(legacyUnit), 0o755)
	_ = os.MkdirAll(filepath.Dir(legacyDesktop), 0o755)
	_ = os.WriteFile(legacyUnit, []byte("[Unit]\n"), 0o600)
	_ = os.WriteFile(legacyDesktop, []byte("[Desktop Entry]\n"), 0o600)

	repBefore := inspectLegacyArtifacts(fakeHome)
	if len(repBefore.UserItems) < 3 {
		t.Fatalf("expected >= 3 user legacy items, got %v", repBefore.UserItems)
	}
	cleaned, err := cleanupUserLegacyArtifacts(fakeHome)
	if err != nil {
		t.Fatal(err)
	}
	if len(cleaned) < 3 {
		t.Fatalf("expected >= 3 cleaned items, got %v", cleaned)
	}
	for _, gone := range []string{oldDir, legacyUnit, legacyDesktop} {
		if _, err := os.Stat(gone); !os.IsNotExist(err) {
			t.Fatalf("expected %s to be removed, stat err=%v", gone, err)
		}
	}
	if _, err := os.Stat(filepath.Join(newDir, "config.json")); err != nil {
		t.Fatalf("migrated config.json must stay intact: %v", err)
	}
}
