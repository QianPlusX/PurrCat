package com.galiais.agent.engine.mobile;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.app.UiAutomation;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Point;
import android.graphics.Rect;
import android.hardware.display.DisplayManager;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.Build;
import android.os.Bundle;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.Process;
import android.os.SystemClock;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructPollfd;
import android.view.Display;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import androidx.annotation.Keep;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * PurrCat 常驻零子进程特权控制守护宿主（通过 app_process 以 UID 0 / UID 2000 启动）：
 * - 直接调用系统 Binder API：InputManager.injectInputEvent（主屏/副屏毫秒级点击、滑动、拖拽、双指缩放、按键、ASCII 输入）、
 *   ScreenCapture/SurfaceControl 内存截屏、非破坏性 UiAutomation（FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES）毫秒级 UI 树与 Unicode 文本输入、
 *   以及 Android 10+ 后台免焦点剪贴板读写；
 * - 通过 Peer-Credential 校验的本地 Unix LocalSocket 帧协议通信，断开即自动清理全部句柄并退出，零残留。
 */
@Keep
public final class MobileControlHost {
    private static final int INJECT_WAIT_FOR_FINISH = 2;
    private static final int FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES = 1;
    private static final int MAX_FRAME_BYTES = 16 * 1024 * 1024;

    private final Context context;
    private final Object inputManager;
    private final Method injectMethod;
    private final Method setDisplayIdMethod;
    private final KeyCharacterMap keyCharacterMap;
    private HandlerThread uiAutoThread;
    private UiAutomation uiAutomation;
    private boolean screenshotAvailable = true;
    private final StructPollfd peer = new StructPollfd();
    private boolean mutationAttempted;
    private MotionEvent activeTouch;

    public static void main(String[] args) throws Exception {
        if (args.length != 1 || !(Process.myUid() == 0 || Process.myUid() == 2000)) {
            throw new IllegalStateException("MobileControlHost 仅允许在 Root 或 Shizuku 身份下运行");
        }
        Looper.prepareMainLooper();
        Context ctx = createSystemContext();
        MobileControlHost host = new MobileControlHost(ctx);
        try (LocalSocket socket = new LocalSocket()) {
            socket.connect(new LocalSocketAddress(args[0]));
            DataInputStream in = new DataInputStream(socket.getInputStream());
            DataOutputStream out = new DataOutputStream(socket.getOutputStream());
            host.peer.fd = socket.getFileDescriptor();
            host.peer.events = (short) OsConstants.POLLIN;
            host.serveLoop(in, out);
        } finally {
            host.cleanup();
        }
    }

    private static Context createSystemContext() throws Exception {
        Class<?> at = Class.forName("android.app.ActivityThread");
        Object thread = at.getMethod("systemMain").invoke(null);
        Context ctx = (Context) at.getMethod("getSystemContext").invoke(thread);
        if (Process.myUid() == 2000) {
            try {
                return ctx.createPackageContext("com.android.shell", 0);
            } catch (Throwable ignored) {
                return ctx;
            }
        }
        return ctx;
    }

    private MobileControlHost(Context context) {
        this.context = context;
        Object[] im = resolveInputInjector();
        this.inputManager = im[0];
        this.injectMethod = (Method) im[1];
        Method setDisp = null;
        try {
            setDisp = InputEvent.class.getMethod("setDisplayId", int.class);
        } catch (Throwable ignored) {
        }
        this.setDisplayIdMethod = setDisp;
        this.keyCharacterMap = KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD);
    }

    private static Object[] resolveInputInjector() {
        // Android 14+ 优先 InputManagerGlobal，Android 10-13 回退 InputManager.getInstance()
        String[] classes = {
                "android.hardware.input.InputManagerGlobal",
                "android.hardware.input.InputManager",
        };
        for (String name : classes) {
            try {
                Class<?> cls = Class.forName(name);
                Object inst = cls.getMethod("getInstance").invoke(null);
                if (inst != null) {
                    Method m = cls.getMethod("injectInputEvent", InputEvent.class, int.class);
                    return new Object[]{inst, m};
                }
            } catch (Throwable ignored) {
            }
        }
        try {
            Class<?> sm = Class.forName("android.os.ServiceManager");
            IBinder binder = (IBinder) sm.getMethod("getService", String.class).invoke(null, "input");
            Class<?> stub = Class.forName("android.hardware.input.IInputManager$Stub");
            Object iface = stub.getMethod("asInterface", IBinder.class).invoke(null, binder);
            if (iface != null) {
                Method m = iface.getClass().getMethod("injectInputEvent", InputEvent.class, int.class);
                return new Object[]{iface, m};
            }
        } catch (Throwable ignored) {
        }
        return new Object[]{null, null};
    }

    private void serveLoop(DataInputStream in, DataOutputStream out) throws Exception {
        // 握手帧：上报 UID 与原生能力位
        JSONObject hello = new JSONObject()
                .put("ok", true)
                .put("uid", Process.myUid())
                .put("sdkInt", Build.VERSION.SDK_INT)
                .put("input", inputManager != null && injectMethod != null)
                .put("displayRouting", setDisplayIdMethod != null)
                .put("screenshot", screenshotAvailable)
                .put("clipboard", true);
        writeResponse(out, hello, null);

        while (true) {
            int reqLen;
            try {
                reqLen = in.readInt();
            } catch (java.io.EOFException eof) {
                break;
            }
            if (reqLen <= 0 || reqLen > MAX_FRAME_BYTES) break;
            byte[] reqBytes = new byte[reqLen];
            in.readFully(reqBytes);
            JSONObject req;
            try {
                req = new JSONObject(new String(reqBytes, StandardCharsets.UTF_8));
            } catch (Exception badJson) {
                writeResponse(out, new JSONObject().put("ok", false).put("error", "invalid json"), null);
                continue;
            }
            String cmd = req.optString("cmd", "").trim();
            if ("shutdown".equals(cmd)) {
                writeResponse(out, new JSONObject().put("ok", true), null);
                break;
            }
            mutationAttempted = false;
            try {
                waitForPeer(0);
                handleCommand(cmd, req, out);
            } catch (Throwable err) {
                cancelActiveTouch();
                Throwable cause = err.getCause() != null ? err.getCause() : err;
                writeResponse(out, new JSONObject()
                        .put("ok", false)
                        .put("notExecuted", !mutationAttempted)
                        .put("error", cause.getMessage() != null ? cause.getMessage() : cause.toString()), null);
            }
        }
    }

    // 帧协议严格串行。当前请求完成前，连接可读意味着对端已断开或协议异常。
    private void waitForPeer(long delayMs) throws Exception {
        if (Os.poll(new StructPollfd[]{peer}, (int) Math.max(0L, delayMs)) != 0) {
            throw new java.io.EOFException("手机操控连接已关闭");
        }
    }

    private void beforeMutation() throws Exception {
        waitForPeer(0);
        mutationAttempted = true;
    }

    private void cancelActiveTouch() {
        MotionEvent event = activeTouch;
        activeTouch = null;
        if (event == null) return;
        try {
            event.setAction(MotionEvent.ACTION_CANCEL);
            injectMethod.invoke(inputManager, event, INJECT_WAIT_FOR_FINISH);
        } catch (Exception ignored) {
            // 设备可能已移除。绝不改投主屏。
        } finally {
            event.recycle();
        }
    }

    private static void writeResponse(DataOutputStream out, JSONObject meta, byte[] binary) throws Exception {
        byte[] metaBytes = meta.toString().getBytes(StandardCharsets.UTF_8);
        out.writeInt(metaBytes.length);
        out.write(metaBytes);
        if (binary != null && binary.length > 0) {
            out.writeInt(binary.length);
            out.write(binary);
        } else {
            out.writeInt(0);
        }
        out.flush();
    }

    private void handleCommand(String cmd, JSONObject req, DataOutputStream out) throws Exception {
        switch (cmd) {
            case "ping": {
                writeResponse(out, new JSONObject()
                        .put("ok", true)
                        .put("uid", Process.myUid())
                        .put("input", inputManager != null && injectMethod != null)
                        .put("screenshot", screenshotAvailable)
                        .put("uiAutomation", uiAutomation != null), null);
                break;
            }
            case "tap": {
                int x = req.getInt("x");
                int y = req.getInt("y");
                int displayId = req.optInt("displayId", Display.DEFAULT_DISPLAY);
                long durationMs = Math.max(20L, Math.min(3000L, req.optLong("durationMs", 55L)));
                boolean doubleTap = req.optBoolean("doubleTap", false);
                injectTap(displayId, x, y, durationMs);
                if (doubleTap) {
                    waitForPeer(85L);
                    injectTap(displayId, x, y, 50L);
                }
                writeResponse(out, new JSONObject().put("ok", true), null);
                break;
            }
            case "swipe": {
                int displayId = req.optInt("displayId", Display.DEFAULT_DISPLAY);
                int x1 = req.getInt("x1"), y1 = req.getInt("y1");
                int x2 = req.getInt("x2"), y2 = req.getInt("y2");
                long holdMs = Math.max(0L, Math.min(2000L, req.optLong("holdMs", 0L)));
                long durationMs = Math.max(60L, Math.min(3000L, req.optLong("durationMs", 300L)));
                injectSwipe(displayId, x1, y1, x2, y2, holdMs, durationMs);
                writeResponse(out, new JSONObject().put("ok", true), null);
                break;
            }
            case "pinch": {
                int displayId = req.optInt("displayId", Display.DEFAULT_DISPLAY);
                JSONArray f1 = req.getJSONArray("finger1");
                JSONArray f2 = req.getJSONArray("finger2");
                long durationMs = Math.max(100L, Math.min(2500L, req.optLong("durationMs", 360L)));
                injectPinch(
                        displayId,
                        f1.getInt(0), f1.getInt(1), f1.getInt(2), f1.getInt(3),
                        f2.getInt(0), f2.getInt(1), f2.getInt(2), f2.getInt(3),
                        durationMs);
                writeResponse(out, new JSONObject().put("ok", true), null);
                break;
            }
            case "key": {
                int displayId = req.optInt("displayId", Display.DEFAULT_DISPLAY);
                int keyCode = req.getInt("keyCode");
                int metaState = req.optInt("metaState", 0);
                injectKey(displayId, keyCode, metaState);
                writeResponse(out, new JSONObject().put("ok", true), null);
                break;
            }
            case "text_ascii": {
                int displayId = req.optInt("displayId", Display.DEFAULT_DISPLAY);
                String text = req.getString("text");
                boolean clearFirst = req.optBoolean("clearFirst", false);
                boolean submit = req.optBoolean("submit", false);
                if (clearFirst) {
                    injectKey(displayId, KeyEvent.KEYCODE_A, KeyEvent.META_CTRL_ON | KeyEvent.META_CTRL_LEFT_ON);
                    waitForPeer(30L);
                    injectKey(displayId, KeyEvent.KEYCODE_DEL, 0);
                    waitForPeer(30L);
                }
                injectAsciiText(displayId, text);
                if (submit) {
                    waitForPeer(40L);
                    injectKey(displayId, KeyEvent.KEYCODE_ENTER, 0);
                }
                writeResponse(out, new JSONObject().put("ok", true).put("length", text.length()), null);
                break;
            }
            case "clipboard_read": {
                String text = readClipboard();
                writeResponse(out, new JSONObject().put("ok", true).put("text", text), null);
                break;
            }
            case "clipboard_write": {
                String text = req.optString("text", "");
                beforeMutation();
                writeClipboard(text);
                writeResponse(out, new JSONObject().put("ok", true).put("length", text.length()), null);
                break;
            }
            case "clipboard_clear": {
                beforeMutation();
                clearClipboard();
                writeResponse(out, new JSONObject().put("ok", true), null);
                break;
            }
            case "screenshot": {
                int maxWidth = Math.max(360, Math.min(1440, req.optInt("maxWidth", 720)));
                int quality = Math.max(40, Math.min(95, req.optInt("quality", 78)));
                JSONArray cropJson = req.optJSONArray("crop");
                int[] crop = null;
                if (cropJson != null && cropJson.length() >= 4) {
                    crop = new int[]{cropJson.optInt(0), cropJson.optInt(1), cropJson.optInt(2), cropJson.optInt(3)};
                }
                handleScreenshot(maxWidth, quality, crop, out);
                break;
            }
            case "screen_info": {
                int displayId = req.optInt("displayId", Display.DEFAULT_DISPLAY);
                DisplayManager dm = (DisplayManager) context.getSystemService(Context.DISPLAY_SERVICE);
                Display d = dm == null ? null : dm.getDisplay(displayId);
                Point pt = getDisplaySize();
                int rotation = 0;
                if (d != null) {
                    @SuppressWarnings("deprecation")
                    Point tmp = new Point();
                    d.getRealSize(tmp);
                    if (tmp.x > 0 && tmp.y > 0) pt = tmp;
                    rotation = d.getRotation();
                }
                writeResponse(out, new JSONObject().put("ok", true).put("width", pt.x).put("height", pt.y).put("rotation", rotation), null);
                break;
            }
            case "foreground_package": {
                int displayId = req.optInt("displayId", Display.DEFAULT_DISPLAY);
                String pkg = readForegroundPackageFast(displayId);
                writeResponse(out, new JSONObject().put("ok", !pkg.isEmpty()).put("packageName", pkg), null);
                break;
            }
            case "node_action": {
                if (req.optInt("displayId") > 0 && Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
                    writeResponse(out, new JSONObject().put("ok", false).put("notExecuted", true), null);
                    break;
                }
                int displayId = req.optInt("displayId", Display.DEFAULT_DISPLAY);
                int left = req.getInt("left"), top = req.getInt("top"), right = req.getInt("right"), bottom = req.getInt("bottom");
                String text = req.optString("text", "");
                String actionName = req.optString("actionName", "click");
                boolean ok = performNodeActionViaUiAutomation(displayId, left, top, right, bottom, text, actionName);
                writeResponse(out, new JSONObject().put("ok", ok).put("notExecuted", !mutationAttempted), null);
                break;
            }
            case "global_action": {
                String actionName = req.optString("actionName", "");
                boolean ok = performGlobalActionViaUiAutomation(actionName);
                writeResponse(out, new JSONObject().put("ok", ok).put("notExecuted", !mutationAttempted), null);
                break;
            }
            case "ui_tree": {
                int maxNodes = Math.max(10, Math.min(240, req.optInt("maxNodes", 140)));
                boolean allWindows = req.optBoolean("allWindows", false);
                int displayId = req.optInt("displayId", Display.DEFAULT_DISPLAY);
                JSONObject res = dumpUiTreeInMemory(maxNodes, allWindows, displayId);
                writeResponse(out, res, null);
                break;
            }
            case "type_unicode": {
                if (req.optInt("displayId") > 0 && Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
                    writeResponse(out, new JSONObject().put("ok", false).put("notExecuted", true), null);
                    break;
                }
                String text = req.getString("text");
                boolean clearFirst = req.optBoolean("clearFirst", false);
                boolean submit = req.optBoolean("submit", false);
                boolean allowPasswordInput = req.optBoolean("allowPasswordInput", false);
                int displayId = req.optInt("displayId", Display.DEFAULT_DISPLAY);
                boolean ok = typeUnicodeViaUiAutomation(text, clearFirst, submit, displayId, allowPasswordInput);
                writeResponse(out, new JSONObject().put("ok", ok).put("notExecuted", !mutationAttempted).put("length", text.length()), null);
                break;
            }
            default:
                writeResponse(out, new JSONObject().put("ok", false).put("error", "unknown cmd: " + cmd), null);
        }
    }

    // ==================== 1. 直接 Binder 输入注入（零子进程） ====================

    private void injectEvent(InputEvent event, int displayId) throws Exception {
        if (inputManager == null || injectMethod == null) {
            throw new IllegalStateException("InputManager 注入接口不可用");
        }
        if (displayId > 0) {
            if (setDisplayIdMethod == null) {
                throw new IllegalStateException("当前系统不支持按 displayId 路由输入事件");
            }
            setDisplayIdMethod.invoke(event, displayId);
        }
        if (!(event instanceof KeyEvent) || ((KeyEvent) event).getAction() != KeyEvent.ACTION_UP) {
            beforeMutation();
        }
        if (event instanceof MotionEvent) {
            if (activeTouch != null) activeTouch.recycle();
            activeTouch = MotionEvent.obtain((MotionEvent) event);
        }
        Object ok = injectMethod.invoke(inputManager, event, INJECT_WAIT_FOR_FINISH);
        if (Boolean.FALSE.equals(ok)) {
            throw new IllegalStateException("系统拒绝注入输入事件");
        }
        if (activeTouch != null && activeTouch.getActionMasked() == MotionEvent.ACTION_UP) {
            activeTouch.recycle();
            activeTouch = null;
        }
    }

    private void injectTouch(int displayId, long downTime, long eventTime, int action, float x, float y, float pressure) throws Exception {
        MotionEvent ev = MotionEvent.obtain(
                downTime, eventTime, action, x, y, pressure, 1.0f,
                0, 1.0f, 1.0f, 0, 0);
        ev.setSource(InputDevice.SOURCE_TOUCHSCREEN);
        try {
            injectEvent(ev, displayId);
        } finally {
            ev.recycle();
        }
    }

    private void injectTap(int displayId, int x, int y, long durationMs) throws Exception {
        long downTime = SystemClock.uptimeMillis();
        injectTouch(displayId, downTime, downTime, MotionEvent.ACTION_DOWN, x, y, 1.0f);
        if (durationMs > 0L) waitForPeer(durationMs);
        injectTouch(displayId, downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, x, y, 0.0f);
    }

    private void injectSwipe(int displayId, int x1, int y1, int x2, int y2, long holdMs, long durationMs) throws Exception {
        long downTime = SystemClock.uptimeMillis();
        injectTouch(displayId, downTime, downTime, MotionEvent.ACTION_DOWN, x1, y1, 1.0f);
        if (holdMs > 0L) waitForPeer(holdMs);
        int steps = (int) Math.max(4L, Math.min(80L, durationMs / 10L));
        long startMove = SystemClock.uptimeMillis();
        for (int i = 1; i <= steps; i++) {
            float t = (float) i / (float) steps;
            float cx = x1 + (x2 - x1) * t;
            float cy = y1 + (y2 - y1) * t;
            long targetTime = startMove + (long) (durationMs * t);
            long sleepMs = targetTime - SystemClock.uptimeMillis();
            if (sleepMs > 0L) waitForPeer(sleepMs);
            injectTouch(displayId, downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE, cx, cy, 1.0f);
        }
        injectTouch(displayId, downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, x2, y2, 0.0f);
    }

    private void injectPinch(
            int displayId,
            int x1s, int y1s, int x1e, int y1e,
            int x2s, int y2s, int x2e, int y2e,
            long durationMs) throws Exception {
        MotionEvent.PointerProperties[] props = new MotionEvent.PointerProperties[]{
                new MotionEvent.PointerProperties(), new MotionEvent.PointerProperties(),
        };
        props[0].id = 0;
        props[0].toolType = MotionEvent.TOOL_TYPE_FINGER;
        props[1].id = 1;
        props[1].toolType = MotionEvent.TOOL_TYPE_FINGER;

        MotionEvent.PointerCoords[] coords = new MotionEvent.PointerCoords[]{
                new MotionEvent.PointerCoords(), new MotionEvent.PointerCoords(),
        };
        coords[0].x = x1s; coords[0].y = y1s; coords[0].pressure = 1.0f; coords[0].size = 1.0f;
        coords[1].x = x2s; coords[1].y = y2s; coords[1].pressure = 1.0f; coords[1].size = 1.0f;

        long downTime = SystemClock.uptimeMillis();
        injectMultiTouch(displayId, downTime, downTime, MotionEvent.ACTION_DOWN, 1, props, coords);
        int p2Down = MotionEvent.ACTION_POINTER_DOWN | (1 << MotionEvent.ACTION_POINTER_INDEX_SHIFT);
        injectMultiTouch(displayId, downTime, SystemClock.uptimeMillis(), p2Down, 2, props, coords);

        int steps = (int) Math.max(6L, Math.min(60L, durationMs / 12L));
        long start = SystemClock.uptimeMillis();
        for (int i = 1; i <= steps; i++) {
            float t = (float) i / (float) steps;
            coords[0].x = x1s + (x1e - x1s) * t;
            coords[0].y = y1s + (y1e - y1s) * t;
            coords[1].x = x2s + (x2e - x2s) * t;
            coords[1].y = y2s + (y2e - y2s) * t;
            long wait = (start + (long) (durationMs * t)) - SystemClock.uptimeMillis();
            if (wait > 0L) waitForPeer(wait);
            injectMultiTouch(displayId, downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE, 2, props, coords);
        }
        int p2Up = MotionEvent.ACTION_POINTER_UP | (1 << MotionEvent.ACTION_POINTER_INDEX_SHIFT);
        injectMultiTouch(displayId, downTime, SystemClock.uptimeMillis(), p2Up, 2, props, coords);
        injectMultiTouch(displayId, downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, 1, props, coords);
    }

    private void injectMultiTouch(
            int displayId, long downTime, long eventTime, int action, int count,
            MotionEvent.PointerProperties[] props, MotionEvent.PointerCoords[] coords) throws Exception {
        MotionEvent ev = MotionEvent.obtain(
                downTime, eventTime, action, count, props, coords,
                0, 0, 1.0f, 1.0f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0);
        try {
            injectEvent(ev, displayId);
        } finally {
            ev.recycle();
        }
    }

    private void injectKey(int displayId, int keyCode, int metaState) throws Exception {
        long now = SystemClock.uptimeMillis();
        KeyEvent down = new KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0, metaState,
                KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD);
        KeyEvent up = new KeyEvent(now, now + 15L, KeyEvent.ACTION_UP, keyCode, 0, metaState,
                KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD);
        injectEvent(down, displayId);
        injectEvent(up, displayId);
    }

    private void injectAsciiText(int displayId, String text) throws Exception {
        KeyEvent[] events = keyCharacterMap.getEvents(text.toCharArray());
        if (events == null || events.length == 0) {
            throw new IllegalStateException("KeyCharacterMap 无法映射输入文本");
        }
        for (KeyEvent ev : events) {
            injectEvent(ev, displayId);
        }
    }

    // ==================== 2. Android 10+ 后台免焦点剪贴板 ====================

    private String readClipboard() {
        ClipboardManager cm = (ClipboardManager) context.getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm == null) return "";
        ClipData clip = cm.getPrimaryClip();
        if (clip == null || clip.getItemCount() == 0) return "";
        CharSequence seq = clip.getItemAt(0).coerceToText(context);
        return seq == null ? "" : seq.toString();
    }

    private void writeClipboard(String text) {
        ClipboardManager cm = (ClipboardManager) context.getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm == null) throw new IllegalStateException("ClipboardManager 不可用");
        cm.setPrimaryClip(ClipData.newPlainText("PurrCat Mobile-Use", text));
    }

    private void clearClipboard() {
        ClipboardManager cm = (ClipboardManager) context.getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm == null) return;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            cm.clearPrimaryClip();
        } else {
            cm.setPrimaryClip(ClipData.newPlainText("", ""));
        }
    }

    // ==================== 3. 内存直采截屏（Android 10–16 多版本反射 + 优雅降级） ====================

    private void handleScreenshot(int maxWidth, int quality, int[] crop, DataOutputStream out) throws Exception {
        if (!screenshotAvailable) {
            writeResponse(out, new JSONObject().put("ok", false).put("fallback", true).put("error", "screenshot api unavailable"), null);
            return;
        }
        Bitmap raw = captureMainDisplayBitmap();
        if (raw == null) {
            screenshotAvailable = false;
            writeResponse(out, new JSONObject().put("ok", false).put("fallback", true).put("error", "captureDisplay returned null"), null);
            return;
        }
        Bitmap soft = null;
        Bitmap cropped = null;
        Bitmap scaled = null;
        try {
            int origW = raw.getWidth();
            int origH = raw.getHeight();
            if (origW <= 0 || origH <= 0) {
                writeResponse(out, new JSONObject().put("ok", false).put("fallback", true).put("error", "invalid bitmap size"), null);
                return;
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && raw.getConfig() == Bitmap.Config.HARDWARE) {
                soft = raw.copy(Bitmap.Config.ARGB_8888, false);
                if (soft == null) {
                    writeResponse(out, new JSONObject().put("ok", false).put("fallback", true).put("error", "hardware copy failed"), null);
                    return;
                }
            } else {
                soft = raw;
            }
            if (crop != null && crop.length >= 4) {
                int cx = Math.max(0, Math.min(soft.getWidth() - 1, crop[0]));
                int cy = Math.max(0, Math.min(soft.getHeight() - 1, crop[1]));
                int cw = Math.max(1, Math.min(soft.getWidth() - cx, crop[2]));
                int ch = Math.max(1, Math.min(soft.getHeight() - cy, crop[3]));
                cropped = Bitmap.createBitmap(soft, cx, cy, cw, ch);
            } else {
                cropped = soft;
            }
            if (cropped.getWidth() > maxWidth) {
                int targetH = Math.max(1, (int) ((cropped.getHeight() * (float) maxWidth) / cropped.getWidth()));
                scaled = Bitmap.createScaledBitmap(cropped, maxWidth, targetH, true);
            } else {
                scaled = cropped;
            }
            ByteArrayOutputStream baos = new ByteArrayOutputStream(65536);
            scaled.compress(Bitmap.CompressFormat.JPEG, quality, baos);
            byte[] jpeg = baos.toByteArray();
            JSONObject meta = new JSONObject()
                    .put("ok", true)
                    .put("screenWidth", origW)
                    .put("screenHeight", origH)
                    .put("width", scaled.getWidth())
                    .put("height", scaled.getHeight())
                    .put("mimeType", "image/jpeg");
            writeResponse(out, meta, jpeg);
        } finally {
            if (scaled != null && scaled != cropped && !scaled.isRecycled()) scaled.recycle();
            if (cropped != null && cropped != soft && !cropped.isRecycled()) cropped.recycle();
            if (soft != null && soft != raw && !soft.isRecycled()) soft.recycle();
            if (!raw.isRecycled()) raw.recycle();
        }
    }

    private IBinder getPrimaryDisplayToken() {
        // Android 14+ (API 34+): DisplayControl.getPhysicalDisplayIds() / getPhysicalDisplayToken(long)
        try {
            Class<?> dc = Class.forName("com.android.server.display.DisplayControl");
            long[] ids = (long[]) dc.getMethod("getPhysicalDisplayIds").invoke(null);
            if (ids != null && ids.length > 0) {
                IBinder token = (IBinder) dc.getMethod("getPhysicalDisplayToken", long.class).invoke(null, ids[0]);
                if (token != null) return token;
            }
        } catch (Throwable ignored) {
        }
        // Android 10-14: SurfaceControl.getPhysicalDisplayIds() / getPhysicalDisplayToken(long)
        try {
            Class<?> sc = Class.forName("android.view.SurfaceControl");
            long[] ids = (long[]) sc.getMethod("getPhysicalDisplayIds").invoke(null);
            if (ids != null && ids.length > 0) {
                IBinder token = (IBinder) sc.getMethod("getPhysicalDisplayToken", long.class).invoke(null, ids[0]);
                if (token != null) return token;
            }
        } catch (Throwable ignored) {
        }
        try {
            Class<?> sc = Class.forName("android.view.SurfaceControl");
            return (IBinder) sc.getMethod("getInternalDisplayToken").invoke(null);
        } catch (Throwable ignored) {
        }
        return null;
    }

    private Point getDisplaySize() {
        DisplayManager dm = (DisplayManager) context.getSystemService(Context.DISPLAY_SERVICE);
        Point pt = new Point(1080, 2400);
        if (dm != null) {
            Display d = dm.getDisplay(Display.DEFAULT_DISPLAY);
            if (d != null) {
                @SuppressWarnings("deprecation")
                Point tmp = new Point();
                d.getRealSize(tmp);
                if (tmp.x > 0 && tmp.y > 0) pt = tmp;
            }
        }
        return pt;
    }

    private Bitmap captureMainDisplayBitmap() {
        IBinder token = getPrimaryDisplayToken();
        // 1) Android 14–16: android.window.ScreenCapture.captureDisplay(DisplayCaptureArgs)
        if (token != null && Build.VERSION.SDK_INT >= 34) {
            try {
                Class<?> scCls = Class.forName("android.window.ScreenCapture");
                Class<?> argsCls = Class.forName("android.window.ScreenCapture$DisplayCaptureArgs");
                Class<?> builderCls = Class.forName("android.window.ScreenCapture$DisplayCaptureArgs$Builder");
                Object builder = builderCls.getConstructor(IBinder.class).newInstance(token);
                Object args = builderCls.getMethod("build").invoke(builder);
                Object buf = scCls.getMethod("captureDisplay", argsCls).invoke(null, args);
                if (buf != null) {
                    Bitmap bmp = (Bitmap) buf.getClass().getMethod("asBitmap").invoke(buf);
                    if (bmp != null) return bmp;
                }
            } catch (Throwable ignored) {
            }
        }
        // 2) Android 12–13: SurfaceControl.captureDisplay(DisplayCaptureArgs)
        if (token != null) {
            try {
                Class<?> scCls = Class.forName("android.view.SurfaceControl");
                Class<?> argsCls = Class.forName("android.view.SurfaceControl$DisplayCaptureArgs");
                Class<?> builderCls = Class.forName("android.view.SurfaceControl$DisplayCaptureArgs$Builder");
                Object builder = builderCls.getConstructor(IBinder.class).newInstance(token);
                Object args = builderCls.getMethod("build").invoke(builder);
                Object buf = scCls.getMethod("captureDisplay", argsCls).invoke(null, args);
                if (buf != null) {
                    Bitmap bmp = (Bitmap) buf.getClass().getMethod("asBitmap").invoke(buf);
                    if (bmp != null) return bmp;
                }
            } catch (Throwable ignored) {
            }
        }
        // 3) Android 10–11: SurfaceControl.screenshot(Rect, width, height, rotation)
        try {
            Point sz = getDisplaySize();
            Class<?> scCls = Class.forName("android.view.SurfaceControl");
            Bitmap bmp = (Bitmap) scCls.getMethod("screenshot", Rect.class, int.class, int.class, int.class)
                    .invoke(null, new Rect(), sz.x, sz.y, 0);
            if (bmp != null) return bmp;
        } catch (Throwable ignored) {
        }
        return null;
    }

    // ==================== 4. 非破坏性常驻 UiAutomation（毫秒级内存 UI 树与中文输入） ====================

    private UiAutomation ensureUiAutomation() throws Exception {
        if (uiAutomation != null) return uiAutomation;
        uiAutoThread = new HandlerThread("MobileControlHost-UiAuto");
        uiAutoThread.start();
        Class<?> connCls = Class.forName("android.app.UiAutomationConnection");
        Class<?> iConnCls = Class.forName("android.app.IUiAutomationConnection");
        Object conn = connCls.getConstructor().newInstance();
        Constructor<UiAutomation> ctor = UiAutomation.class.getConstructor(Looper.class, iConnCls);
        UiAutomation ua = ctor.newInstance(uiAutoThread.getLooper(), conn);
        // 必须带 FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES (1)，避免停用用户的无障碍服务！
        Method connectWithFlags = null;
        try {
            connectWithFlags = UiAutomation.class.getMethod("connect", int.class);
        } catch (Throwable ignored) {
        }
        if (connectWithFlags != null) {
            connectWithFlags.invoke(ua, FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES);
        } else {
            UiAutomation.class.getMethod("connect").invoke(ua);
        }
        try {
            AccessibilityServiceInfo info = ua.getServiceInfo();
            if (info != null) {
                info.flags |= AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
                        | AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
                        | AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS;
                ua.setServiceInfo(info);
            }
        } catch (Throwable ignored) {
        }
        this.uiAutomation = ua;
        return ua;
    }

    private String readForegroundPackageFast(int displayId) {
        if (uiAutomation == null) return "";
        try {
            if (displayId > 0 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                android.util.SparseArray<List<AccessibilityWindowInfo>> all = uiAutomation.getWindowsOnAllDisplays();
                List<AccessibilityWindowInfo> wins = all == null ? null : all.get(displayId);
                if (wins != null) {
                    for (AccessibilityWindowInfo w : wins) {
                        if (w != null && w.isFocused() && w.getType() == AccessibilityWindowInfo.TYPE_APPLICATION) {
                            AccessibilityNodeInfo r = w.getRoot();
                            if (r != null && r.getPackageName() != null) return r.getPackageName().toString().trim();
                        }
                    }
                }
                return "";
            }
            AccessibilityNodeInfo root = uiAutomation.getRootInActiveWindow();
            return (root != null && root.getPackageName() != null) ? root.getPackageName().toString().trim() : "";
        } catch (Throwable ignored) {
            return "";
        }
    }

    private boolean performGlobalActionViaUiAutomation(String actionName) throws Exception {
        UiAutomation ua = ensureUiAutomation();
        int id;
        switch (actionName) {
            case "back": id = AccessibilityService.GLOBAL_ACTION_BACK; break;
            case "home": id = AccessibilityService.GLOBAL_ACTION_HOME; break;
            case "recents": id = AccessibilityService.GLOBAL_ACTION_RECENTS; break;
            case "notifications": id = AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS; break;
            case "quick_settings": id = AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS; break;
            case "lock_screen":
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return false;
                id = AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN;
                break;
            case "take_screenshot":
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return false;
                id = AccessibilityService.GLOBAL_ACTION_TAKE_SCREENSHOT;
                break;
            default:
                return false;
        }
        beforeMutation();
        return ua.performGlobalAction(id);
    }

    private boolean performNodeActionViaUiAutomation(int displayId, int left, int top, int right, int bottom, String expectedText, String actionName) throws Exception {
        UiAutomation ua = ensureUiAutomation();
        AccessibilityNodeInfo root = null;
        if (displayId > 0 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            android.util.SparseArray<List<AccessibilityWindowInfo>> all = ua.getWindowsOnAllDisplays();
            List<AccessibilityWindowInfo> wins = all == null ? null : all.get(displayId);
            if (wins != null) {
                for (AccessibilityWindowInfo w : wins) {
                    if (w != null && w.isFocused() && w.getRoot() != null) {
                        root = w.getRoot();
                        break;
                    }
                }
            }
        } else {
            root = ua.getRootInActiveWindow();
        }
        if (root == null) return false;
        AccessibilityNodeInfo match = findNodeByBounds(root, left, top, right, bottom, expectedText, 0, new Rect());
        if (match == null) return false;
        int actId;
        switch (actionName.toLowerCase()) {
            case "long_click":
            case "longpress": actId = AccessibilityNodeInfo.ACTION_LONG_CLICK; break;
            case "scroll_forward": actId = AccessibilityNodeInfo.ACTION_SCROLL_FORWARD; break;
            case "scroll_backward": actId = AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD; break;
            case "focus": actId = AccessibilityNodeInfo.ACTION_FOCUS; break;
            default: actId = AccessibilityNodeInfo.ACTION_CLICK; break;
        }
        AccessibilityNodeInfo cur = match;
        int hops = 0;
        while (actId == AccessibilityNodeInfo.ACTION_CLICK && !cur.isClickable() && cur.getParent() != null && hops < 5) {
            cur = cur.getParent();
            hops++;
        }
        if (actId == AccessibilityNodeInfo.ACTION_CLICK && !cur.isClickable()) return false;
        if (actId == AccessibilityNodeInfo.ACTION_LONG_CLICK && !cur.isLongClickable()) return false;
        beforeMutation();
        return cur.performAction(actId);
    }

    private AccessibilityNodeInfo findNodeByBounds(AccessibilityNodeInfo node, int left, int top, int right, int bottom, String expectedText, int depth, Rect rect) {
        if (node == null || depth > 48) return null;
        node.getBoundsInScreen(rect);
        boolean boundsClose = Math.abs(rect.left - left) <= 8 && Math.abs(rect.top - top) <= 8
                && Math.abs(rect.right - right) <= 8 && Math.abs(rect.bottom - bottom) <= 8;
        String nodeText = node.getText() == null ? "" : node.getText().toString().trim();
        if (boundsClose && (expectedText.isEmpty() || expectedText.equals(nodeText))) return node;
        int count = node.getChildCount();
        for (int i = 0; i < count; i++) {
            AccessibilityNodeInfo hit = findNodeByBounds(node.getChild(i), left, top, right, bottom, expectedText, depth + 1, rect);
            if (hit != null) return hit;
        }
        return null;
    }

    private JSONObject dumpUiTreeInMemory(int maxNodes, boolean allWindows, int displayId) throws Exception {
        UiAutomation ua = ensureUiAutomation();
        List<AccessibilityNodeInfo> roots = new ArrayList<>();
        if (allWindows || displayId > 0) {
            List<AccessibilityWindowInfo> winList = null;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                android.util.SparseArray<List<AccessibilityWindowInfo>> all = ua.getWindowsOnAllDisplays();
                if (all != null) winList = all.get(displayId);
            } else {
                winList = ua.getWindows();
            }
            if (winList != null) {
                for (AccessibilityWindowInfo win : winList) {
                    if (win == null) continue;
                    if (win.getType() == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) continue;
                    AccessibilityNodeInfo r = win.getRoot();
                    if (r != null) roots.add(r);
                }
            }
        }
        if (roots.isEmpty() && displayId == Display.DEFAULT_DISPLAY) {
            AccessibilityNodeInfo active = ua.getRootInActiveWindow();
            if (active != null) roots.add(active);
        }
        JSONArray nodesArr = new JSONArray();
        String pkg = "";
        Rect rect = new Rect();
        int[] idx = new int[]{0};
        for (AccessibilityNodeInfo r : roots) {
            if (pkg.isEmpty() && r.getPackageName() != null) pkg = r.getPackageName().toString().trim();
            visitNode(r, 0, maxNodes, rect, idx, nodesArr);
            if (nodesArr.length() >= maxNodes) break;
        }
        return new JSONObject()
                .put("ok", true)
                .put("packageName", pkg)
                .put("nodes", nodesArr);
    }

    private void visitNode(AccessibilityNodeInfo node, int depth, int maxNodes, Rect rect, int[] idx, JSONArray out) {
        if (node == null || depth > 48 || out.length() >= maxNodes) return;
        if (!node.isVisibleToUser()) return;
        node.getBoundsInScreen(rect);
        String text = node.getText() == null ? "" : node.getText().toString().trim();
        String desc = node.getContentDescription() == null ? "" : node.getContentDescription().toString().trim();
        String hint = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && node.getHintText() != null)
                ? node.getHintText().toString().trim() : "";
        String stateDesc = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && node.getStateDescription() != null)
                ? node.getStateDescription().toString().trim() : "";
        String resId = node.getViewIdResourceName() == null ? "" : node.getViewIdResourceName().trim();
        int slash = resId.lastIndexOf('/');
        if (slash >= 0) resId = resId.substring(slash + 1);
        String cls = node.getClassName() == null ? "" : node.getClassName().toString().trim();
        String pkg = node.getPackageName() == null ? "" : node.getPackageName().toString().trim();
        boolean clickable = node.isClickable();
        boolean longClickable = node.isLongClickable();
        boolean editable = node.isEditable() || cls.toLowerCase().contains("edittext");
        boolean scrollable = node.isScrollable();
        boolean checked = node.isChecked();
        boolean selected = node.isSelected();
        boolean focused = node.isFocused();
        boolean enabled = node.isEnabled();
        boolean isPassword = node.isPassword();
        boolean validRect = rect.right > rect.left && rect.bottom > rect.top;
        if (validRect && (!text.isEmpty() || !desc.isEmpty() || !hint.isEmpty() || !stateDesc.isEmpty() || clickable || editable || scrollable || focused || isPassword)) {
            try {
                JSONObject item = new JSONObject();
                item.put("index", idx[0]++);
                item.put("text", isPassword ? "[REDACTED_PASSWORD]" : text.substring(0, Math.min(text.length(), 160)));
                item.put("contentDesc", isPassword ? "[REDACTED_PASSWORD]" : desc.substring(0, Math.min(desc.length(), 160)));
                item.put("hintText", isPassword ? "" : hint.substring(0, Math.min(hint.length(), 120)));
                item.put("stateDescription", stateDesc.substring(0, Math.min(stateDesc.length(), 80)));
                item.put("resourceId", resId);
                item.put("className", cls);
                item.put("packageName", pkg);
                item.put("left", rect.left);
                item.put("top", rect.top);
                item.put("right", rect.right);
                item.put("bottom", rect.bottom);
                item.put("clickable", clickable);
                item.put("longClickable", longClickable);
                item.put("editable", editable);
                item.put("scrollable", scrollable);
                item.put("checked", checked);
                item.put("selected", selected);
                item.put("focused", focused);
                item.put("enabled", enabled);
                item.put("isPassword", isPassword);
                out.put(item);
            } catch (Exception ignored) {
            }
        }
        int count = node.getChildCount();
        for (int i = 0; i < count; i++) {
            if (out.length() >= maxNodes) break;
            AccessibilityNodeInfo child = node.getChild(i);
            if (child != null) visitNode(child, depth + 1, maxNodes, rect, idx, out);
        }
    }

    private boolean typeUnicodeViaUiAutomation(String text, boolean clearFirst, boolean submit, int displayId, boolean allowPasswordInput) throws Exception {
        UiAutomation ua = ensureUiAutomation();
        AccessibilityNodeInfo root = null;
        if (displayId > 0 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            android.util.SparseArray<List<AccessibilityWindowInfo>> all = ua.getWindowsOnAllDisplays();
            List<AccessibilityWindowInfo> wins = all == null ? null : all.get(displayId);
            if (wins != null) {
                for (AccessibilityWindowInfo w : wins) {
                    if (w != null && w.isFocused() && w.getRoot() != null) {
                        root = w.getRoot();
                        break;
                    }
                }
            }
        } else {
            root = ua.getRootInActiveWindow();
        }
        if (root == null) return false;
        AccessibilityNodeInfo target = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
        if (target == null || !target.isEditable()) {
            target = findFirstEditable(root, 0);
        }
        if (target == null || !target.isEnabled() || (!allowPasswordInput && target.isPassword())) return false;
        CharSequence existing = target.getText();
        String finalText = (clearFirst || target.isShowingHintText() || existing == null) ? text : existing.toString() + text;
        Bundle args = new Bundle();
        args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, finalText);
        beforeMutation();
        if (!target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) return false;
        if (submit) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                target.refresh();
                if (target.getActionList().contains(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER)) {
                    beforeMutation();
                    if (!target.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.getId())) {
                        throw new IllegalStateException("文字已写入，提交结果未知");
                    }
                } else {
                    injectKey(displayId, KeyEvent.KEYCODE_ENTER, 0);
                }
            } else {
                injectKey(displayId, KeyEvent.KEYCODE_ENTER, 0);
            }
        }
        return true;
    }

    private AccessibilityNodeInfo findFirstEditable(AccessibilityNodeInfo node, int depth) {
        if (node == null || depth > 36) return null;
        if (node.isVisibleToUser() && node.isEditable()) return node;
        int count = node.getChildCount();
        for (int i = 0; i < count; i++) {
            AccessibilityNodeInfo hit = findFirstEditable(node.getChild(i), depth + 1);
            if (hit != null) return hit;
        }
        return null;
    }

    private void cleanup() {
        if (uiAutomation != null) {
            try {
                UiAutomation.class.getMethod("disconnect").invoke(uiAutomation);
            } catch (Throwable ignored) {
            }
            uiAutomation = null;
        }
        if (uiAutoThread != null) {
            uiAutoThread.quitSafely();
            uiAutoThread = null;
        }
    }
}
