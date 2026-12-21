package com.galiais.agent.engine.mobile;

import android.os.ParcelFileDescriptor;

interface IGaliaisShizukuService {
    void destroy() = 16777114;
    String exec(String command, int timeoutSec) = 1;
    int getUid() = 2;
    int execToFd(String command, int timeoutSec, in ParcelFileDescriptor outFd) = 3;
    void cancelCurrent() = 4;
    // 独立副屏：在 shell 域的 UserService 进程内创建/释放 VirtualDisplay 并截图。
    // 不能用 LocalSocket 跨域：SELinux 拒绝 shell 域 connectto untrusted_app 域创建的
    // 抽象 socket（avc denied connectto shell → untrusted_app），只能走 Shizuku 的 binder 通道。
    int createPrivateDisplay() = 5;
    void closePrivateDisplay() = 6;
    ParcelFileDescriptor screenshotPrivateDisplay() = 7;
}
