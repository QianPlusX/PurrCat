# Galiais Release R8 / ProGuard 保护规则

# 保护所有 WebView @JavascriptInterface 原生桥接类与方法不被 R8 混淆/裁剪
-keepattributes JavascriptInterface
-keepattributes *Annotation*
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
-keep class com.galiais.agent.ui.RichInlineRendererKt$* { *; }
-keep class com.galiais.agent.ui.ArtifactStudioSheetKt$* { *; }

# 保留 org.commonmark 扩展与节点类
-keep class org.commonmark.** { *; }

# 保留 AndroidSVG 矢量解析反射字段与 ProfileInstaller
-keep class com.caverock.androidsvg.** { *; }
-dontwarn com.caverock.androidsvg.**
-keep class androidx.profileinstaller.** { *; }

# 保留 FileProvider、灵动岛/悬浮气泡、快捷磁贴与 Manifest 声明组件
-keep class androidx.core.content.FileProvider { *; }
-keep class com.galiais.agent.VmRuntimeService { *; }
-keep class com.galiais.agent.VmRuntimeActionReceiver { *; }
-keep class com.galiais.agent.RuntimeBootReceiver { *; }
-keep class com.galiais.agent.RuntimeQuickTileService { *; }
-keep class com.galiais.agent.engine.UsbPcBridgeReceiver { *; }
-keep class com.galiais.agent.MainActivity { *; }
-keep class com.galiais.agent.GaliaisApplication { *; }
-keep class com.galiais.agent.island.AgentBubbleActivity { *; }
-keep class com.galiais.agent.island.** { *; }
-keep class com.galiais.agent.ui.ArtifactWebViewPool$PooledArtifactWebView { *; }
-keep class com.galiais.agent.engine.mobile.MobileDisplayHost { *; }
-keep class com.galiais.agent.engine.mobile.MobileDisplayHost$* { *; }
-keep class com.galiais.agent.engine.mobile.MobileControlHost { *; }
-keep class com.galiais.agent.engine.mobile.MobileControlHost$* { *; }
-keep class com.galiais.agent.engine.mobile.GaliaisAccessibilityService { *; }
-keep class com.galiais.agent.engine.mobile.GaliaisNotificationListenerService { *; }
-keep class com.galiais.agent.engine.mobile.GaliaisShizukuUserService { *; }
-keep class com.galiais.agent.engine.mobile.IGaliaisShizukuService** { *; }
-keep class com.galiais.agent.engine.mobile.MobileUseStopReceiver { *; }
-keep class rikka.shizuku.** { *; }
-keep class moe.shizuku.** { *; }
-keep class com.jcraft.jsch.** { *; }
-keep class org.bouncycastle.crypto.** { *; }
-keep class org.bouncycastle.pqc.crypto.ntruprime.** { *; }
-dontwarn org.bouncycastle.**
-dontwarn com.jcraft.jsch.**
