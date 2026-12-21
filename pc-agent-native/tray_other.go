//go:build !windows

package main

import (
	"bufio"
	"context"
	"fmt"
	"os"
	"os/exec"
	"runtime"
	"strings"
	"sync/atomic"
	"time"
)

// Only fixed, local UI events cross this pipe. The pairing URL never enters the menu helper.
type TrayController struct {
	agent  *DesktopAgent
	active atomic.Bool
	cancel context.CancelFunc
	doneCh chan struct{}
}

func trayCommand(ctx context.Context) *exec.Cmd {
	switch runtime.GOOS {
	case "darwin":
		return exec.CommandContext(ctx, "/usr/bin/osascript", "-l", "JavaScript", "-e", macStatusMenu)
	case "linux":
		if os.Getenv("DISPLAY") == "" && os.Getenv("WAYLAND_DISPLAY") == "" {
			return nil
		}
		return exec.CommandContext(ctx, "python3", "-I", "-u", "-c", linuxStatusMenu)
	}
	return nil
}

func startSystemTray(agent *DesktopAgent, consoleVisible bool, onQuit func()) *TrayController {
	ctx, cancel := context.WithCancel(context.Background())
	cmd := trayCommand(ctx)
	if cmd == nil {
		cancel()
		return nil
	}
	stdout, err := cmd.StdoutPipe()
	if err != nil || cmd.Start() != nil {
		cancel()
		return nil
	}
	t := &TrayController{agent: agent, cancel: cancel, doneCh: make(chan struct{})}
	ready := make(chan struct{})
	go func() {
		defer close(t.doneCh)
		defer cancel()
		events := bufio.NewScanner(stdout)
		for events.Scan() {
			switch events.Text() {
			case "ready":
				if t.active.CompareAndSwap(false, true) {
					close(ready)
				}
			case "open":
				if t.Active() && ctx.Err() == nil && agent != nil {
					openURLInBrowser(agent.localPairUIURL())
				}
			case "rescan_usb":
				if t.Active() && ctx.Err() == nil && agent != nil && agent.usbWatcher != nil {
					agent.usbWatcher.ForceRescan()
				}
			case "toggle_stop":
				if t.Active() && ctx.Err() == nil && agent != nil {
					paused, err := agent.toggleEmergencyStop()
					if err == nil {
						if paused {
							t.Notify("PurrCat 电脑代理", "急停保护已开启，已暂停所有远程操控")
						} else {
							t.Notify("PurrCat 电脑代理", "已解除急停保护，恢复正常运行")
						}
					}
				}
			case "open_cfg":
				if t.Active() && ctx.Err() == nil && agent != nil {
					openDirectoryInShell(agent.cfgDir)
				}
			case "quit":
				if t.Active() && ctx.Err() == nil {
					onQuit()
					cancel()
				}
			}
		}
		t.active.Store(false)
		cancel()
		_ = cmd.Wait()
	}()
	select {
	case <-ready:
		return t
	case <-time.After(2 * time.Second):
		t.Stop()
	case <-t.doneCh:
	}
	return nil
}

func (t *TrayController) Active() bool { return t != nil && t.active.Load() }

// The local page reads current state on every open. No sensitive labels are cached in the shell.
func (t *TrayController) Refresh() {}

func (t *TrayController) Notify(title, body string) { sendNonWinOrNoopNotify(title, body) }
func (t *TrayController) Stop() {
	if t == nil {
		return
	}
	t.cancel()
	<-t.doneCh
}

func sendNonWinOrNoopNotify(title, body string) {
	if title == "" && body == "" {
		return
	}
	go func() {
		if err := sendDesktopNotification(title, body); err != nil {
			fmt.Fprintln(os.Stderr, "系统通知不可用，请查看电脑代理状态页")
		}
	}()
}

func sendDesktopNotification(title, body string) error {
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	switch runtime.GOOS {
	case "darwin":
		// Arguments are data, including quotes and line breaks in device names.
		return exec.CommandContext(ctx, "/usr/bin/osascript", "-e", `on run argv
display notification (item 2 of argv) with title (item 1 of argv)
end run`, title, body).Run()
	case "linux":
		escape := strings.NewReplacer("&", "&amp;", "<", "&lt;", ">", "&gt;")
		return exec.CommandContext(ctx, "notify-send", "-a", "PurrCat Desktop Agent", "--", title, escape.Replace(body)).Run()
	}
	return fmt.Errorf("系统不支持通知")
}

const linuxStatusMenu = `
import gi, os, sys
gi.require_version("Gtk", "3.0")
from gi.repository import Gtk, GLib
try:
    gi.require_version("AyatanaAppIndicator3", "0.1")
    from gi.repository import AyatanaAppIndicator3 as Indicator
except (ValueError, ImportError):
    gi.require_version("AppIndicator3", "0.1")
    from gi.repository import AppIndicator3 as Indicator
parent = os.getppid()
menu = Gtk.Menu()
entries = [
    ("打开 Sol 控制台与配对页", "open"),
    ("立即扫描 USB 手机", "rescan_usb"),
    ("切换急停保护", "toggle_stop"),
    ("打开配置目录", "open_cfg"),
    (None, None),
    ("退出电脑代理", "quit"),
]
for label, event in entries:
    if label is None:
        menu.append(Gtk.SeparatorMenuItem())
        continue
    item = Gtk.MenuItem(label=label)
    item.connect("activate", lambda _, event=event: print(event))
    menu.append(item)
menu.show_all()
icon_name = "purrcat-desktop" if Gtk.IconTheme.get_default() and Gtk.IconTheme.get_default().has_icon("purrcat-desktop") else "computer"
icon = Indicator.Indicator.new("purrcat", icon_name, Indicator.IndicatorCategory.APPLICATION_STATUS)
icon.set_title("PurrCat 电脑代理")
icon.set_menu(menu)
icon.connect("connection-changed", lambda _, connected: print("ready") if connected else Gtk.main_quit())
icon.set_status(Indicator.IndicatorStatus.ACTIVE)
def alive():
    if os.getppid() == parent: return True
    Gtk.main_quit()
    return False
GLib.timeout_add_seconds(2, alive)
Gtk.main()
`

const macStatusMenu = `
ObjC.import('AppKit')
ObjC.bindFunction('getppid', ['int', []])
const parent = $.getppid()
const app = $.NSApplication.sharedApplication
app.setActivationPolicy($.NSApplicationActivationPolicyAccessory)
function send(message) {
    $.NSFileHandle.fileHandleWithStandardOutput.writeData($(message+'\n').dataUsingEncoding($.NSUTF8StringEncoding))
}
ObjC.registerSubclass({
    name:'PurrCatMenuTarget', superclass:'NSObject', methods:{
        'pair:':{types:['void',['id']],implementation:function(){send('open')}},
        'exitAgent:':{types:['void',['id']],implementation:function(){send('quit')}}
    }
})
const target = $.PurrCatMenuTarget.alloc.init
const item = $.NSStatusBar.systemStatusBar.statusItemWithLength($.NSVariableStatusItemLength)
item.button.title = 'PurrCat'
const menu = $.NSMenu.alloc.init
function entry(label,selector){
    const row = $.NSMenuItem.alloc.initWithTitleActionKeyEquivalent(label,selector,'')
    row.target=target
    menu.addItem(row)
}
entry('打开配对与状态页','pair:')
entry('退出电脑代理','exitAgent:')
item.menu = menu
app.finishLaunching
send('ready')
while ($.getppid() === parent){
    const event=app.nextEventMatchingMaskUntilDateInModeDequeue($.NSEventMaskAny,$.NSDate.dateWithTimeIntervalSinceNow(1),$.NSDefaultRunLoopMode,true)
    if (event && !event.isNil()) app.sendEvent(event)
}
`
