package com.galiais.agent.displaytest;

import com.galiais.agent.engine.mobile.MobileDisplayHost;

/** Configure test displays with the same policy as Mobile Use and probe actual routing. */
public final class DisplayImeProbe {
    public static void main(String[] args) throws Exception {
        android.os.Looper.prepareMainLooper();
        int id = Integer.parseInt(args[0]);
        if (args.length == 2 && "isolate".equals(args[1])) MobileDisplayHost.isolateIme(id);
        Object wm = Class.forName("android.view.WindowManagerGlobal")
                .getMethod("getWindowManagerService").invoke(null);
        System.out.println(Class.forName("android.view.IWindowManager")
                .getMethod("getDisplayImePolicy", int.class).invoke(wm, id));
    }
}
