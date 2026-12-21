package com.galiais.agent.engine.mobile;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import androidx.annotation.Keep;
import com.galiais.agent.BuildConfig;
import java.io.ByteArrayOutputStream;
import java.io.OutputStream;

/**
 * 独立副屏宿主：必须在 shell/root 域进程内调用（Shizuku UserService 进程即为 shell 域 uid=2000）。
 *
 * 旧实现用 LocalSocket 与 app 跨进程通信，但 Android 的 SELinux 拒绝 shell 域 connectto
 * untrusted_app 域创建的抽象 socket（avc denied connectto shell → untrusted_app），
 * 于是改为在 UserService 进程内直接提供 create/release/screenshotFd，由 Shizuku binder 通道调用。
 */
@Keep
public final class MobileDisplayHost {
    private static final int WIDTH = 720, HEIGHT = 1280;
    // Android 14 起提供这些独立焦点标志，创建后还需核实系统实际授予的标志。
    public static final int ISOLATED_FLAGS = (1 << 10) | (1 << 14) | (1 << 16);
    public static final int REQUIRED_DISPLAY_FLAGS = (1 << 7) | (1 << 11) | (1 << 12);
    private static final int DISPLAY_IME_POLICY_HIDE = 2;

    private static final Object LOCK = new Object();
    private static VirtualDisplay display;
    private static ImageReader reader;
    private static HandlerThread worker;
    private static Image[] frame;

    private MobileDisplayHost() {}

    // The public SDK omits the system-only display flags. The caller checks the granted flags before use.
    @android.annotation.SuppressLint("WrongConstant")
    private static VirtualDisplay createIsolatedDisplay(DisplayManager manager, ImageReader reader) {
        int flags = ISOLATED_FLAGS | DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC
                | DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY | (1 << 8);
        return manager.createVirtualDisplay(BuildConfig.APP_NAME, WIDTH, HEIGHT, 240, reader.getSurface(), flags);
    }

    // Own focus does not isolate the IME. Android otherwise routes editor requests to display 0.
    // These system APIs are accessible to the shell/root display host, not the UI process.
    public static void isolateIme(int displayId) throws ReflectiveOperationException {
        if (displayId <= 0) throw new IllegalStateException("系统未分配独立副屏");
        Object wm = Class.forName("android.view.WindowManagerGlobal")
                .getMethod("getWindowManagerService").invoke(null);
        Class<?> api = Class.forName("android.view.IWindowManager");
        api.getMethod("setDisplayImePolicy", int.class, int.class)
                .invoke(wm, displayId, DISPLAY_IME_POLICY_HIDE);
        int policy = (int) api.getMethod("getDisplayImePolicy", int.class).invoke(wm, displayId);
        if (policy != DISPLAY_IME_POLICY_HIDE)
            throw new IllegalStateException("系统未隔离副屏输入法");
    }

    private static Context systemContext() throws Exception {
        if (Looper.getMainLooper() == null) Looper.prepareMainLooper();
        Class<?> at = Class.forName("android.app.ActivityThread");
        Object thread = null;
        try {
            java.lang.reflect.Field f = at.getDeclaredField("sCurrentActivityThread");
            f.setAccessible(true);
            thread = f.get(null);
        } catch (Throwable ignored) {}
        if (thread == null) thread = at.getMethod("systemMain").invoke(null);
        Context context = (Context) at.getMethod("getSystemContext").invoke(thread);
        if (Process.myUid() == 2000) context = context.createPackageContext("com.android.shell", 0);
        return context;
    }

    /** 创建独立副屏并返回 displayId；已存在时复用。 */
    public static int create() throws Exception {
        synchronized (LOCK) {
            if (display != null) return display.getDisplay().getDisplayId();
            DisplayManager manager = systemContext().getSystemService(DisplayManager.class);
            HandlerThread w = new HandlerThread(BuildConfig.APP_NAME + " display");
            w.start();
            Image[] f = new Image[1];
            ImageReader r = ImageReader.newInstance(WIDTH, HEIGHT, PixelFormat.RGBA_8888, 4);
            r.setOnImageAvailableListener(source -> {
                synchronized (f) {
                    Image image = source.acquireLatestImage();
                    if (image != null) {
                        if (f[0] != null) f[0].close();
                        f[0] = image;
                    }
                }
            }, new Handler(w.getLooper()));
            VirtualDisplay d = createIsolatedDisplay(manager, r);
            if (d == null) {
                r.close();
                w.quitSafely();
                throw new IllegalStateException("系统拒绝创建独立显示屏");
            }
            if ((d.getDisplay().getFlags() & REQUIRED_DISPLAY_FLAGS) != REQUIRED_DISPLAY_FLAGS) {
                d.release();
                r.close();
                w.quitSafely();
                throw new IllegalStateException("系统未提供独立输入焦点");
            }
            int displayId = d.getDisplay().getDisplayId();
            try {
                isolateIme(displayId);
            } catch (Exception e) {
                d.release();
                r.close();
                w.quitSafely();
                throw e;
            }
            display = d;
            reader = r;
            worker = w;
            frame = f;
            return d.getDisplay().getDisplayId();
        }
    }

    public static void release() {
        VirtualDisplay d;
        ImageReader r;
        HandlerThread w;
        Image[] f;
        synchronized (LOCK) {
            d = display;
            r = reader;
            w = worker;
            f = frame;
            display = null;
            reader = null;
            worker = null;
            frame = null;
        }
        if (d != null) d.release();
        if (r != null) {
            r.setOnImageAvailableListener(null, null);
            r.close();
        }
        if (f != null) {
            synchronized (f) {
                if (f[0] != null) {
                    f[0].close();
                    f[0] = null;
                }
            }
        }
        if (w != null) {
            w.quitSafely();
            try { w.join(); } catch (InterruptedException ignored) {}
        }
    }

    /** 当前帧编码 PNG 写入新管道并返回读端；暂无画面时返回空流。 */
    public static ParcelFileDescriptor screenshotFd() throws Exception {
        ImageReader r;
        Image[] f;
        synchronized (LOCK) {
            r = reader;
            f = frame;
        }
        if (r == null || f == null) throw new IllegalStateException("副屏未开启");
        Bitmap screenshot = null;
        synchronized (f) {
            if (f[0] != null) {
                Image.Plane plane = f[0].getPlanes()[0];
                Bitmap padded = Bitmap.createBitmap(plane.getRowStride() / plane.getPixelStride(), HEIGHT, Bitmap.Config.ARGB_8888);
                java.nio.ByteBuffer pixels = plane.getBuffer();
                pixels.rewind();
                padded.copyPixelsFromBuffer(pixels);
                screenshot = Bitmap.createBitmap(padded, 0, 0, WIDTH, HEIGHT);
                if (screenshot != padded) padded.recycle();
            }
        }
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        if (screenshot != null) {
            try { screenshot.compress(Bitmap.CompressFormat.PNG, 100, bytes); }
            finally { screenshot.recycle(); }
        }
        final byte[] data = bytes.toByteArray();
        final ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
        // 管道可能大于内核缓冲（64KB），放到后台线程写，避免阻塞 binder 线程。
        Thread t = new Thread(() -> {
            try (OutputStream out = new ParcelFileDescriptor.AutoCloseOutputStream(pipe[1])) {
                out.write(data);
            } catch (Exception ignored) {
            }
        }, BuildConfig.APP_NAME + "-display-shot");
        t.setDaemon(true);
        t.start();
        // 返回后 binder 会把读端 dup 给调用方；本进程里的这份读端延迟关闭，防 fd 泄漏。
        Thread closer = new Thread(() -> {
            try { Thread.sleep(15000); } catch (InterruptedException ignored) {}
            try { pipe[0].close(); } catch (Exception ignored) {}
        }, BuildConfig.APP_NAME + "-display-shot-close");
        closer.setDaemon(true);
        closer.start();
        return pipe[0];
    }
}
