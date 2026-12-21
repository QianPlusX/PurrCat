package main

import (
	"bufio"
	"bytes"
	"crypto/sha1"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"image"
	"image/color"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"sync/atomic"
	"testing"
	"time"
)

type fakeBackend struct{}

func (f *fakeBackend) Name() string { return "fake-test" }
func (f *fakeBackend) Close()       {}
func (f *fakeBackend) CaptureScreen(params map[string]any) (*ScreenCaptureResult, error) {
	img := image.NewRGBA(image.Rect(0, 0, 64, 36))
	for y := 0; y < 36; y++ {
		for x := 0; x < 64; x++ {
			img.Set(x, y, color.RGBA{R: 40, G: 120, B: 200, A: 255})
		}
	}
	jpg, err := encodeJPEG(img, 70)
	if err != nil {
		return nil, err
	}
	return &ScreenCaptureResult{JPEG: jpg, Width: 64, Height: 36, ScreenWidth: 1920, ScreenHeight: 1080}, nil
}
func (f *fakeBackend) UITree(params map[string]any) (map[string]any, error) {
	return map[string]any{"ok": true, "nodes": []UINode{{ID: "n1", Name: "OK", ControlType: "Button"}}}, nil
}
func (f *fakeBackend) WindowAction(params map[string]any) (map[string]any, error) {
	return map[string]any{"ok": true, "windows": []WindowItem{{Hwnd: "1", Title: "Demo", Active: true}}}, nil
}
func (f *fakeBackend) MouseAction(params map[string]any) (map[string]any, error) {
	return map[string]any{"ok": true, "action": params["action"]}, nil
}
func (f *fakeBackend) KeyboardAction(params map[string]any) (map[string]any, error) {
	return map[string]any{"ok": true, "action": params["action"]}, nil
}
func (f *fakeBackend) ProcessAction(params map[string]any) (map[string]any, error) {
	return map[string]any{"ok": true, "processes": []ProcessItem{{PID: 7, Name: "demo"}}}, nil
}
func (f *fakeBackend) SystemAction(params map[string]any) (map[string]any, error) {
	return map[string]any{"ok": true, "action": params["action"]}, nil
}
func (f *fakeBackend) ClipboardAction(params map[string]any) (map[string]any, error) {
	return map[string]any{"ok": true, "text": "NATIVE_CLIP"}, nil
}

func TestHMACAuthPermissionsStopAndTLS(t *testing.T) {
	tmp := t.TempDir()
	cfg := &AgentConfig{
		Host: "127.0.0.1", Port: 29840, Token: "native-secret-token-256bit",
		PermissionLevel: "admin", PairID: "pair-1",
	}
	agent := newDesktopAgent(cfg, tmp, true, &fakeBackend{})
	srv := httptest.NewServer(agent.httpHandler())
	defer srv.Close()

	// 1. Missing auth rejected with 401.
	body := []byte(`{"id":"1","method":"agent/ping","params":{}}`)
	resp, err := http.Post(srv.URL+"/rpc", "application/json", bytes.NewReader(body))
	if err != nil {
		t.Fatal(err)
	}
	if resp.StatusCode != 401 {
		t.Fatalf("expected 401, got %d", resp.StatusCode)
	}
	_ = resp.Body.Close()

	// 2. Valid HMAC succeeds, replay fails with 401.
	hdrs := SignRequestHeaders(cfg.Token, body)
	req, _ := http.NewRequest(http.MethodPost, srv.URL+"/rpc", bytes.NewReader(body))
	for k, v := range hdrs {
		req.Header.Set(k, v)
	}
	resp2, err := http.DefaultClient.Do(req)
	if err != nil || resp2.StatusCode != 200 {
		t.Fatalf("expected 200, err=%v status=%v", err, resp2)
	}
	_ = resp2.Body.Close()

	reqReplay, _ := http.NewRequest(http.MethodPost, srv.URL+"/rpc", bytes.NewReader(body))
	for k, v := range hdrs {
		reqReplay.Header.Set(k, v)
	}
	respReplay, _ := http.DefaultClient.Do(reqReplay)
	if respReplay.StatusCode != 401 {
		t.Fatalf("replay must be 401, got %d", respReplay.StatusCode)
	}
	_ = respReplay.Body.Close()

	// 3. High-risk without confirmHighRisk must be 403; with confirmHighRisk succeeds.
	killUnconfirmed := []byte(`{"id":"2","method":"pc/process","params":{"action":"kill","pid":7}}`)
	st, _ := agent.handleSignedRPC(SignRequestHeaders(cfg.Token, killUnconfirmed), killUnconfirmed)
	if st != 403 {
		t.Fatalf("expected 403 for unconfirmed kill, got %d", st)
	}
	killConfirmed := []byte(`{"id":"3","method":"pc/process","params":{"action":"kill","pid":7,"confirmHighRisk":true}}`)
	st, _ = agent.handleSignedRPC(SignRequestHeaders(cfg.Token, killConfirmed), killConfirmed)
	if st != 200 {
		t.Fatalf("expected 200 for confirmed kill, got %d", st)
	}
	// 3b. Signed bypassSensitiveAppGuard unlocks password/credential app restriction when explicitly disabled in App.
	passBlocked := []byte(`{"id":"3b","method":"pc/keyboard","params":{"action":"type","text":"secret","isPassword":true}}`)
	st, _ = agent.handleSignedRPC(SignRequestHeaders(cfg.Token, passBlocked), passBlocked)
	if st != 403 {
		t.Fatalf("expected 403 for password input by default, got %d", st)
	}
	passBypass := []byte(`{"id":"3c","method":"pc/keyboard","params":{"action":"type","text":"secret","isPassword":true,"bypassSensitiveAppGuard":true}}`)
	st, _ = agent.handleSignedRPC(SignRequestHeaders(cfg.Token, passBypass), passBypass)
	if st != 200 {
		t.Fatalf("expected 200 for signed bypassSensitiveAppGuard, got %d", st)
	}

	// 4. STOP file blocks non-ping calls.
	_ = os.WriteFile(filepath.Join(tmp, "STOP"), []byte("1"), 0o600)
	winReq := []byte(`{"id":"4","method":"pc/window","params":{"action":"list"}}`)
	st, _ = agent.handleSignedRPC(SignRequestHeaders(cfg.Token, winReq), winReq)
	if st != 403 {
		t.Fatalf("expected 403 under STOP file, got %d", st)
	}
	_ = os.Remove(filepath.Join(tmp, "STOP"))

	// 5. Auto self-signed TLS generation + deterministic fingerprint + pairing JSON.
	cPath, kPath, fp, err := ensureSelfSignedTLS(tmp)
	if err != nil || len(fp) != 64 {
		t.Fatalf("ensureSelfSignedTLS failed: err=%v fp=%s", err, fp)
	}
	_, fp2, err := loadTLSConfig(cPath, kPath)
	if err != nil || fp2 != fp {
		t.Fatalf("fingerprint mismatch: %s vs %s (%v)", fp, fp2, err)
	}
	cfg.TLS = true
	cfg.RelayURL = "https://relay.example.com"
	cfg.RelaySecret = "rsec"
	pj := buildPairingJSON(cfg, fp)
	var parsed map[string]any
	if err := json.Unmarshal([]byte(pj), &parsed); err != nil {
		t.Fatal(err)
	}
	if parsed["transport"] != "relay" || parsed["relaySecret"] != "rsec" {
		t.Fatalf("unexpected relay pairing json: %s", pj)
	}
	if _, hasFp := parsed["tlsFingerprint"]; hasFp {
		t.Fatalf("relay pairing json must not reuse PC self-signed tlsFingerprint: %s", pj)
	}
	cfg.RelayURL = ""
	cfg.Host = "0.0.0.0"
	lanJson := buildPairingJSON(cfg, fp)
	var parsedLan map[string]any
	if err := json.Unmarshal([]byte(lanJson), &parsedLan); err != nil {
		t.Fatal(err)
	}
	if parsedLan["transport"] != "lan" || parsedLan["tlsFingerprint"] != fp {
		t.Fatalf("unexpected lan pairing json: %s", lanJson)
	}

	// 6. Native files write + read_base64 roundtrip.
	testFile := filepath.Join(tmp, "sub", "hi.txt")
	if _, err := handleFilesAction(map[string]any{"action": "write", "path": testFile, "content": "HELLO_NATIVE"}); err != nil {
		t.Fatal(err)
	}
	rd, err := handleFilesAction(map[string]any{"action": "read", "path": testFile})
	if err != nil || !strings.Contains(rd["content"].(string), "HELLO_NATIVE") {
		t.Fatalf("unexpected file read: %v %v", rd, err)
	}
}

func TestDesktopAppTierAndWebMcpPolicy(t *testing.T) {
	if err := checkDesktopAppTier("pc/keyboard", map[string]any{"appName": "1Password"}); err == nil {
		t.Fatalf("expected 1Password to be hard-denied")
	}
	if err := checkDesktopAppTier("pc/mouse", map[string]any{"windowTitle": "Keychain Access"}); err == nil {
		t.Fatalf("expected Keychain Access to be hard-denied")
	}
	if err := checkDesktopAppTier("pc/keyboard", map[string]any{"isPassword": true}); err == nil {
		t.Fatalf("expected password field input to be hard-denied")
	}
	if err := checkDesktopAppTier("pc/keyboard", map[string]any{"appName": "VS Code"}); err != nil {
		t.Fatalf("unexpected deny for normal app: %v", err)
	}
	polList := requiredPolicyFor("pc/browser", map[string]any{"action": "webmcp_list"})
	if polList.Tier != "observe" {
		t.Fatalf("expected webmcp_list tier=observe, got %s", polList.Tier)
	}
	polCall := requiredPolicyFor("pc/browser", map[string]any{"action": "webmcp_call"})
	if polCall.Tier != "operate" {
		t.Fatalf("expected webmcp_call tier=operate, got %s", polCall.Tier)
	}
	js := buildWebMcpCallJS("search_docs", map[string]any{"q": "galiais"})
	if !strings.Contains(js, "navigator.modelContext") || !strings.Contains(js, "search_docs") {
		t.Fatalf("unexpected webmcp call js: %s", js)
	}
	if requiredPolicyFor("pc/browser", map[string]any{"action": "snapshot"}).Tier != "observe" {
		t.Fatalf("expected snapshot tier=observe")
	}
	if requiredPolicyFor("pc/browser", map[string]any{"action": "wait_for"}).Tier != "observe" {
		t.Fatalf("expected wait_for tier=observe")
	}
}

func TestCdpWebSocketPoolReusePingPongAndPipeClose(t *testing.T) {
	// 1. Mock local CDP WebSocket server verifying connection pooling + Ping/Pong reply
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer ln.Close()

	var connects atomic.Int32
	var gotPong atomic.Bool
	go func() {
		for {
			conn, err := ln.Accept()
			if err != nil {
				return
			}
			connects.Add(1)
			go func(c net.Conn) {
				defer c.Close()
				br := bufio.NewReader(c)
				var wsKey string
				for {
					line, err := br.ReadString('\n')
					if err != nil {
						return
					}
					if strings.HasPrefix(strings.ToLower(line), "sec-websocket-key:") {
						wsKey = strings.TrimSpace(strings.SplitN(line, ":", 2)[1])
					}
					if line == "\r\n" || line == "\n" {
						break
					}
				}
				h := sha1.Sum([]byte(wsKey + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"))
				accept := base64.StdEncoding.EncodeToString(h[:])
				_, _ = fmt.Fprintf(c, "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: %s\r\n\r\n", accept)
				// Send a Ping frame right after handshake to verify Go client replies with Pong
				_, _ = c.Write([]byte{0x89, 0x04, 'p', 'i', 'n', 'g'})
				for {
					op, data, err := wsReadFrameWithOp(br)
					if err != nil {
						return
					}
					if op == 10 && string(data) == "ping" {
						gotPong.Store(true)
						continue
					}
					if op != 1 {
						continue
					}
					var req map[string]any
					if json.Unmarshal(data, &req) != nil {
						continue
					}
					respBytes, _ := json.Marshal(map[string]any{
						"id":     req["id"],
						"result": map[string]any{"echo": req["method"]},
					})
					hdr := []byte{0x81, byte(len(respBytes))}
					_, _ = c.Write(append(hdr, respBytes...))
				}
			}(conn)
		}
	}()

	wsURL := fmt.Sprintf("ws://%s/devtools/page/test-1", ln.Addr().String())
	defer evictCdpWs(wsURL)
	for i := 0; i < 3; i++ {
		res, err := sendCdpCommand(wsURL, fmt.Sprintf("Test.call%d", i), map[string]any{}, 4*time.Second)
		if err != nil {
			t.Fatalf("call %d failed: %v", i, err)
		}
		if res["echo"] != fmt.Sprintf("Test.call%d", i) {
			t.Fatalf("unexpected echo: %v", res)
		}
	}
	if connects.Load() != 1 {
		t.Fatalf("expected 1 pooled WebSocket connection across 3 calls, got %d", connects.Load())
	}
	if !gotPong.Load() {
		t.Fatalf("expected Go CDP client to reply Pong to server Ping")
	}

	// 2. Regression test: cdpPipeSession.Close() must fail pending Call() with non-nil error (not nil!)
	rPipe, wPipe, err := os.Pipe()
	if err != nil {
		t.Fatal(err)
	}
	r2, w2, err := os.Pipe()
	if err != nil {
		t.Fatal(err)
	}
	defer rPipe.Close()
	defer w2.Close()
	sess := &cdpPipeSession{
		toApp:   wPipe,
		fromApp: r2,
		pending: map[int64]chan map[string]any{},
	}
	errCh := make(chan error, 1)
	go func() {
		_, callErr := sess.Call("Browser.getVersion", map[string]any{}, "", 5*time.Second)
		errCh <- callErr
	}()
	time.Sleep(50 * time.Millisecond)
	sess.Close()
	select {
	case cerr := <-errCh:
		if cerr == nil {
			t.Fatalf("expected non-nil error when cdpPipeSession closes mid-Call")
		}
	case <-time.After(2 * time.Second):
		t.Fatalf("Call did not wake up after cdpPipeSession.Close()")
	}

	// 3. Native Go chunked file streaming roundtrip
	tmpDir := t.TempDir()
	chunkFile := filepath.Join(tmpDir, "stream.bin")
	part1 := []byte("HELLO_CHUNK_1_")
	part2 := []byte("WORLD_CHUNK_2")
	if _, err := handleFilesAction(map[string]any{"action": "write_chunk", "path": chunkFile, "offset": 0, "truncate": true, "base64": base64.StdEncoding.EncodeToString(part1)}); err != nil {
		t.Fatal(err)
	}
	if _, err := handleFilesAction(map[string]any{"action": "write_chunk", "path": chunkFile, "offset": len(part1), "truncate": false, "eof": true, "base64": base64.StdEncoding.EncodeToString(part2)}); err != nil {
		t.Fatal(err)
	}
	rd1, err := handleFilesAction(map[string]any{"action": "read_chunk", "path": chunkFile, "offset": 0, "length": 14})
	if err != nil {
		t.Fatal(err)
	}
	b1, _ := base64.StdEncoding.DecodeString(rd1["base64"].(string))
	rd2, err := handleFilesAction(map[string]any{"action": "read_chunk", "path": chunkFile, "offset": 14, "length": 64})
	if err != nil {
		t.Fatal(err)
	}
	b2, _ := base64.StdEncoding.DecodeString(rd2["base64"].(string))
	if string(append(b1, b2...)) != "HELLO_CHUNK_1_WORLD_CHUNK_2" || rd2["eof"] != true {
		t.Fatalf("unexpected chunked read: %q %q eof=%v", string(b1), string(b2), rd2["eof"])
	}
}

func TestPipeBrowserRoutingEvalExceptionAndResizeRGBA(t *testing.T) {
	// 1. Mock bidirectional CDP Pipe session and verify handleBrowserCdp routes tabs/open/close/eval over Pipe (no TCP!)
	appRead, toAppWrite, err := os.Pipe()
	if err != nil {
		t.Fatal(err)
	}
	fromAppRead, appWrite, err := os.Pipe()
	if err != nil {
		t.Fatal(err)
	}
	defer appRead.Close()
	defer appWrite.Close()

	const pipePort = 19988
	tmpHome := t.TempDir()
	profile := filepath.Join(tmpHome, ".galiais-pc-agent", fmt.Sprintf("cdp-profile-%d", pipePort))
	sess := &cdpPipeSession{
		toApp:    toAppWrite,
		fromApp:  fromAppRead,
		pending:  map[int64]chan map[string]any{},
		sessions: map[string]string{},
		profile:  profile,
	}
	pipeSessionsMu.Lock()
	pipeSessions[profile] = sess
	pipeSessionsMu.Unlock()
	go sess.readLoop()
	defer sess.Close()

	// Mock Chrome Pipe handler responding to NUL-delimited JSON-RPC CDP messages
	go func() {
		r := bufio.NewReader(appRead)
		for {
			raw, err := r.ReadBytes(0)
			if err != nil {
				return
			}
			raw = bytes.TrimSuffix(raw, []byte{0})
			var req map[string]any
			if json.Unmarshal(raw, &req) != nil {
				continue
			}
			method, _ := req["method"].(string)
			params, _ := req["params"].(map[string]any)
			var result any = map[string]any{}
			switch method {
			case "Target.getTargets":
				result = map[string]any{
					"targetInfos": []map[string]any{
						{"targetId": "t-pipe-1", "type": "page", "title": "Pipe Page", "url": "https://pipe.test"},
					},
				}
			case "Target.createTarget":
				result = map[string]any{"targetId": "t-pipe-new"}
			case "Target.closeTarget":
				result = map[string]any{"success": true}
			case "Target.attachToTarget":
				result = map[string]any{"sessionId": "sid-pipe-1"}
			case "Runtime.evaluate":
				expr, _ := params["expression"].(string)
				if strings.Contains(expr, "boom()") {
					result = map[string]any{
						"exceptionDetails": map[string]any{
							"text":      "Uncaught ReferenceError: boom is not defined",
							"exception": map[string]any{"description": "ReferenceError: boom is not defined"},
						},
					}
				} else {
					result = map[string]any{"result": map[string]any{"value": 42}}
				}
			}
			resp, _ := json.Marshal(map[string]any{"id": req["id"], "result": result})
			_, _ = appWrite.Write(append(resp, 0))
		}
	}()

	tabsRes, err := browserCDPAt(map[string]any{"action": "tabs", "cdpPort": pipePort}, pipePort, false, tmpHome)
	if err != nil {
		t.Fatalf("pipe tabs failed: %v", err)
	}
	tabs, _ := tabsRes["tabs"].([]map[string]any)
	if len(tabs) != 1 || tabs[0]["id"] != "t-pipe-1" {
		t.Fatalf("unexpected pipe tabs: %#v", tabsRes)
	}

	openRes, err := browserCDPAt(map[string]any{"action": "open", "cdpPort": pipePort, "url": "https://pipe.test/new"}, pipePort, false, tmpHome)
	if err != nil || openRes["id"] != "t-pipe-new" {
		t.Fatalf("pipe open failed: res=%#v err=%v", openRes, err)
	}

	evalOk, err := browserCDPAt(map[string]any{"action": "eval", "cdpPort": pipePort, "expression": "40 + 2"}, pipePort, false, tmpHome)
	if err != nil || fmt.Sprintf("%v", evalOk["value"]) != "42" {
		t.Fatalf("pipe eval ok failed: res=%#v err=%v", evalOk, err)
	}

	if _, err := browserCDPAt(map[string]any{"action": "eval", "cdpPort": pipePort, "expression": "boom()"}, pipePort, false, tmpHome); err == nil {
		t.Fatalf("expected JS exceptionDetails in eval to return a non-nil error")
	}

	closeRes, err := browserCDPAt(map[string]any{"action": "close", "cdpPort": pipePort, "targetId": "t-pipe-new"}, pipePort, false, tmpHome)
	if err != nil || closeRes["closedId"] != "t-pipe-new" {
		t.Fatalf("pipe close failed: res=%#v err=%v", closeRes, err)
	}

	// 2. Verify bilinear resizeRGBA produces smooth interpolated mid-tones and handles 1x1 edge case
	src := image.NewRGBA(image.Rect(0, 0, 4, 4))
	for y := 0; y < 4; y++ {
		for x := 0; x < 4; x++ {
			v := uint8((x + y) * 32)
			src.SetRGBA(x, y, color.RGBA{R: v, G: v, B: v, A: 255})
		}
	}
	dst := resizeRGBA(src, 2)
	if dst.Bounds().Dx() != 2 || dst.Bounds().Dy() != 2 {
		t.Fatalf("unexpected resized bounds: %v", dst.Bounds())
	}
	topLeft := dst.RGBAAt(0, 0)
	bottomRight := dst.RGBAAt(1, 1)
	if bottomRight.R <= topLeft.R {
		t.Fatalf("expected bilinear resized gradient to increase: tl=%v br=%v", topLeft, bottomRight)
	}
	tiny := resizeRGBA(image.NewRGBA(image.Rect(0, 0, 1, 1)), 1)
	if tiny.Bounds().Dx() != 1 || tiny.Bounds().Dy() != 1 {
		t.Fatalf("unexpected 1x1 resize bounds: %v", tiny.Bounds())
	}
}

func TestUsbHelloLoopbackAutostartAndInstanceLock(t *testing.T) {
	tmp := t.TempDir()
	cfg := &AgentConfig{
		Host: "127.0.0.1", Port: 29840, Token: "super-secret-token-never-leak",
		PermissionLevel: "operate", PairID: "desk-usb-1", RelaySecret: "secret-relay-never-leak",
	}
	agent := newDesktopAgent(cfg, tmp, true, &fakeBackend{})
	handler := agent.httpHandler()

	// 1. /usb-hello from loopback returns metadata and NEVER leaks token or relaySecret.
	reqLoop := httptest.NewRequest(http.MethodGet, "/usb-hello", nil)
	reqLoop.RemoteAddr = "127.0.0.1:51234"
	recLoop := httptest.NewRecorder()
	handler.ServeHTTP(recLoop, reqLoop)
	if recLoop.Code != http.StatusOK {
		t.Fatalf("expected 200 on loopback /usb-hello, got %d", recLoop.Code)
	}
	rawBody := recLoop.Body.String()
	if strings.Contains(rawBody, cfg.Token) || strings.Contains(rawBody, cfg.RelaySecret) {
		t.Fatalf("/usb-hello leaked secret material: %s", rawBody)
	}
	var usbPayload map[string]any
	if err := json.Unmarshal([]byte(rawBody), &usbPayload); err != nil {
		t.Fatalf("invalid json from /usb-hello: %v", err)
	}
	if usbPayload["magic"] != "GALIAIS_USB_V1" || usbPayload["pairId"] != "desk-usb-1" || usbPayload["usbAutoPair"] != true {
		t.Fatalf("unexpected /usb-hello payload: %#v", usbPayload)
	}

	// 1b. /usb-pair-token strictly allows USB loopback POST with header, rejects LAN/GET/browser/proxy/mismatch/STOP.
	reqGetTok := httptest.NewRequest(http.MethodGet, "/usb-pair-token", nil)
	reqGetTok.RemoteAddr = "127.0.0.1:51234"
	reqGetTok.Host = "127.0.0.1:29840"
	recGetTok := httptest.NewRecorder()
	handler.ServeHTTP(recGetTok, reqGetTok)
	if recGetTok.Code != http.StatusMethodNotAllowed {
		t.Fatalf("expected 405 on GET /usb-pair-token, got %d", recGetTok.Code)
	}

	reqLanTok := httptest.NewRequest(http.MethodPost, "/usb-pair-token", strings.NewReader(`{"pairId":"desk-usb-1"}`))
	reqLanTok.RemoteAddr = "192.168.1.42:51234"
	reqLanTok.Host = "127.0.0.1:29840"
	reqLanTok.Header.Set("X-Galiais-Usb-Pair", "1")
	recLanTok := httptest.NewRecorder()
	handler.ServeHTTP(recLanTok, reqLanTok)
	if recLanTok.Code != http.StatusForbidden {
		t.Fatalf("expected 403 on LAN /usb-pair-token, got %d", recLanTok.Code)
	}

	reqOriginTok := httptest.NewRequest(http.MethodPost, "/usb-pair-token", strings.NewReader(`{}`))
	reqOriginTok.RemoteAddr = "127.0.0.1:51234"
	reqOriginTok.Host = "127.0.0.1:29840"
	reqOriginTok.Header.Set("X-Galiais-Usb-Pair", "1")
	reqOriginTok.Header.Set("Origin", "http://evil.example")
	recOriginTok := httptest.NewRecorder()
	handler.ServeHTTP(recOriginTok, reqOriginTok)
	if recOriginTok.Code != http.StatusForbidden {
		t.Fatalf("expected 403 on Origin /usb-pair-token, got %d", recOriginTok.Code)
	}

	reqNoHdrTok := httptest.NewRequest(http.MethodPost, "/usb-pair-token", strings.NewReader(`{}`))
	reqNoHdrTok.RemoteAddr = "127.0.0.1:51234"
	reqNoHdrTok.Host = "127.0.0.1:29840"
	recNoHdrTok := httptest.NewRecorder()
	handler.ServeHTTP(recNoHdrTok, reqNoHdrTok)
	if recNoHdrTok.Code != http.StatusForbidden {
		t.Fatalf("expected 403 without X-Galiais-Usb-Pair header, got %d", recNoHdrTok.Code)
	}

	reqWrongHost := httptest.NewRequest(http.MethodPost, "/usb-pair-token", strings.NewReader(`{}`))
	reqWrongHost.RemoteAddr = "127.0.0.1:51234"
	reqWrongHost.Host = "rebind.attacker.example:29840"
	reqWrongHost.Header.Set("X-Galiais-Usb-Pair", "1")
	recWrongHost := httptest.NewRecorder()
	handler.ServeHTTP(recWrongHost, reqWrongHost)
	if recWrongHost.Code != http.StatusForbidden {
		t.Fatalf("expected 403 on non-loopback Host header, got %d", recWrongHost.Code)
	}

	reqBadPair := httptest.NewRequest(http.MethodPost, "/usb-pair-token", strings.NewReader(`{"pairId":"other-pc"}`))
	reqBadPair.RemoteAddr = "127.0.0.1:51234"
	reqBadPair.Host = "127.0.0.1:29840"
	reqBadPair.Header.Set("X-Galiais-Usb-Pair", "1")
	recBadPair := httptest.NewRecorder()
	handler.ServeHTTP(recBadPair, reqBadPair)
	if recBadPair.Code != http.StatusForbidden {
		t.Fatalf("expected 403 on mismatched pairId, got %d", recBadPair.Code)
	}

	reqUsbOK := httptest.NewRequest(http.MethodPost, "/usb-pair-token", strings.NewReader(`{"pairId":"desk-usb-1"}`))
	reqUsbOK.RemoteAddr = "127.0.0.1:51234"
	reqUsbOK.Host = "127.0.0.1:29840"
	reqUsbOK.Header.Set("X-Galiais-Usb-Pair", "1")
	recUsbOK := httptest.NewRecorder()
	handler.ServeHTTP(recUsbOK, reqUsbOK)
	if recUsbOK.Code != http.StatusOK {
		t.Fatalf("expected 200 on valid loopback /usb-pair-token, got %d: %s", recUsbOK.Code, recUsbOK.Body.String())
	}
	if strings.Contains(recUsbOK.Body.String(), cfg.RelaySecret) {
		t.Fatalf("/usb-pair-token must never leak relaySecret")
	}
	var tokPayload map[string]any
	if err := json.Unmarshal(recUsbOK.Body.Bytes(), &tokPayload); err != nil {
		t.Fatalf("invalid json from /usb-pair-token: %v", err)
	}
	if tokPayload["token"] != cfg.Token || tokPayload["magic"] != "GALIAIS_USB_PAIR_V1" {
		t.Fatalf("unexpected /usb-pair-token payload: %#v", tokPayload)
	}

	// Disabled auto-pair returns 403.
	cfg.DisableUsbAutoPair = true
	reqDisabled := httptest.NewRequest(http.MethodPost, "/usb-pair-token", strings.NewReader(`{}`))
	reqDisabled.RemoteAddr = "127.0.0.1:51234"
	reqDisabled.Host = "127.0.0.1:29840"
	reqDisabled.Header.Set("X-Galiais-Usb-Pair", "1")
	recDisabled := httptest.NewRecorder()
	handler.ServeHTTP(recDisabled, reqDisabled)
	if recDisabled.Code != http.StatusForbidden {
		t.Fatalf("expected 403 when DisableUsbAutoPair=true, got %d", recDisabled.Code)
	}
	cfg.DisableUsbAutoPair = false

	// 2. /usb-hello from non-loopback MUST be rejected with 403.
	reqLan := httptest.NewRequest(http.MethodGet, "/usb-hello", nil)
	reqLan.RemoteAddr = "192.168.1.42:51234"
	recLan := httptest.NewRecorder()
	handler.ServeHTTP(recLan, reqLan)
	if recLan.Code != http.StatusForbidden {
		t.Fatalf("expected 403 on non-loopback /usb-hello, got %d", recLan.Code)
	}

	// 3. /pair-ui requires matching local uiSecret and rejects cross-site/non-loopback.
	reqPairNoKey := httptest.NewRequest(http.MethodGet, "/pair-ui", nil)
	reqPairNoKey.RemoteAddr = "127.0.0.1:51234"
	recPairNoKey := httptest.NewRecorder()
	handler.ServeHTTP(recPairNoKey, reqPairNoKey)
	if recPairNoKey.Code != http.StatusForbidden {
		t.Fatalf("expected 403 on /pair-ui without key, got %d", recPairNoKey.Code)
	}
	reqPairOK := httptest.NewRequest(http.MethodGet, "/pair-ui?k="+agent.uiSecret, nil)
	reqPairOK.RemoteAddr = "127.0.0.1:51234"
	recPairOK := httptest.NewRecorder()
	handler.ServeHTTP(recPairOK, reqPairOK)
	if recPairOK.Code != http.StatusOK || !strings.Contains(recPairOK.Body.String(), "PurrCat 电脑代理") {
		t.Fatalf("expected 200 HTML page on /pair-ui with key, got %d", recPairOK.Code)
	}

	// 4. ADB host:track-devices parser handles multiple devices and empty payloads.
	parsed := parseAdbTrackDevices("R5CT12345\tdevice\r\nemulator-5554\toffline\nBADLINE\n")
	if len(parsed) != 2 || parsed["R5CT12345"] != "device" || parsed["emulator-5554"] != "offline" {
		t.Fatalf("unexpected adb track parse result: %#v", parsed)
	}
	if len(parseAdbTrackDevices("")) != 0 {
		t.Fatalf("expected empty map for empty payload")
	}

	// 5. Autostart args include --tray on Windows and NEVER include token/relaySecret.
	winArgs := buildAutostartArgs(cfg, "windows")
	joinedWin := strings.Join(winArgs, " ")
	if !strings.Contains(joinedWin, "--tray") {
		t.Fatalf("windows autostart args should include --tray: %v", winArgs)
	}
	if strings.Contains(joinedWin, cfg.Token) || strings.Contains(joinedWin, cfg.RelaySecret) {
		t.Fatalf("autostart args must never expose secrets: %v", winArgs)
	}
	taskXML := buildWindowsTaskXML(`C:\Program Files\Galiais\galiais-desktop.exe`, winArgs)
	if !strings.Contains(taskXML, "<Hidden>true</Hidden>") || !strings.Contains(taskXML, "<DisallowStartIfOnBatteries>false</DisallowStartIfOnBatteries>") {
		t.Fatalf("unexpected Windows task XML: %s", taskXML)
	}

	// 6. Single-instance PID lock writes, updates port, and releases cleanly.
	lock, err := acquireInstanceLock(tmp, cfg, true)
	if err != nil {
		t.Fatalf("acquireInstanceLock failed: %v", err)
	}
	lock.UpdatePort(29999)
	st, err := readInstanceState(tmp)
	if err != nil || st.Port != 29999 || st.PID != os.Getpid() || !st.Tray {
		t.Fatalf("unexpected instance state: %#v err=%v", st, err)
	}
	lock.Release()
	if _, err := os.Stat(pidFilePath(tmp)); !os.IsNotExist(err) {
		t.Fatalf("expected pid file removed after Release, err=%v", err)
	}
}

func TestUpgradeDesktopState(t *testing.T) {
	home := t.TempDir()
	old := filepath.Join(home, ".solbraid-pc-agent")
	current := filepath.Join(home, ".galiais-pc-agent")
	if err := os.MkdirAll(filepath.Join(old, "tls"), 0700); err != nil {
		t.Fatal(err)
	}
	for _, name := range []string{"STOP", "tls/server.crt", "tls/server.key", "config.json", "agent.pid"} {
		if err := os.WriteFile(filepath.Join(old, name), []byte("sample"), 0600); err != nil {
			t.Fatal(err)
		}
	}
	if err := importDesktopState(home); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(old, "config.json"), []byte("changed"), 0600); err != nil {
		t.Fatal(err)
	}
	if err := importDesktopState(home); err != nil {
		t.Fatal(err)
	}
	for _, name := range []string{"STOP", "tls/server.crt", "tls/server.key", "config.json"} {
		if data, err := os.ReadFile(filepath.Join(current, name)); err != nil || string(data) != "sample" {
			t.Fatal(name, err)
		}
	}
	if _, err := os.Stat(filepath.Join(current, "agent.pid")); !os.IsNotExist(err) {
		t.Fatal("copied PID")
	}
}

func TestWriteChunkAtomicAndCancel(t *testing.T) {
	dir := t.TempDir()
	dst := filepath.Join(dir, "pushed.bin")
	if _, err := handleFilesAction(map[string]any{
		"action":     "write_chunk_atomic",
		"path":       dst,
		"transferId": "tx-ok-1",
		"offset":     0,
		"truncate":   true,
		"eof":        false,
		"base64":     base64.StdEncoding.EncodeToString([]byte("hello ")),
	}); err != nil {
		t.Fatalf("chunk 0 failed: %v", err)
	}
	if _, err := os.Stat(dst); !os.IsNotExist(err) {
		t.Fatalf("destination must not exist before eof")
	}
	if _, err := handleFilesAction(map[string]any{
		"action":     "write_chunk_atomic",
		"path":       dst,
		"transferId": "tx-ok-1",
		"offset":     6,
		"truncate":   false,
		"eof":        true,
		"base64":     base64.StdEncoding.EncodeToString([]byte("world")),
	}); err != nil {
		t.Fatalf("chunk 1 failed: %v", err)
	}
	got, err := os.ReadFile(dst)
	if err != nil || string(got) != "hello world" {
		t.Fatalf("unexpected content: %q err=%v", string(got), err)
	}

	dstCancel := filepath.Join(dir, "cancelled.bin")
	if _, err := handleFilesAction(map[string]any{
		"action":     "write_chunk_atomic",
		"path":       dstCancel,
		"transferId": "tx-cancel-1",
		"offset":     0,
		"truncate":   true,
		"eof":        false,
		"base64":     base64.StdEncoding.EncodeToString([]byte("partial")),
	}); err != nil {
		t.Fatalf("cancel chunk 0 failed: %v", err)
	}
	if _, err := handleFilesAction(map[string]any{
		"action":     "write_chunk_atomic",
		"path":       dstCancel,
		"transferId": "tx-cancel-1",
		"cancel":     true,
	}); err != nil {
		t.Fatalf("cancel failed: %v", err)
	}
	if _, err := os.Stat(filepath.Join(dir, ".galiais-upload-tx-cancel-1.tmp")); !os.IsNotExist(err) {
		t.Fatalf("staged file must be cleaned on cancel")
	}
}
