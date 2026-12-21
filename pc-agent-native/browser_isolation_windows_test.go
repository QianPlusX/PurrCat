package main

import (
	"encoding/json"
	"fmt"
	"net/http"
	"os"
	"path/filepath"
	"syscall"
	"testing"
	"time"
	"unsafe"
)

func TestRealBackgroundBrowser(t *testing.T) {
	if os.Getenv("GALIAIS_TEST_REAL_BROWSER") != "1" {
		t.Skip("需要本机 Chromium 浏览器")
	}
	profile := t.TempDir()
	user32 := syscall.NewLazyDLL("user32.dll")
	focus := user32.NewProc("GetForegroundWindow")
	cursor := user32.NewProc("GetCursorPos")
	type point struct{ x, y int32 }
	position := func() point {
		var p point
		cursor.Call(uintptr(unsafe.Pointer(&p)))
		return p
	}
	window, _, _ := focus.Call()
	mouse := position()
	run := func(params map[string]any) map[string]any {
		t.Helper()
		r, err := browserCDPAt(params, 0, true, profile)
		if err != nil {
			t.Fatal(err)
		}
		return r
	}
	run(map[string]any{"action": "launch"})
	port, err := privateBrowserPort(filepath.Join(profile, ".galiais-pc-agent", "headless-browser"))
	if err != nil {
		t.Fatal(err)
	}
	base := fmt.Sprintf("http://127.0.0.1:%d", port)
	defer func() {
		r, err := http.Get(base + "/json/version")
		if err != nil {
			return
		}
		defer r.Body.Close()
		var v map[string]string
		if json.NewDecoder(r.Body).Decode(&v) == nil {
			_, _ = sendCdpCommand(v["webSocketDebuggerUrl"], "Browser.close", nil, time.Second)
		}
		for i := 0; i < 50; i++ {
			if _, err := fetchCdpTargets(port); err != nil {
				break
			}
			time.Sleep(50 * time.Millisecond)
		}
		time.Sleep(300 * time.Millisecond)
	}()
	tab := run(map[string]any{"action": "open", "url": "about:blank"})["id"]
	run(map[string]any{"action": "eval", "targetId": tab, "expression": "document.body.innerHTML='<input id=f><button onclick=this.textContent=42>go</button>'"})
	run(map[string]any{"action": "type", "targetId": tab, "selector": "#f", "text": "独立输入"})
	run(map[string]any{"action": "click", "targetId": tab, "selector": "button"})
	result := run(map[string]any{"action": "eval", "targetId": tab, "expression": "f.value+' '+document.querySelector('button').textContent"})
	if result["value"] != "独立输入 42" {
		t.Fatal(result)
	}
	if shot := run(map[string]any{"action": "screenshot", "targetId": tab}); len(shot["imageBase64"].(string)) == 0 {
		t.Fatal("缺少截图")
	}
	r, err := http.Get(base + "/json/close/" + tab.(string))
	if err != nil {
		t.Fatal(err)
	}
	r.Body.Close()
	for _, id := range []any{tab, ""} {
		if _, err := browserCDPAt(map[string]any{"action": "type", "targetId": id, "selector": "input", "text": "lost"}, 0, true, profile); err == nil {
			t.Fatal("过期目标仍可输入")
		}
	}
	after, _, _ := focus.Call()
	if window != after || mouse != position() {
		t.Fatal("前台窗口或鼠标位置改变")
	}
	t.Log("真实后台浏览器输入、点击和截图通过，前台窗口和鼠标保持原位，失效目标已拒绝")
}
