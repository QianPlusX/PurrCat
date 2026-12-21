package main

import (
	"bytes"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"os"
	"strings"
	"testing"
)

func TestPairSurface(t *testing.T) {
	cfg := &AgentConfig{Host: "127.0.0.1", Port: 29840, Token: "<sample&token>"}
	a := newDesktopAgent(cfg, t.TempDir(), true, &fakeBackend{})
	page := func(remote, key, site string) *httptest.ResponseRecorder {
		w := httptest.NewRecorder()
		r := httptest.NewRequest("GET", "/pair?k="+key, nil)
		r.RemoteAddr = remote
		r.Header.Set("Sec-Fetch-Site", site)
		a.handlePairUI(w, r)
		return w
	}
	for _, w := range []*httptest.ResponseRecorder{
		page("127.0.0.1:4040", "stale", ""),
		page("192.0.2.10:4040", a.uiSecret, ""),
		page("127.0.0.1:4040", a.uiSecret, "cross-site"),
	} {
		if w.Code != 403 || strings.Contains(w.Body.String(), "sample") {
			t.Fatal("access boundary")
		}
	}
	w := page("127.0.0.1:4040", a.uiSecret, "")
	body := w.Body.String()
	if w.Code != 200 || w.Header().Get("cache-control") != "no-store" || strings.Contains(body, cfg.Token) || strings.Contains(body, "%!") {
		t.Fatal("unsafe page")
	}
	if file := os.Getenv("SOL_PAIR_FIXTURE"); file != "" {
		if err := os.WriteFile(file, []byte(body), 0600); err != nil {
			t.Fatal(err)
		}
	}
	for _, part := range []string{"&lt;sample&amp;token&gt;", "aria-live", ":focus-visible", "--sol-accent", "data-copy", "手动复制", "prefers-color-scheme", "forced-colors"} {
		if !strings.Contains(body, part) {
			t.Errorf("missing %s", part)
		}
	}
}

func TestQRCodeSVGGenerator(t *testing.T) {
	// Verify Reed-Solomon syndrome == 0 at roots alpha^0..alpha^(ecLen-1).
	msg := []byte("PurrCat-Sol-QR-RS-Check-12345")
	for _, ecLen := range []int{7, 10, 20, 30} {
		ec := qrRSRemainder(msg, ecLen)
		cw := append(append([]byte{}, msg...), ec...)
		for rootIdx := 0; rootIdx < ecLen; rootIdx++ {
			alpha := qrGFExp[rootIdx]
			var acc byte
			for _, b := range cw {
				acc = qrGFMul(acc, alpha) ^ b
			}
			if acc != 0 {
				t.Fatalf("RS syndrome non-zero for ecLen=%d root=%d: %d", ecLen, rootIdx, acc)
			}
		}
	}

	// Short payload (Version 1, 21x21) and realistic pairing JSON (~270 bytes, Version 10+).
	longPayload := `{"v":2,"host":"192.168.1.42","port":29840,"token":"0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef","tls":true,"tlsFingerprint":"aa:bb:cc:dd:ee:ff:00:11:22:33:44:55:66:77:88:99:aa:bb:cc:dd:ee:ff:00:11:22:33:44:55:66:77:88:99","relayUrl":"https://relay.example.com","pairId":"pair-1234"}`
	for _, tc := range []struct {
		name    string
		payload string
		minSize int
	}{
		{"v1", "HELLO", 21},
		{"pairing", longPayload, 57},
	} {
		grid, err := encodeQRMatrix(tc.payload)
		if err != nil {
			t.Fatalf("%s: encodeQRMatrix failed: %v", tc.name, err)
		}
		n := len(grid)
		if n < tc.minSize {
			t.Fatalf("%s: expected size >= %d, got %d", tc.name, tc.minSize, n)
		}
		// Finder pattern center (3,3) and outer ring (0,0) dark; inner ring (1,1) light; dark module (8,n-8) dark.
		if !grid[0][0] || grid[1][1] || !grid[3][3] || !grid[n-8][8] {
			t.Fatalf("%s: finder/dark module invariants failed", tc.name)
		}
		svg := renderQRSVG(tc.payload, `QR "Test" <Label>`)
		if !strings.HasPrefix(svg, "<svg ") || !strings.Contains(svg, "<path ") || !strings.Contains(svg, "&lt;Label&gt;") {
			t.Fatalf("%s: malformed SVG output", tc.name)
		}
	}

	if _, err := encodeQRMatrix(strings.Repeat("A", 700)); err == nil {
		t.Fatal("expected error for oversized QR payload")
	}
}

func TestSolConsoleAPIAuthAndActions(t *testing.T) {
	cfgDir := t.TempDir()
	origToken := "tok_initial_1234567890abcdef"
	cfg := &AgentConfig{
		Host:            "127.0.0.1",
		Port:            29840,
		Token:           origToken,
		PermissionLevel: "operate",
	}
	a := newDesktopAgent(cfg, cfgDir, false, &fakeBackend{})

	// 1. Verify security boundaries on /pair-ui/api/state and /pair-ui/api/action.
	checkBlocked := func(method, path, remote, host, key, site, origin string, expected int) {
		t.Helper()
		w := httptest.NewRecorder()
		r := httptest.NewRequest(method, path, strings.NewReader(`{"action":"rescan_usb"}`))
		r.RemoteAddr = remote
		r.Host = host
		if key != "" {
			r.Header.Set("X-Sol-Ui-Key", key)
		}
		if site != "" {
			r.Header.Set("Sec-Fetch-Site", site)
		}
		if origin != "" {
			r.Header.Set("Origin", origin)
		}
		if strings.HasSuffix(path, "/state") {
			a.handleConsoleState(w, r)
		} else {
			a.handleConsoleAction(w, r)
		}
		if w.Code != expected {
			t.Fatalf("%s %s (remote=%s host=%s site=%s origin=%s): got %d want %d", method, path, remote, host, site, origin, w.Code, expected)
		}
	}
	checkBlocked(http.MethodPost, "/pair-ui/api/state", "127.0.0.1:4100", "127.0.0.1:29840", a.uiSecret, "same-origin", "http://127.0.0.1:29840", http.StatusMethodNotAllowed)
	checkBlocked(http.MethodGet, "/pair-ui/api/action", "127.0.0.1:4100", "127.0.0.1:29840", a.uiSecret, "same-origin", "http://127.0.0.1:29840", http.StatusMethodNotAllowed)
	checkBlocked(http.MethodGet, "/pair-ui/api/state", "192.168.1.9:4100", "127.0.0.1:29840", a.uiSecret, "same-origin", "http://127.0.0.1:29840", http.StatusForbidden)
	checkBlocked(http.MethodGet, "/pair-ui/api/state", "127.0.0.1:4100", "evil.example:29840", a.uiSecret, "same-origin", "http://127.0.0.1:29840", http.StatusForbidden)
	checkBlocked(http.MethodGet, "/pair-ui/api/state", "127.0.0.1:4100", "127.0.0.1:29840", "wrong-key", "same-origin", "http://127.0.0.1:29840", http.StatusForbidden)
	checkBlocked(http.MethodPost, "/pair-ui/api/action", "127.0.0.1:4100", "127.0.0.1:29840", a.uiSecret, "cross-site", "http://127.0.0.1:29840", http.StatusForbidden)
	checkBlocked(http.MethodPost, "/pair-ui/api/action", "127.0.0.1:4100", "127.0.0.1:29840", a.uiSecret, "same-origin", "https://evil.example", http.StatusForbidden)

	// 2. Fetch live state.
	sw := httptest.NewRecorder()
	sr := httptest.NewRequest(http.MethodGet, "/pair-ui/api/state", nil)
	sr.RemoteAddr = "127.0.0.1:4101"
	sr.Host = "127.0.0.1:29840"
	sr.Header.Set("X-Sol-Ui-Key", a.uiSecret)
	a.handleConsoleState(sw, sr)
	if sw.Code != http.StatusOK || sw.Header().Get("cache-control") != "no-store" {
		t.Fatalf("unexpected state response: code=%d cc=%q", sw.Code, sw.Header().Get("cache-control"))
	}
	var state map[string]any
	if err := json.Unmarshal(sw.Body.Bytes(), &state); err != nil {
		t.Fatalf("invalid state json: %v", err)
	}
	qrSvg, _ := state["pairingQrSvg"].(string)
	if state["token"] != origToken || !strings.HasPrefix(qrSvg, "<svg ") {
		t.Fatalf("unexpected state fields: token=%v qr=%v", state["token"], qrSvg)
	}

	doAction := func(payload map[string]any) map[string]any {
		t.Helper()
		raw, _ := json.Marshal(payload)
		w := httptest.NewRecorder()
		r := httptest.NewRequest(http.MethodPost, "/pair-ui/api/action", bytes.NewReader(raw))
		r.RemoteAddr = "127.0.0.1:4102"
		r.Host = "127.0.0.1:29840"
		r.Header.Set("X-Sol-Ui-Key", a.uiSecret)
		r.Header.Set("Origin", "http://127.0.0.1:29840")
		a.handleConsoleAction(w, r)
		if w.Code != http.StatusOK {
			t.Fatalf("action %v failed: %d %s", payload["action"], w.Code, w.Body.String())
		}
		var out map[string]any
		if err := json.Unmarshal(w.Body.Bytes(), &out); err != nil {
			t.Fatalf("decode action resp: %v", err)
		}
		return out
	}

	// 3. Permission switch persists to config.
	doAction(map[string]any{"action": "set_permission", "value": "admin"})
	if a.configSnapshot().PermissionLevel != "admin" {
		t.Fatal("permission not updated to admin")
	}

	// 4. Toggle USB auto-pair off -> /usb-pair-token returns 403; idempotent second false stays off; back on -> returns 200.
	doAction(map[string]any{"action": "toggle_usb_autopair", "enable": false})
	doAction(map[string]any{"action": "toggle_usb_autopair", "enable": false})
	uw1 := httptest.NewRecorder()
	ur1 := httptest.NewRequest(http.MethodPost, "/usb-pair-token", nil)
	ur1.RemoteAddr = "127.0.0.1:5000"
	ur1.Host = "127.0.0.1:29840"
	ur1.Header.Set("X-Galiais-Usb-Pair", "1")
	a.handleUsbPairToken(uw1, ur1)
	if uw1.Code != http.StatusForbidden {
		t.Fatalf("expected 403 when usbAutoPair disabled, got %d", uw1.Code)
	}
	doAction(map[string]any{"action": "toggle_usb_autopair", "enable": true})
	uwNoHdr := httptest.NewRecorder()
	urNoHdr := httptest.NewRequest(http.MethodPost, "/usb-pair-token", nil)
	urNoHdr.RemoteAddr = "127.0.0.1:5001"
	urNoHdr.Host = "127.0.0.1:29840"
	a.handleUsbPairToken(uwNoHdr, urNoHdr)
	if uwNoHdr.Code != http.StatusForbidden {
		t.Fatalf("expected 403 without X-Galiais-Usb-Pair header, got %d", uwNoHdr.Code)
	}
	uw2 := httptest.NewRecorder()
	ur2 := httptest.NewRequest(http.MethodPost, "/usb-pair-token", nil)
	ur2.RemoteAddr = "127.0.0.1:5002"
	ur2.Host = "127.0.0.1:29840"
	ur2.Header.Set("X-Galiais-Usb-Pair", "1")
	a.handleUsbPairToken(uw2, ur2)
	if uw2.Code != http.StatusOK {
		t.Fatalf("expected 200 when usbAutoPair re-enabled, got %d (%s)", uw2.Code, uw2.Body.String())
	}

	// 5. Emergency stop toggle.
	doAction(map[string]any{"action": "toggle_emergency_stop"})
	if !a.stopFileExists() {
		t.Fatal("expected emergency stop active")
	}
	doAction(map[string]any{"action": "toggle_emergency_stop"})
	if a.stopFileExists() {
		t.Fatal("expected emergency stop cleared")
	}

	// 6. Rotate token -> old token fails HMAC, new token succeeds!
	doAction(map[string]any{"action": "rotate_token"})
	newToken := a.configSnapshot().Token
	if newToken == "" || newToken == origToken {
		t.Fatalf("token did not rotate: %q", newToken)
	}
	rawRPC := []byte(`{"id":"1","method":"agent/ping","params":{}}`)
	if code, _ := a.auth.Verify(SignRequestHeaders(origToken, rawRPC), rawRPC); code != http.StatusUnauthorized {
		t.Fatalf("expected old token to be rejected with 401 after rotation, got %d", code)
	}
	if code, msg := a.auth.Verify(SignRequestHeaders(newToken, rawRPC), rawRPC); code != http.StatusOK {
		t.Fatalf("expected new token to authenticate after rotation, got %d (%s)", code, msg)
	}

	// 7. Dedicated loopback HTTP UI port avoids self-signed HTTPS warning even when TLS is enabled.
	a.cfgMu.Lock()
	a.cfg.TLS = true
	a.cfgMu.Unlock()
	if got := a.localPairUIURL(); !strings.HasPrefix(got, "https://127.0.0.1:29840/pair-ui?k=") {
		t.Fatalf("expected fallback https URL without uiPort, got %q", got)
	}
	a.uiPort = 43123
	if got := a.localPairUIURL(); !strings.HasPrefix(got, "http://127.0.0.1:43123/pair-ui?k=") {
		t.Fatalf("expected plain loopback http URL when uiPort is set, got %q", got)
	}

	// 8. Filtered HTTP logger suppresses loopback HTTP-to-HTTPS probe noise while preserving real errors.
	var logBuf bytes.Buffer
	fw := filteredHTTPLogWriter{dst: &logBuf}
	_, _ = fw.Write([]byte("2026/12/16 http: TLS handshake error from 127.0.0.1:55555: client sent an HTTP request to an HTTPS server\n"))
	_, _ = fw.Write([]byte("2026/12/16 real fatal error\n"))
	if strings.Contains(logBuf.String(), "HTTP request to an HTTPS server") || !strings.Contains(logBuf.String(), "real fatal error") {
		t.Fatalf("unexpected filtered log output: %q", logBuf.String())
	}
}

func TestAgentBridgeSnapshotAndSshURI(t *testing.T) {
	if got := buildSshQuickURI("codex", "alice", "", "/home/alice"); got != "" {
		t.Fatalf("expected empty URI without LAN IP, got %q", got)
	}
	uri := buildSshQuickURI("codex", "alice", "192.168.1.50", "/home/alice/my project")
	want := "ssh://alice@192.168.1.50:22/home/alice/my%20project?engine=codex"
	if uri != want {
		t.Fatalf("buildSshQuickURI=%q want %q", uri, want)
	}

	mgr := newAgentBridgeManager()
	mgr.mu.Lock()
	mgr.token = "secret_ws_token_123"
	mgr.listenURL = "ws://0.0.0.0:4500"
	mgr.port = 4500
	mgr.mode = "lan"
	mgr.mu.Unlock()

	pub := mgr.Snapshot(false)
	if pub.CodexBridge.ConnectURL != "" || pub.CodexBridge.QrSvg != "" {
		t.Fatalf("public snapshot must not leak secrets or running state when cmd is nil: %+v", pub.CodexBridge)
	}
	if len(pub.Agents) != 3 {
		t.Fatalf("expected 3 desktop agent entries (codex/claude/antigravity), got %d", len(pub.Agents))
	}
	if _, err := mgr.StartCodexWS("lan", 80); err == nil {
		t.Fatal("expected invalid privileged port to be rejected")
	}
}

func TestLauncherLogHintAndHealthProbe(t *testing.T) {
	logPath := t.TempDir() + "/agent.log"
	sample := strings.Join([]string{
		"========================================",
		"监听端口失败: listen tcp 0.0.0.0:29840: bind: address already in use",
		"配对令牌: super_secret_token_should_never_leak",
		`{"v":2,"token":"secret"}`,
		"http://127.0.0.1:29840/pair-ui?k=secretkey",
	}, "\n")
	if err := os.WriteFile(logPath, []byte(sample), 0o600); err != nil {
		t.Fatal(err)
	}
	hint := readLastLogHint(logPath)
	if !strings.Contains(hint, "address already in use") || strings.Contains(hint, "secret") {
		t.Fatalf("unexpected sanitized log hint: %q", hint)
	}

	ts := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/health" {
			http.NotFound(w, r)
			return
		}
		_, _ = w.Write([]byte(`{"ok":true,"version":"` + agentVersion + `"}`))
	}))
	defer ts.Close()
	parts := strings.Split(ts.URL, ":")
	var port int
	for _, ch := range parts[len(parts)-1] {
		port = port*10 + int(ch-'0')
	}
	ver, ok := probeLocalAgentHealth(port, false)
	if !ok || ver != agentVersion {
		t.Fatalf("probeLocalAgentHealth=(%q, %v) want (%q, true)", ver, ok, agentVersion)
	}
}
