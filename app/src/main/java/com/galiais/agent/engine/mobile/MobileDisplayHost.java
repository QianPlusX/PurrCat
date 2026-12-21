package com.galiais.agent.engine.mobile;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.Process;
import androidx.annotation.Keep;
import com.galiais.agent.BuildConfig;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.InputStream;

@Keep
public final class MobileDisplayHost {
    private static final int WIDTH = 720, HEIGHT = 1280;
    // Android 14 起提供这些独立焦点标志，创建后还需核实系统实际授予的标志。
    public static final int ISOLATED_FLAGS = (1 << 10) | (1 << 14) | (1 << 16);
    public static final int REQUIRED_DISPLAY_FLAGS = (1 << 7) | (1 << 11) | (1 << 12);
    private static final int DISPLAY_IME_POLICY_HIDE = 2;

    public static void main(String[] args) throws Exception {
        if (args.length != 1 || !(Process.myUid() == 0 || Process.myUid() == 2000)) throw new IllegalStateException("需要 Root 或 Shizuku");
        try (LocalSocket socket = new LocalSocket()) {
            socket.connect(new LocalSocketAddress(args[0]));
            DataOutputStream out = new DataOutputStream(socket.getOutputStream());
            try {
                serve(socket.getInputStream(), out);
            } catch (Exception failure) {
                out.writeInt(-1);
                Throwable cause = failure.getCause() == null ? failure : failure.getCause();
                out.writeUTF(cause.toString());
                out.flush();
            }
        }
    }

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

    private static void serve(InputStream input, DataOutputStream output) throws Exception {
        Looper.prepareMainLooper();
        Class<?> at = Class.forName("android.app.ActivityThread");
        Object thread = at.getMethod("systemMain").invoke(null);
        Context context = (Context) at.getMethod("getSystemContext").invoke(thread);
        if (Process.myUid() == 2000) context = context.createPackageContext("com.android.shell", 0);
        DisplayManager manager = context.getSystemService(DisplayManager.class);
        HandlerThread worker = new HandlerThread(BuildConfig.APP_NAME + " display");
        worker.start();
        Image[] frame = new Image[1];
        try (ImageReader reader = ImageReader.newInstance(WIDTH, HEIGHT, PixelFormat.RGBA_8888, 4)) {
            reader.setOnImageAvailableListener(source -> {
                synchronized (frame) {
                    Image image = source.acquireLatestImage();
                    if (image != null) {
                        if (frame[0] != null) frame[0].close();
                        frame[0] = image;
                    }
                }
            }, new Handler(worker.getLooper()));
            VirtualDisplay display = createIsolatedDisplay(manager, reader);
            if (display == null) throw new IllegalStateException("系统拒绝创建独立显示屏");
            try {
                if ((display.getDisplay().getFlags() & REQUIRED_DISPLAY_FLAGS) != REQUIRED_DISPLAY_FLAGS)
                    throw new IllegalStateException("系统未提供独立输入焦点");
                int displayId = display.getDisplay().getDisplayId();
                isolateIme(displayId);
                output.writeInt(displayId);
                output.flush();
                while (input.read() == 'S') {
                    Bitmap screenshot;
                    synchronized (frame) {
                        if (frame[0] == null) { output.writeInt(0); output.flush(); continue; }
                        Image.Plane plane = frame[0].getPlanes()[0];
                        Bitmap padded = Bitmap.createBitmap(plane.getRowStride()/plane.getPixelStride(), HEIGHT, Bitmap.Config.ARGB_8888);
                        java.nio.ByteBuffer pixels = plane.getBuffer();
                        pixels.rewind();
                        padded.copyPixelsFromBuffer(pixels);
                        screenshot = Bitmap.createBitmap(padded, 0, 0, WIDTH, HEIGHT);
                        if (screenshot != padded) padded.recycle();
                    }
                    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                    try { screenshot.compress(Bitmap.CompressFormat.PNG, 100, bytes); }
                    finally { screenshot.recycle(); }
                    output.writeInt(bytes.size());
                    bytes.writeTo(output);
                    output.flush();
                }
            } finally {
                display.release();
                reader.setOnImageAvailableListener(null, null);
                worker.quitSafely();
                worker.join();
                if (frame[0] != null) frame[0].close();
            }
        } finally { worker.quitSafely(); }
    }
}
