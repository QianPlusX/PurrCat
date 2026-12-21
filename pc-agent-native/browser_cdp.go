package main

import (
	"bufio"
	"crypto/rand"
	"encoding/base64"
	"encoding/binary"
	"encoding/json"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/url"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"strings"
	"sync"
	"sync/atomic"
	"time"
)

type cdpTarget struct {
	ID                   string `json:"id"`
	Type                 string `json:"type"`
	Title                string `json:"title"`
	URL                  string `json:"url"`
	WebSocketDebuggerURL string `json:"webSocketDebuggerUrl"`
}

type cachedCdpTabs struct {
	ts   time.Time
	tabs []cdpTarget
}

type pooledCdpConn struct {
	wsURL   string
	conn    net.Conn
	writeMu sync.Mutex
	mu      sync.Mutex
	nextID  atomic.Int64
	pending map[int64]chan map[string]any
	idle    *time.Timer
	closed  bool
}

var (
	cdpPoolMu     sync.Mutex
	cdpPool       = map[string]*pooledCdpConn{}
	cdpTabCacheMu sync.Mutex
	cdpTabCache   = map[int]cachedCdpTabs{}
	cdpHTTPClient = &http.Client{
		Timeout: 6 * time.Second,
		Transport: &http.Transport{
			MaxIdleConns:        16,
			MaxIdleConnsPerHost: 8,
			IdleConnTimeout:     60 * time.Second,
		},
	}
)

func invalidateCdpTabCache(port int) {
	cdpTabCacheMu.Lock()
	defer cdpTabCacheMu.Unlock()
	if port > 0 {
		delete(cdpTabCache, port)
	} else {
		cdpTabCache = map[int]cachedCdpTabs{}
	}
}

func evictCdpWs(wsURL string) {
	cdpPoolMu.Lock()
	c := cdpPool[wsURL]
	delete(cdpPool, wsURL)
	cdpPoolMu.Unlock()
	if c != nil {
		c.Close()
	}
}

func fetchCdpTargets(port int, forceRefresh ...bool) ([]cdpTarget, error) {
	force := len(forceRefresh) > 0 && forceRefresh[0]
	if !force {
		cdpTabCacheMu.Lock()
		cached, ok := cdpTabCache[port]
		cdpTabCacheMu.Unlock()
		if ok && time.Since(cached.ts) < 1500*time.Millisecond {
			return cached.tabs, nil
		}
	}
	resp, err := cdpHTTPClient.Get(fmt.Sprintf("http://127.0.0.1:%d/json/list", port))
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	if resp.StatusCode != 200 {
		return nil, fmt.Errorf("CDP HTTP %d", resp.StatusCode)
	}
	var all []cdpTarget
	if err := json.NewDecoder(resp.Body).Decode(&all); err != nil {
		return nil, err
	}
	var pages []cdpTarget
	for _, t := range all {
		if t.Type == "page" {
			pages = append(pages, t)
		}
	}
	cdpTabCacheMu.Lock()
	cdpTabCache[port] = cachedCdpTabs{ts: time.Now(), tabs: pages}
	cdpTabCacheMu.Unlock()
	return pages, nil
}

func dialPooledCdpConn(wsURL string) (*pooledCdpConn, error) {
	u, err := url.Parse(wsURL)
	if err != nil {
		return nil, err
	}
	conn, err := net.DialTimeout("tcp", u.Host, 5*time.Second)
	if err != nil {
		return nil, err
	}
	_ = conn.SetDeadline(time.Now().Add(8 * time.Second))

	keyBytes := make([]byte, 16)
	_, _ = rand.Read(keyBytes)
	wsKey := base64.StdEncoding.EncodeToString(keyBytes)
	reqStr := fmt.Sprintf("GET %s HTTP/1.1\r\nHost: %s\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Key: %s\r\nSec-WebSocket-Version: 13\r\n\r\n",
		u.RequestURI(), u.Host, wsKey)
	if _, err := conn.Write([]byte(reqStr)); err != nil {
		_ = conn.Close()
		return nil, err
	}
	br := bufio.NewReaderSize(conn, 64*1024)
	statusLine, err := br.ReadString('\n')
	if err != nil || !strings.Contains(statusLine, "101") {
		_ = conn.Close()
		return nil, fmt.Errorf("CDP WebSocket 握手失败: %s", strings.TrimSpace(statusLine))
	}
	for {
		line, err := br.ReadString('\n')
		if err != nil {
			_ = conn.Close()
			return nil, err
		}
		if line == "\r\n" || line == "\n" {
			break
		}
	}
	_ = conn.SetDeadline(time.Time{})

	pc := &pooledCdpConn{
		wsURL:   wsURL,
		conn:    conn,
		pending: map[int64]chan map[string]any{},
	}
	go pc.readLoop(br)
	pc.resetIdleLocked()
	return pc, nil
}

func (pc *pooledCdpConn) resetIdleLocked() {
	if pc.idle != nil {
		pc.idle.Stop()
		pc.idle = nil
	}
	if pc.closed || len(pc.pending) > 0 {
		return
	}
	pc.idle = time.AfterFunc(60*time.Second, func() {
		pc.mu.Lock()
		empty := !pc.closed && len(pc.pending) == 0
		pc.mu.Unlock()
		if empty {
			evictCdpWs(pc.wsURL)
		}
	})
}

func (pc *pooledCdpConn) Close() {
	pc.mu.Lock()
	if pc.closed {
		pc.mu.Unlock()
		return
	}
	pc.closed = true
	if pc.idle != nil {
		pc.idle.Stop()
		pc.idle = nil
	}
	for id, ch := range pc.pending {
		close(ch)
		delete(pc.pending, id)
	}
	pc.mu.Unlock()
	cdpPoolMu.Lock()
	if cdpPool[pc.wsURL] == pc {
		delete(cdpPool, pc.wsURL)
	}
	cdpPoolMu.Unlock()
	_ = pc.conn.Close()
}

func (pc *pooledCdpConn) writeFrame(opcode byte, data []byte) error {
	pc.writeMu.Lock()
	defer pc.writeMu.Unlock()
	return wsWriteClientFrame(pc.conn, opcode, data)
}

func (pc *pooledCdpConn) readLoop(br *bufio.Reader) {
	defer pc.Close()
	for {
		op, msgBytes, err := wsReadFrameWithOp(br)
		if err != nil {
			return
		}
		if op == 9 { // Ping -> 必须回 Pong 防止浏览器踢断长连接
			_ = pc.writeFrame(10, msgBytes)
			continue
		}
		if op == 10 {
			continue
		}
		var msg map[string]any
		if err := json.Unmarshal(msgBytes, &msg); err != nil {
			continue
		}
		if idFloat, ok := msg["id"].(float64); ok {
			id := int64(idFloat)
			pc.mu.Lock()
			ch := pc.pending[id]
			delete(pc.pending, id)
			pc.resetIdleLocked()
			pc.mu.Unlock()
			if ch != nil {
				ch <- msg
			}
		}
	}
}

func (pc *pooledCdpConn) call(method string, params map[string]any, timeout time.Duration) (map[string]any, error) {
	pc.mu.Lock()
	if pc.closed {
		pc.mu.Unlock()
		return nil, fmt.Errorf("CDP 连接已关闭")
	}
	if pc.idle != nil {
		pc.idle.Stop()
		pc.idle = nil
	}
	id := pc.nextID.Add(1)
	ch := make(chan map[string]any, 1)
	pc.pending[id] = ch
	pc.mu.Unlock()

	payload, _ := json.Marshal(map[string]any{"id": id, "method": method, "params": params})
	if err := pc.writeFrame(1, payload); err != nil {
		pc.mu.Lock()
		delete(pc.pending, id)
		pc.mu.Unlock()
		pc.Close()
		return nil, err
	}

	timer := time.NewTimer(timeout)
	defer timer.Stop()
	select {
	case msg, ok := <-ch:
		if !ok || msg == nil {
			return nil, fmt.Errorf("CDP 连接已关闭")
		}
		if errObj, ok := msg["error"].(map[string]any); ok {
			return nil, fmt.Errorf("CDP 错误: %v", errObj["message"])
		}
		if res, ok := msg["result"].(map[string]any); ok {
			return res, nil
		}
		return map[string]any{}, nil
	case <-timer.C:
		pc.mu.Lock()
		delete(pc.pending, id)
		pc.resetIdleLocked()
		pc.mu.Unlock()
		return nil, fmt.Errorf("CDP 命令 %s 超时", method)
	}
}

func getOrDialCdpConn(wsURL string) (*pooledCdpConn, bool, error) {
	cdpPoolMu.Lock()
	existing := cdpPool[wsURL]
	cdpPoolMu.Unlock()
	if existing != nil {
		existing.mu.Lock()
		alive := !existing.closed
		existing.mu.Unlock()
		if alive {
			return existing, true, nil
		}
	}
	fresh, err := dialPooledCdpConn(wsURL)
	if err != nil {
		return nil, false, err
	}
	cdpPoolMu.Lock()
	if prev := cdpPool[wsURL]; prev != nil && prev != fresh {
		prev.Close()
	}
	cdpPool[wsURL] = fresh
	cdpPoolMu.Unlock()
	return fresh, false, nil
}

func closeAllCdpPools() {
	cdpPoolMu.Lock()
	conns := make([]*pooledCdpConn, 0, len(cdpPool))
	for k, pc := range cdpPool {
		conns = append(conns, pc)
		delete(cdpPool, k)
	}
	cdpPoolMu.Unlock()
	for _, pc := range conns {
		pc.Close()
	}
	closeAllCdpPipeSessions()
}

// sendCdpCommand 复用常驻多路复用 RFC 6455 WebSocket 连接池执行 CDP 命令（旧连接若刚好被远端断开自动建新连接重试一次）。
func sendCdpCommand(wsURL, method string, params map[string]any, timeout time.Duration) (map[string]any, error) {
	pc, reused, err := getOrDialCdpConn(wsURL)
	if err != nil {
		return nil, err
	}
	res, err := pc.call(method, params, timeout)
	if err != nil && reused && strings.Contains(err.Error(), "已关闭") {
		fresh, derr := dialPooledCdpConn(wsURL)
		if derr != nil {
			return nil, err
		}
		cdpPoolMu.Lock()
		if prev := cdpPool[wsURL]; prev != nil && prev != fresh {
			prev.Close()
		}
		cdpPool[wsURL] = fresh
		cdpPoolMu.Unlock()
		return fresh.call(method, params, timeout)
	}
	return res, err
}

func wsWriteClientFrame(w io.Writer, opcode byte, data []byte) error {
	mask := make([]byte, 4)
	_, _ = rand.Read(mask)
	var hdr []byte
	hdr = append(hdr, 0x80|(opcode&0x0f))
	n := len(data)
	switch {
	case n < 126:
		hdr = append(hdr, byte(0x80|n))
	case n <= 65535:
		hdr = append(hdr, 0x80|126, byte(n>>8), byte(n))
	default:
		hdr = append(hdr, 0x80|127)
		var b [8]byte
		binary.BigEndian.PutUint64(b[:], uint64(n))
		hdr = append(hdr, b[:]...)
	}
	hdr = append(hdr, mask...)
	masked := make([]byte, n)
	for i := 0; i < n; i++ {
		masked[i] = data[i] ^ mask[i%4]
	}
	if _, err := w.Write(hdr); err != nil {
		return err
	}
	_, err := w.Write(masked)
	return err
}

func wsReadFrameWithOp(r *bufio.Reader) (byte, []byte, error) {
	var full []byte
	var firstOp byte
	for {
		b1, err := r.ReadByte()
		if err != nil {
			return 0, nil, err
		}
		b2, err := r.ReadByte()
		if err != nil {
			return 0, nil, err
		}
		fin := (b1 & 0x80) != 0
		op := b1 & 0x0f
		masked := (b2 & 0x80) != 0
		ln := uint64(b2 & 0x7f)
		if ln == 126 {
			var b [2]byte
			if _, err := io.ReadFull(r, b[:]); err != nil {
				return 0, nil, err
			}
			ln = uint64(binary.BigEndian.Uint16(b[:]))
		} else if ln == 127 {
			var b [8]byte
			if _, err := io.ReadFull(r, b[:]); err != nil {
				return 0, nil, err
			}
			ln = binary.BigEndian.Uint64(b[:])
		}
		const maxWsFrameBytes = 32 * 1024 * 1024
		if ln > maxWsFrameBytes || uint64(len(full))+ln > maxWsFrameBytes {
			return 0, nil, fmt.Errorf("CDP WebSocket 帧超出 32MB 上限")
		}
		var mask [4]byte
		if masked {
			if _, err := io.ReadFull(r, mask[:]); err != nil {
				return 0, nil, err
			}
		}
		buf := make([]byte, ln)
		if _, err := io.ReadFull(r, buf); err != nil {
			return 0, nil, err
		}
		if masked {
			for i := range buf {
				buf[i] ^= mask[i%4]
			}
		}
		if op == 8 {
			return 8, nil, io.EOF
		}
		if op == 9 || op == 10 {
			return op, buf, nil
		}
		if firstOp == 0 {
			firstOp = op
		}
		full = append(full, buf...)
		if fin {
			return firstOp, full, nil
		}
	}
}

func findBrowserExe(pref string) string {
	var cands []string
	switch runtime.GOOS {
	case "windows":
		pf := os.Getenv("ProgramFiles")
		if pf == "" {
			pf = `C:\Program Files`
		}
		pf86 := os.Getenv("ProgramFiles(x86)")
		if pf86 == "" {
			pf86 = `C:\Program Files (x86)`
		}
		local := os.Getenv("LOCALAPPDATA")
		edge := []string{filepath.Join(pf86, `Microsoft\Edge\Application\msedge.exe`), filepath.Join(pf, `Microsoft\Edge\Application\msedge.exe`)}
		chrome := []string{filepath.Join(pf, `Google\Chrome\Application\chrome.exe`), filepath.Join(pf86, `Google\Chrome\Application\chrome.exe`)}
		if local != "" {
			chrome = append(chrome, filepath.Join(local, `Google\Chrome\Application\chrome.exe`))
		}
		if pref == "edge" {
			cands = append(edge, chrome...)
		} else {
			cands = append(chrome, edge...)
		}
	case "darwin":
		chrome := "/Applications/Google Chrome.app/Contents/MacOS/Google Chrome"
		edge := "/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge"
		if pref == "edge" {
			cands = []string{edge, chrome}
		} else {
			cands = []string{chrome, edge}
		}
	default:
		cands = []string{"/usr/bin/google-chrome", "/usr/bin/chromium", "/usr/bin/chromium-browser", "/usr/bin/microsoft-edge"}
	}
	for _, p := range cands {
		if _, err := os.Stat(p); err == nil {
			return p
		}
	}
	return ""
}

func privateBrowserPort(profile string) (int, error) {
	data, err := os.ReadFile(filepath.Join(profile, "DevToolsActivePort"))
	if err != nil {
		return 0, err
	}
	var port int
	var browserPath string
	if _, err := fmt.Sscan(string(data), &port, &browserPath); err != nil || port < 1 || port > 65535 || !strings.HasPrefix(browserPath, "/devtools/browser/") {
		return 0, fmt.Errorf("后台浏览器端点无效")
	}
	base := fmt.Sprintf("127.0.0.1:%d", port)
	response, err := cdpHTTPClient.Get("http://" + base + "/json/version")
	if err != nil {
		return 0, err
	}
	defer response.Body.Close()
	var version struct {
		URL string `json:"webSocketDebuggerUrl"`
	}
	if json.NewDecoder(response.Body).Decode(&version) != nil || version.URL != "ws://"+base+browserPath {
		return 0, fmt.Errorf("后台浏览器已更换")
	}
	return port, nil
}

func handleBrowserCDPMode(params map[string]any, defaultPort int, isolated bool) (map[string]any, error) {
	home, err := os.UserHomeDir()
	if err != nil {
		return nil, err
	}
	return browserCDPAt(params, defaultPort, isolated, home)
}

func browserCDPAt(params map[string]any, defaultPort int, isolated bool, home string) (map[string]any, error) {
	act := strings.ToLower(strings.TrimSpace(paramStr(params, "action", "tabs")))
	port := paramInt(params, "cdpPort", defaultPort)
	if port < 1024 || port > 65535 {
		port = 9222
	}
	var err error
	privateProfile := filepath.Join(home, ".galiais-pc-agent", "headless-browser")
	profile := filepath.Join(home, ".galiais-pc-agent", fmt.Sprintf("cdp-profile-%d", port))
	if isolated {
		profile = privateProfile
	}
	pipeSess := (*cdpPipeSession)(nil)
	if act != "launch" {
		pipeSess = getPipeSession(profile)
	}
	if isolated && act != "launch" && pipeSess == nil {
		port, err = privateBrowserPort(privateProfile)
		if err != nil {
			return nil, fmt.Errorf("后台浏览器未连接，请先启动后台浏览器")
		}
	}
	if act == "launch" {
		exe := findBrowserExe(paramStr(params, "browser", "auto"))
		if exe == "" {
			return nil, fmt.Errorf("未找到 Chrome/Edge，请手动以 --remote-debugging-port=%d 启动", port)
		}
		profile := filepath.Join(home, ".galiais-pc-agent", fmt.Sprintf("cdp-profile-%d", port))
		if isolated {
			port = 0
			profile = privateProfile
		}
		if strings.EqualFold(paramStr(params, "transport", ""), "pipe") && runtime.GOOS != "windows" {
			u := paramStr(params, "url", "")
			if strings.HasPrefix(u, "-") {
				return nil, fmt.Errorf("浏览器地址无效")
			}
			sess, err := launchCdpPipeBrowser(exe, profile, u, isolated)
			if err != nil {
				return nil, err
			}
			ver, err := sess.Call("Browser.getVersion", map[string]any{}, "", 8*time.Second)
			if err != nil {
				sess.Close()
				return nil, fmt.Errorf("CDP Pipe 握手失败: %w", err)
			}
			return map[string]any{"ok": true, "transport": "pipe", "zeroTcpPort": true, "profileDir": profile, "browser": ver}, nil
		}
		if err := os.MkdirAll(profile, 0o700); err != nil {
			return nil, err
		}
		args := []string{fmt.Sprintf("--remote-debugging-port=%d", port), "--user-data-dir=" + profile, "--no-first-run"}
		if isolated {
			args = append(args, "--headless=new", "--disable-background-mode")
		}
		if u := paramStr(params, "url", ""); u != "" {
			if strings.HasPrefix(u, "-") {
				return nil, fmt.Errorf("浏览器地址无效")
			}
			args = append(args, u)
		}
		cmd := exec.Command(exe, args...)
		if err := cmd.Start(); err != nil {
			return nil, err
		}
		go func() { _ = cmd.Wait() }()
		if isolated {
			var lastErr error
			for deadline := time.Now().Add(10 * time.Second); time.Now().Before(deadline); time.Sleep(100 * time.Millisecond) {
				if ready, err := privateBrowserPort(profile); err == nil {
					if tabs, err := fetchCdpTargets(ready); err == nil {
						list := make([]map[string]any, 0, len(tabs))
						for _, t := range tabs {
							list = append(list, map[string]any{"id": t.ID, "title": t.Title, "url": t.URL})
						}
						return map[string]any{"ok": true, "tabs": list}, nil
					} else {
						lastErr = err
					}
				} else {
					lastErr = err
				}
			}
			_ = cmd.Process.Kill()
			return nil, fmt.Errorf("后台浏览器启动超时: %w", lastErr)
		}
		return map[string]any{"ok": true, "launched": exe, "cdpPort": port, "profileDir": profile}, nil
	}

	var tabs []cdpTarget
	if pipeSess != nil {
		tRes, tErr := pipeSess.Call("Target.getTargets", map[string]any{}, "", 8*time.Second)
		if tErr != nil {
			return nil, fmt.Errorf("CDP Pipe 获取标签页失败: %w", tErr)
		}
		if infos, ok := tRes["targetInfos"].([]any); ok {
			for _, raw := range infos {
				m, ok := raw.(map[string]any)
				if !ok || paramStr(m, "type", "") != "page" {
					continue
				}
				tabs = append(tabs, cdpTarget{
					ID:    paramStr(m, "targetId", ""),
					Type:  "page",
					Title: paramStr(m, "title", ""),
					URL:   paramStr(m, "url", ""),
				})
			}
		}
	} else {
		tabs, err = fetchCdpTargets(port, act == "tabs" || act == "open" || act == "close")
		if err != nil {
			return nil, fmt.Errorf("无法连接本机 CDP 浏览器 127.0.0.1:%d · %w", port, err)
		}
	}
	if act == "tabs" {
		list := make([]map[string]any, 0, len(tabs))
		for _, t := range tabs {
			list = append(list, map[string]any{"id": t.ID, "title": t.Title, "url": t.URL})
		}
		out := map[string]any{"ok": true, "tabs": list}
		if pipeSess != nil {
			out["transport"] = "pipe"
		} else {
			out["cdpPort"] = port
		}
		return out, nil
	}
	if act == "open" {
		u := paramStr(params, "url", "about:blank")
		if pipeSess != nil {
			cRes, cErr := pipeSess.Call("Target.createTarget", map[string]any{"url": u}, "", 8*time.Second)
			if cErr != nil {
				return nil, fmt.Errorf("CDP Pipe 创建标签页失败: %w", cErr)
			}
			return map[string]any{"ok": true, "id": paramStr(cRes, "targetId", ""), "url": u, "transport": "pipe"}, nil
		}
		req, _ := http.NewRequest(http.MethodPut, fmt.Sprintf("http://127.0.0.1:%d/json/new?%s", port, url.QueryEscape(u)), nil)
		resp, err := cdpHTTPClient.Do(req)
		if err != nil {
			return nil, err
		}
		defer resp.Body.Close()
		var created map[string]any
		if resp.StatusCode != http.StatusOK || json.NewDecoder(resp.Body).Decode(&created) != nil || paramStr(created, "id", "") == "" {
			return nil, fmt.Errorf("无法创建浏览器标签页")
		}
		invalidateCdpTabCache(port)
		return map[string]any{"ok": true, "id": created["id"], "url": u}, nil
	}
	if act == "close" {
		closeID := strings.TrimSpace(paramStr(params, "targetId", ""))
		if closeID == "" && len(tabs) > 0 {
			closeID = tabs[0].ID
		}
		if closeID == "" {
			return nil, fmt.Errorf("未找到可关闭的标签页")
		}
		if pipeSess != nil {
			pipeSess.dropTargetSession(closeID)
			if _, cErr := pipeSess.Call("Target.closeTarget", map[string]any{"targetId": closeID}, "", 8*time.Second); cErr != nil {
				return nil, fmt.Errorf("CDP Pipe 关闭标签页失败: %w", cErr)
			}
			return map[string]any{"ok": true, "closedId": closeID, "transport": "pipe"}, nil
		}
		for _, t := range tabs {
			if t.ID == closeID && t.WebSocketDebuggerURL != "" {
				evictCdpWs(t.WebSocketDebuggerURL)
				break
			}
		}
		resp, err := cdpHTTPClient.Get(fmt.Sprintf("http://127.0.0.1:%d/json/close/%s", port, url.PathEscape(closeID)))
		invalidateCdpTabCache(port)
		if err != nil {
			return nil, err
		}
		defer resp.Body.Close()
		if resp.StatusCode < 200 || resp.StatusCode >= 300 {
			return nil, fmt.Errorf("关闭标签页失败 · HTTP %d", resp.StatusCode)
		}
		return map[string]any{"ok": true, "closedId": closeID}, nil
	}

	var target *cdpTarget
	tid := paramStr(params, "targetId", "")
	if isolated && tid == "" {
		return nil, fmt.Errorf("请选择后台标签页并提供 targetId")
	}
	for i := range tabs {
		if tid == "" || tabs[i].ID == tid {
			target = &tabs[i]
			break
		}
	}
	if target == nil || (pipeSess == nil && target.WebSocketDebuggerURL == "") {
		return nil, fmt.Errorf("未找到可用页面标签")
	}
	var cdpExec func(method string, cdpParams map[string]any, timeout time.Duration) (map[string]any, error)
	if pipeSess != nil {
		sid, aErr := pipeSess.attachTarget(target.ID)
		if aErr != nil {
			return nil, aErr
		}
		cdpExec = func(method string, cdpParams map[string]any, timeout time.Duration) (map[string]any, error) {
			return pipeSess.Call(method, cdpParams, sid, timeout)
		}
	} else {
		wsURL := target.WebSocketDebuggerURL
		cdpExec = func(method string, cdpParams map[string]any, timeout time.Duration) (map[string]any, error) {
			return sendCdpCommand(wsURL, method, cdpParams, timeout)
		}
	}

	switch act {
	case "navigate":
		u := strings.TrimSpace(paramStr(params, "url", ""))
		if u == "" {
			return nil, fmt.Errorf("navigate 需提供 url")
		}
		res, err := cdpExec("Page.navigate", map[string]any{"url": u}, 15*time.Second)
		if err != nil {
			return nil, err
		}
		invalidateCdpTabCache(port)
		waitUntil := strings.ToLower(strings.TrimSpace(paramStr(params, "waitUntil", "domcontentloaded")))
		readyState, finalURL, title := "", u, ""
		if waitUntil != "none" {
			waitMs := paramInt(params, "timeoutMs", 10000)
			if waitMs < 500 {
				waitMs = 500
			} else if waitMs > 20000 {
				waitMs = 20000
			}
			wantComplete := waitUntil == "load" || waitUntil == "complete"
			for deadline := time.Now().Add(time.Duration(waitMs) * time.Millisecond); time.Now().Before(deadline); time.Sleep(150 * time.Millisecond) {
				st, err := cdpExec("Runtime.evaluate", map[string]any{
					"expression":    `(() => ({readyState: document.readyState, url: location.href, title: document.title}))()`,
					"returnByValue": true,
				}, 4*time.Second)
				if err != nil {
					continue
				}
				if rObj, ok := st["result"].(map[string]any); ok {
					if m, ok := rObj["value"].(map[string]any); ok {
						readyState = paramStr(m, "readyState", readyState)
						finalURL = paramStr(m, "url", finalURL)
						title = paramStr(m, "title", title)
						if (wantComplete && readyState == "complete") || (!wantComplete && (readyState == "interactive" || readyState == "complete")) {
							break
						}
					}
				}
			}
		}
		return map[string]any{"ok": true, "targetId": target.ID, "url": finalURL, "title": title, "readyState": readyState, "frameId": res["frameId"]}, nil
	case "wait_for":
		sel := strings.TrimSpace(paramStr(params, "selector", ""))
		wantText := strings.TrimSpace(paramStr(params, "text", ""))
		waitMs := paramInt(params, "timeoutMs", 10000)
		if waitMs < 200 {
			waitMs = 200
		} else if waitMs > 30000 {
			waitMs = 30000
		}
		selJSON, _ := json.Marshal(sel)
		txtJSON, _ := json.Marshal(wantText)
		wantVisible := paramBool(params, "visible", false)
		expr := fmt.Sprintf(`(() => {
			const sel = %s, txt = %s;
			if (sel) {
				const el = document.querySelector(sel);
				if (!el) return {matched: false};
				const r = el.getBoundingClientRect();
				const visible = r.width > 0 && r.height > 0;
				return {matched: visible || !%t, tag: el.tagName, text: (el.innerText || "").trim().slice(0, 120)};
			}
			if (txt) return {matched: (document.body?.innerText || "").includes(txt)};
			return {matched: document.readyState === "complete", readyState: document.readyState};
		})()`, string(selJSON), string(txtJSON), wantVisible)
		for deadline := time.Now().Add(time.Duration(waitMs) * time.Millisecond); time.Now().Before(deadline); time.Sleep(150 * time.Millisecond) {
			res, err := cdpExec("Runtime.evaluate", map[string]any{"expression": expr, "returnByValue": true}, 5*time.Second)
			if err != nil {
				continue
			}
			if rObj, ok := res["result"].(map[string]any); ok {
				if m, ok := rObj["value"].(map[string]any); ok && paramBool(m, "matched", false) {
					m["ok"] = true
					m["targetId"] = target.ID
					return m, nil
				}
			}
		}
		return nil, fmt.Errorf("等待超过 %d 秒，已超时", waitMs/1000)
	case "snapshot":
		maxItems := paramInt(params, "maxElements", 80)
		if maxItems < 10 {
			maxItems = 10
		} else if maxItems > 200 {
			maxItems = 200
		}
		expr := fmt.Sprintf(`(() => {
			const q = 'a[href],button,input,textarea,select,[role="button"],[role="link"],[role="textbox"],[role="menuitem"],[role="tab"],[contenteditable="true"],[onclick]';
			const nodes = Array.from(document.querySelectorAll(q));
			const refs = Object.create(null);
			const elements = [];
			let idx = 0;
			for (const el of nodes) {
				if (elements.length >= %d) break;
				const r = el.getBoundingClientRect();
				if (r.width <= 1 || r.height <= 1) continue;
				const st = getComputedStyle(el);
				if (st.visibility === "hidden" || st.display === "none" || Number(st.opacity) === 0) continue;
				const ref = "e" + (++idx);
				refs[ref] = el;
				const tag = el.tagName.toLowerCase();
				const role = el.getAttribute("role") || "";
				const label = (el.getAttribute("aria-label") || el.innerText || el.getAttribute("placeholder") || el.getAttribute("title") || el.value || "").replace(/\s+/g, " ").trim().slice(0, 80);
				elements.push({ref, tag, ...(role ? {role} : {}), ...(el.type ? {type: String(el.type)} : {}), ...(label ? {text: label} : {}), ...(el.href ? {href: String(el.href).slice(0, 160)} : {}), x: Math.round(r.left + r.width / 2), y: Math.round(r.top + r.height / 2)});
			}
			window.__galiaisRefs = refs;
			return {ok: true, title: document.title, url: location.href, viewport: {w: window.innerWidth, h: window.innerHeight}, count: elements.length, elements};
		})()`, maxItems)
		res, err := cdpExec("Runtime.evaluate", map[string]any{"expression": expr, "returnByValue": true}, 15*time.Second)
		if err != nil {
			return nil, err
		}
		if rObj, ok := res["result"].(map[string]any); ok {
			if m, ok := rObj["value"].(map[string]any); ok {
				m["targetId"] = target.ID
				return m, nil
			}
		}
		return map[string]any{"ok": true, "targetId": target.ID, "elements": []any{}}, nil
	case "eval":
		expr := strings.TrimSpace(paramStr(params, "expression", ""))
		if expr == "" {
			return nil, fmt.Errorf("eval 需提供 expression")
		}
		res, err := cdpExec("Runtime.evaluate", map[string]any{"expression": expr, "returnByValue": true, "awaitPromise": true}, 15*time.Second)
		if err != nil {
			return nil, err
		}
		if exDetails, ok := res["exceptionDetails"].(map[string]any); ok {
			msg := paramStr(exDetails, "text", "JS 执行异常")
			if exObj, ok := exDetails["exception"].(map[string]any); ok {
				if desc := paramStr(exObj, "description", ""); desc != "" {
					msg = desc
				}
			}
			return nil, fmt.Errorf("%s", msg)
		}
		var val any
		if rObj, ok := res["result"].(map[string]any); ok {
			val = rObj["value"]
		}
		return map[string]any{"ok": true, "targetId": target.ID, "value": val}, nil
	case "read":
		expr := `(() => ({ title: document.title, url: location.href, text: (document.body?.innerText || "").slice(0, 16000), links: Array.from(document.querySelectorAll("a[href]")).slice(0, 40).map(a => ({ text: (a.innerText || "").trim().slice(0, 80), href: a.href })) }))()`
		res, err := cdpExec("Runtime.evaluate", map[string]any{"expression": expr, "returnByValue": true}, 15*time.Second)
		if err != nil {
			return nil, err
		}
		out := map[string]any{"ok": true, "targetId": target.ID}
		if rObj, ok := res["result"].(map[string]any); ok {
			if m, ok := rObj["value"].(map[string]any); ok {
				for k, v := range m {
					out[k] = v
				}
			}
		}
		return out, nil
	case "click":
		ref := strings.TrimSpace(paramStr(params, "ref", ""))
		sel := strings.TrimSpace(paramStr(params, "selector", ""))
		_, hasX := params["x"]
		_, hasY := params["y"]
		var x, y float64
		metaTag, metaText := "", ""
		if hasX && hasY {
			x = float64(paramInt(params, "x", 0))
			y = float64(paramInt(params, "y", 0))
		} else {
			if ref == "" && sel == "" {
				return nil, fmt.Errorf("click 需要 ref、selector 或坐标 x 和 y")
			}
			var lookup string
			if ref != "" {
				refJSON, _ := json.Marshal(ref)
				lookup = fmt.Sprintf(`(window.__galiaisRefs && window.__galiaisRefs[%s])`, string(refJSON))
			} else {
				selJSON, _ := json.Marshal(sel)
				lookup = fmt.Sprintf(`document.querySelector(%s)`, string(selJSON))
			}
			expr := fmt.Sprintf(`(() => { const el = %s; if (!el || !el.isConnected) return {ok:false, error:"未匹配到元素"}; el.scrollIntoView({block:"center", inline:"center"}); const r = el.getBoundingClientRect(); return {ok:true, tag:el.tagName, text:(el.innerText||"").trim().slice(0,80), x: Math.round(r.left + r.width / 2), y: Math.round(r.top + r.height / 2), zeroBox: r.width <= 0 || r.height <= 0}; })()`, lookup)
			loc, err := cdpExec("Runtime.evaluate", map[string]any{"expression": expr, "returnByValue": true}, 15*time.Second)
			if err != nil {
				return nil, err
			}
			rObj, _ := loc["result"].(map[string]any)
			m, _ := rObj["value"].(map[string]any)
			if !paramBool(m, "ok", false) {
				return nil, fmt.Errorf("%s", paramStr(m, "error", "点击失败"))
			}
			metaTag = paramStr(m, "tag", "")
			metaText = paramStr(m, "text", "")
			if paramBool(m, "zeroBox", false) {
				_, _ = cdpExec("Runtime.evaluate", map[string]any{
					"expression":    fmt.Sprintf(`(() => { const el = %s; el?.click(); })()`, lookup),
					"returnByValue": true,
				}, 10*time.Second)
				return map[string]any{"ok": true, "targetId": target.ID, "method": "dom_click", "tag": metaTag, "text": metaText}, nil
			}
			x = float64(paramInt(m, "x", 0))
			y = float64(paramInt(m, "y", 0))
		}
		btn := paramStr(params, "button", "left")
		clicks := paramInt(params, "clickCount", 1)
		if clicks < 1 {
			clicks = 1
		} else if clicks > 3 {
			clicks = 3
		}
		if _, err := cdpExec("Input.dispatchMouseEvent", map[string]any{"type": "mouseMoved", "x": x, "y": y}, 10*time.Second); err != nil {
			return nil, err
		}
		if _, err := cdpExec("Input.dispatchMouseEvent", map[string]any{"type": "mousePressed", "x": x, "y": y, "button": btn, "clickCount": clicks}, 10*time.Second); err != nil {
			return nil, err
		}
		if _, err := cdpExec("Input.dispatchMouseEvent", map[string]any{"type": "mouseReleased", "x": x, "y": y, "button": btn, "clickCount": clicks}, 10*time.Second); err != nil {
			return nil, err
		}
		return map[string]any{"ok": true, "targetId": target.ID, "method": "cdp_mouse", "x": x, "y": y, "tag": metaTag, "text": metaText}, nil
	case "type":
		ref := strings.TrimSpace(paramStr(params, "ref", ""))
		sel := strings.TrimSpace(paramStr(params, "selector", ""))
		txt := paramStr(params, "text", "")
		if ref == "" && sel == "" {
			return nil, fmt.Errorf("type 需提供 ref 或 selector")
		}
		clearFirst := paramBool(params, "clear", true)
		var lookup string
		if ref != "" {
			refJSON, _ := json.Marshal(ref)
			lookup = fmt.Sprintf(`(window.__galiaisRefs && window.__galiaisRefs[%s])`, string(refJSON))
		} else {
			selJSON, _ := json.Marshal(sel)
			lookup = fmt.Sprintf(`document.querySelector(%s)`, string(selJSON))
		}
		focusExpr := fmt.Sprintf(`(() => { const el = %s; if (!el || !el.isConnected) return {ok:false, error:"未匹配到输入框"}; el.scrollIntoView({block:"center"}); el.focus(); if (%t) { if (el.isContentEditable) el.textContent = ""; else { const setter = Object.getOwnPropertyDescriptor(Object.getPrototypeOf(el), "value")?.set; if (setter) setter.call(el, ""); else el.value = ""; el.dispatchEvent(new Event("input",{bubbles:true})); } } return {ok:true, tag:el.tagName}; })()`, lookup, clearFirst)
		focused, err := cdpExec("Runtime.evaluate", map[string]any{"expression": focusExpr, "returnByValue": true}, 15*time.Second)
		if err != nil {
			return nil, err
		}
		rObj, _ := focused["result"].(map[string]any)
		m, _ := rObj["value"].(map[string]any)
		if !paramBool(m, "ok", false) {
			return nil, fmt.Errorf("%s", paramStr(m, "error", "聚焦输入框失败"))
		}
		if txt != "" {
			if _, err := cdpExec("Input.insertText", map[string]any{"text": txt}, 15*time.Second); err != nil {
				return nil, err
			}
		}
		submit := paramBool(params, "submit", false)
		if submit {
			_, _ = cdpExec("Input.dispatchKeyEvent", map[string]any{"type": "keyDown", "key": "Enter", "code": "Enter", "windowsVirtualKeyCode": 13}, 5*time.Second)
			_, _ = cdpExec("Input.dispatchKeyEvent", map[string]any{"type": "keyUp", "key": "Enter", "code": "Enter", "windowsVirtualKeyCode": 13}, 5*time.Second)
		}
		return map[string]any{"ok": true, "targetId": target.ID, "tag": paramStr(m, "tag", ""), "chars": len([]rune(txt)), "submitted": submit}, nil
	case "press":
		key := strings.TrimSpace(paramStr(params, "key", ""))
		if key == "" {
			return nil, fmt.Errorf("press 需提供 key")
		}
		vkMap := map[string]int{"Enter": 13, "Escape": 27, "Tab": 9, "Backspace": 8, "Space": 32, "ArrowUp": 38, "ArrowDown": 40, "ArrowLeft": 37, "ArrowRight": 39}
		down := map[string]any{"type": "keyDown", "key": key, "code": key}
		up := map[string]any{"type": "keyUp", "key": key, "code": key}
		if vk := vkMap[key]; vk > 0 {
			down["windowsVirtualKeyCode"] = vk
			up["windowsVirtualKeyCode"] = vk
		}
		if _, err := cdpExec("Input.dispatchKeyEvent", down, 10*time.Second); err != nil {
			return nil, err
		}
		if _, err := cdpExec("Input.dispatchKeyEvent", up, 10*time.Second); err != nil {
			return nil, err
		}
		return map[string]any{"ok": true, "targetId": target.ID, "key": key}, nil
	case "scroll":
		dir := strings.ToLower(strings.TrimSpace(paramStr(params, "direction", "")))
		dx := paramInt(params, "deltaX", 0)
		dy := paramInt(params, "deltaY", 0)
		if dy == 0 {
			if dir == "up" {
				dy = -500
			} else if dir == "down" {
				dy = 500
			}
		}
		expr := fmt.Sprintf(`(() => { window.scrollBy(%d, %d); return {x: window.scrollX, y: window.scrollY}; })()`, dx, dy)
		if dir == "top" {
			expr = `(() => { window.scrollTo({top: 0, behavior: "instant"}); return {x: window.scrollX, y: window.scrollY}; })()`
		} else if dir == "bottom" {
			expr = `(() => { window.scrollTo({top: document.body.scrollHeight, behavior: "instant"}); return {x: window.scrollX, y: window.scrollY}; })()`
		}
		res, err := cdpExec("Runtime.evaluate", map[string]any{"expression": expr, "returnByValue": true}, 10*time.Second)
		if err != nil {
			return nil, err
		}
		out := map[string]any{"ok": true, "targetId": target.ID}
		if rObj, ok := res["result"].(map[string]any); ok {
			if m, ok := rObj["value"].(map[string]any); ok {
				for k, v := range m {
					out[k] = v
				}
			}
		}
		return out, nil
	case "webmcp_list":
		res, err := cdpExec("Runtime.evaluate", map[string]any{"expression": webMcpDiscoverJS, "returnByValue": true, "awaitPromise": true}, 15*time.Second)
		if err != nil {
			return nil, err
		}
		if rObj, ok := res["result"].(map[string]any); ok {
			if m, ok := rObj["value"].(map[string]any); ok {
				m["targetId"] = target.ID
				return m, nil
			}
		}
		return map[string]any{"ok": true, "targetId": target.ID, "tools": []any{}}, nil
	case "webmcp_call":
		toolName := strings.TrimSpace(paramStr(params, "tool", paramStr(params, "name", "")))
		if toolName == "" {
			return nil, fmt.Errorf("webmcp_call 需提供 tool 名称")
		}
		toolArgs, _ := params["arguments"].(map[string]any)
		if toolArgs == nil {
			toolArgs = map[string]any{}
		}
		expr := buildWebMcpCallJS(toolName, toolArgs)
		res, err := cdpExec("Runtime.evaluate", map[string]any{"expression": expr, "returnByValue": true, "awaitPromise": true}, 20*time.Second)
		if err != nil {
			return nil, err
		}
		if rObj, ok := res["result"].(map[string]any); ok {
			if m, ok := rObj["value"].(map[string]any); ok {
				m["targetId"] = target.ID
				return m, nil
			}
		}
		return map[string]any{"ok": true, "targetId": target.ID}, nil
	case "screenshot":
		res, err := cdpExec("Page.captureScreenshot", map[string]any{"format": "jpeg", "quality": 75}, 15*time.Second)
		if err != nil {
			return nil, err
		}
		return map[string]any{
			"ok":          true,
			"targetId":    target.ID,
			"title":       target.Title,
			"url":         target.URL,
			"mimeType":    "image/jpeg",
			"imageBase64": res["data"],
		}, nil
	default:
		return nil, fmt.Errorf("未知浏览器动作: %s", act)
	}
}
