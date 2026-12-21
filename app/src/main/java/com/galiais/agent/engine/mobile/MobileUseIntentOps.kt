package com.galiais.agent.engine.mobile

import com.galiais.agent.BuildConfig.APP_NAME
import android.app.Application
import android.app.KeyguardManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.AlarmClock
import android.provider.Settings
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import com.galiais.agent.engine.fs.RootFsDaemon
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

/** 跨应用直达（URL/浏览器/Deep Link/设置子页/闹钟/分享/拨号与短信草稿 + Root/Shizuku 零手动后台直启组件、服务与广播）。 */
internal object MobileUseIntentOps {

    suspend fun execute(
        app: Application,
        backend: MobileBackendKind,
        activeLinuxRootDir: File,
        params: JSONObject,
        privilegedExec: suspend (String, Int) -> RootFsDaemon.ExecOutput?,
    ): JSONObject {
        val op = params.optString("operation", "open_url").trim().lowercase()
        val hasPriv = backend == MobileBackendKind.ROOT || backend == MobileBackendKind.SHIZUKU
        return when (op) {
            "open_url", "deep_link", "browser" -> openUrl(app, backend, hasPriv, op == "browser", params, privilegedExec)
            "open_settings" -> openSettings(app, backend, hasPriv, params, privilegedExec)
            "dial" -> openDial(app, backend, hasPriv, params, privilegedExec)
            "sms_draft" -> openSmsDraft(app, backend, hasPriv, params, privilegedExec)
            "email_draft" -> openEmailDraft(app, params)
            "set_alarm" -> setAlarm(app, params)
            "set_timer" -> setTimer(app, params)
            "share_file" -> shareFile(app, activeLinuxRootDir, params)
            "start_activity" -> startActivity(app, backend, hasPriv, params, privilegedExec)
            "start_service" -> startServiceOp(backend, hasPriv, params, privilegedExec)
            "broadcast" -> sendBroadcastOp(backend, hasPriv, params, privilegedExec)
            else -> throw IllegalArgumentException(
                "不支持的 intent 操作：$op。可选 open_url / browser / open_settings / dial / sms_draft / email_draft / set_alarm / set_timer / share_file / start_activity / start_service / broadcast",
            )
        }
    }

    /** 解析已安装默认浏览器包名（优先用户指定包名 → 系统默认浏览器 → 常见主流浏览器）。 */
    internal fun resolveBrowserPackage(app: Application, preferredPkg: String = ""): String {
        val clean = preferredPkg.trim()
        if (clean.isNotEmpty()) return clean
        val pm = app.packageManager
        val probe = Intent(Intent.ACTION_VIEW, Uri.parse("https://example.com")).addCategory(Intent.CATEGORY_BROWSABLE)
        val resolved = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.resolveActivity(probe, PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong()))
        } else {
            @Suppress("DEPRECATION")
            pm.resolveActivity(probe, PackageManager.MATCH_DEFAULT_ONLY)
        }
        val defPkg = resolved?.activityInfo?.packageName?.trim().orEmpty()
        if (defPkg.isNotEmpty() && defPkg != "android" && !defPkg.contains("resolver", ignoreCase = true)) {
            return defPkg
        }
        val candidates = listOf(
            "com.android.chrome", "com.microsoft.emmx", "org.mozilla.firefox", "mark.via.gp", "mark.via",
            "com.brave.browser", "com.kiwibrowser.browser", "com.sec.android.app.sbrowser",
            "com.android.browser", "com.heytap.browser", "com.huawei.browser", "com.vivo.browser",
        )
        return candidates.firstOrNull { pkg ->
            runCatching { pm.getApplicationInfo(pkg, 0).enabled }.getOrDefault(false)
        }.orEmpty()
    }

    internal suspend fun maybeWakeNonSecureScreen(
        app: Application,
        hasPriv: Boolean,
        wakeScreen: Boolean,
        privilegedExec: suspend (String, Int) -> RootFsDaemon.ExecOutput?,
    ) {
        if (!hasPriv || !wakeScreen) return
        privilegedExec("input keyevent 224", 8)
        delay(220)
        val km = app.getSystemService(KeyguardManager::class.java)
        if (km != null && km.isKeyguardLocked && !km.isDeviceSecure) {
            privilegedExec("wm dismiss-keyguard", 8)
            delay(180)
        }
    }

    private suspend fun launchIntent(app: Application, intent: Intent) {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        withContext(Dispatchers.Main) { app.startActivity(intent) }
    }

    private suspend fun openUrl(
        app: Application,
        backend: MobileBackendKind,
        hasPriv: Boolean,
        preferBrowser: Boolean,
        params: JSONObject,
        privilegedExec: suspend (String, Int) -> RootFsDaemon.ExecOutput?,
    ): JSONObject {
        val url = params.optString("url").trim()
        require(url.isNotEmpty() && ("://" in url || url.startsWith("tel:") || url.startsWith("mailto:") || url.startsWith("geo:"))) {
            "请填写有效的 URL 或 URI，如 https://example.com 或 geo:31.2,121.5"
        }
        val explicitPkg = params.optString("packageName").trim()
        val resolvedPkg = if (explicitPkg.isNotEmpty()) explicitPkg
        else if (preferBrowser || (url.startsWith("http://") || url.startsWith("https://")) && params.optBoolean("preferBrowser", false)) {
            resolveBrowserPackage(app)
        } else ""
        val displayId = params.optInt("displayId", -1)
        val wakeScreen = params.optBoolean("wakeScreen", hasPriv && displayId <= 0)
        if (hasPriv) {
            maybeWakeNonSecureScreen(app, hasPriv, wakeScreen, privilegedExec)
            val sb = StringBuilder("am start -W --user 0")
            if (displayId > 0) sb.append(" --display ").append(displayId).append(" -f 0x18000000")
            sb.append(" -a android.intent.action.VIEW -d ").append(shQuote(url))
            if (resolvedPkg.isNotEmpty()) sb.append(" -p ").append(shQuote(resolvedPkg))
            val res = privilegedExec(sb.toString(), 18)
            if (res != null && res.exitCode == 0 && !res.stdout.contains("Error:")) {
                return JSONObject()
                    .put("ok", true)
                    .put("operation", if (preferBrowser) "browser" else "open_url")
                    .put("method", "${backend.id}_am")
                    .put("url", url)
                    .put("packageName", resolvedPkg)
                    .apply { if (displayId > 0) put("displayId", displayId) }
                    .put("output", res.stdout.trim().take(300))
            }
        }
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
        if (resolvedPkg.isNotEmpty()) intent.setPackage(resolvedPkg)
        launchIntent(app, intent)
        return JSONObject()
            .put("ok", true)
            .put("operation", if (preferBrowser) "browser" else "open_url")
            .put("method", "android_intent")
            .put("url", url)
            .put("packageName", resolvedPkg)
    }

    private suspend fun openSettings(
        app: Application,
        backend: MobileBackendKind,
        hasPriv: Boolean,
        params: JSONObject,
        privilegedExec: suspend (String, Int) -> RootFsDaemon.ExecOutput?,
    ): JSONObject {
        val page = params.optString("page", "main").trim().lowercase()
        val pkg = params.optString("packageName").trim().ifEmpty { app.packageName }
        val intent = when (page) {
            "main", "settings" -> Intent(Settings.ACTION_SETTINGS)
            "wifi" -> Intent(Settings.ACTION_WIFI_SETTINGS)
            "bluetooth" -> Intent(Settings.ACTION_BLUETOOTH_SETTINGS)
            "apps" -> Intent(Settings.ACTION_APPLICATION_SETTINGS)
            "app_details" -> Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$pkg"))
            "battery" -> Intent(Intent.ACTION_POWER_USAGE_SUMMARY)
            "location" -> Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)
            "accessibility" -> Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
            "notifications" -> Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
            "overlay" -> Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$pkg"))
            "write_settings" -> Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:$pkg"))
            "display" -> Intent(Settings.ACTION_DISPLAY_SETTINGS)
            "sound" -> Intent(Settings.ACTION_SOUND_SETTINGS)
            "storage" -> Intent(Settings.ACTION_INTERNAL_STORAGE_SETTINGS)
            "developer" -> Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
            "panel_internet" -> Intent(if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) Settings.Panel.ACTION_INTERNET_CONNECTIVITY else Settings.ACTION_WIFI_SETTINGS)
            "panel_volume" -> Intent(if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) Settings.Panel.ACTION_VOLUME else Settings.ACTION_SOUND_SETTINGS)
            "panel_nfc" -> Intent(if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) Settings.Panel.ACTION_NFC else Settings.ACTION_NFC_SETTINGS)
            else -> throw IllegalArgumentException("未知系统设置页：$page")
        }
        if (hasPriv && !page.startsWith("panel_")) {
            val sb = StringBuilder("am start -W --user 0 -a ").append(shQuote(intent.action.orEmpty()))
            intent.dataString?.takeIf { it.isNotEmpty() }?.let { sb.append(" -d ").append(shQuote(it)) }
            val res = privilegedExec(sb.toString(), 12)
            if (res != null && res.exitCode == 0 && !res.stdout.contains("Error:")) {
                return JSONObject().put("ok", true).put("operation", "open_settings").put("page", page).put("method", "${backend.id}_am")
            }
        }
        launchIntent(app, intent)
        return JSONObject().put("ok", true).put("operation", "open_settings").put("page", page).put("method", "android_intent")
    }

    private suspend fun openDial(
        app: Application,
        backend: MobileBackendKind,
        hasPriv: Boolean,
        params: JSONObject,
        privilegedExec: suspend (String, Int) -> RootFsDaemon.ExecOutput?,
    ): JSONObject {
        val phone = params.optString("phone").trim()
        require(phone.isNotEmpty()) { "请提供电话号码 phone" }
        if (hasPriv) {
            val res = privilegedExec("am start -W --user 0 -a android.intent.action.DIAL -d ${shQuote("tel:$phone")}", 12)
            if (res != null && res.exitCode == 0 && !res.stdout.contains("Error:")) {
                return JSONObject().put("ok", true).put("operation", "dial").put("method", "${backend.id}_am").put("phone", phone)
            }
        }
        launchIntent(app, Intent(Intent.ACTION_DIAL, Uri.parse("tel:${Uri.encode(phone)}")))
        return JSONObject().put("ok", true).put("operation", "dial").put("method", "android_intent").put("phone", phone)
    }

    private suspend fun openSmsDraft(
        app: Application,
        backend: MobileBackendKind,
        hasPriv: Boolean,
        params: JSONObject,
        privilegedExec: suspend (String, Int) -> RootFsDaemon.ExecOutput?,
    ): JSONObject {
        val phone = params.optString("phone").trim()
        val body = params.optString("body")
        require(phone.isNotEmpty()) { "请提供收件人号码 phone" }
        if (hasPriv) {
            val sb = StringBuilder("am start -W --user 0 -a android.intent.action.SENDTO -d ")
                .append(shQuote("smsto:$phone"))
            if (body.isNotEmpty()) sb.append(" --es sms_body ").append(shQuote(body))
            val res = privilegedExec(sb.toString(), 12)
            if (res != null && res.exitCode == 0 && !res.stdout.contains("Error:")) {
                return JSONObject().put("ok", true).put("operation", "sms_draft").put("method", "${backend.id}_am").put("phone", phone)
            }
        }
        val intent = Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:${Uri.encode(phone)}")).apply {
            putExtra("sms_body", body)
        }
        launchIntent(app, intent)
        return JSONObject().put("ok", true).put("operation", "sms_draft").put("method", "android_intent").put("phone", phone)
    }

    private suspend fun openEmailDraft(app: Application, params: JSONObject): JSONObject {
        val to = params.optString("to").trim()
        val subject = params.optString("subject")
        val body = params.optString("body")
        require(to.isNotEmpty()) { "请提供收件人邮箱 to" }
        val intent = Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:${Uri.encode(to)}")).apply {
            putExtra(Intent.EXTRA_SUBJECT, subject)
            putExtra(Intent.EXTRA_TEXT, body)
        }
        launchIntent(app, intent)
        return JSONObject().put("ok", true).put("operation", "email_draft").put("to", to)
    }

    private suspend fun setAlarm(app: Application, params: JSONObject): JSONObject {
        val hour = params.optInt("hour", -1)
        val minute = params.optInt("minute", 0)
        require(hour in 0..23 && minute in 0..59) { "hour 应为 0 至 23，minute 应为 0 至 59" }
        val msg = params.optString("message", "$APP_NAME 闹钟")
        val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
            putExtra(AlarmClock.EXTRA_HOUR, hour)
            putExtra(AlarmClock.EXTRA_MINUTES, minute)
            putExtra(AlarmClock.EXTRA_MESSAGE, msg)
            putExtra(AlarmClock.EXTRA_SKIP_UI, params.optBoolean("skipUi", true))
        }
        launchIntent(app, intent)
        return JSONObject().put("ok", true).put("operation", "set_alarm").put("hour", hour).put("minute", minute).put("message", msg)
    }

    private suspend fun setTimer(app: Application, params: JSONObject): JSONObject {
        val seconds = params.optInt("seconds", 0).coerceIn(1, 86400)
        val msg = params.optString("message", "$APP_NAME 倒计时")
        val intent = Intent(AlarmClock.ACTION_SET_TIMER).apply {
            putExtra(AlarmClock.EXTRA_LENGTH, seconds)
            putExtra(AlarmClock.EXTRA_MESSAGE, msg)
            putExtra(AlarmClock.EXTRA_SKIP_UI, params.optBoolean("skipUi", true))
        }
        launchIntent(app, intent)
        return JSONObject().put("ok", true).put("operation", "set_timer").put("seconds", seconds).put("message", msg)
    }

    private suspend fun shareFile(app: Application, activeLinuxRootDir: File, params: JSONObject): JSONObject {
        val rawPath = params.optString("path").trim()
        require(rawPath.isNotEmpty() && !rawPath.contains("..") && !rawPath.contains('\u0000')) { "请提供合法文件路径" }
        val sdcardCanon = android.os.Environment.getExternalStorageDirectory().canonicalFile
        val linuxCanon = activeLinuxRootDir.canonicalFile
        val src = if (rawPath.startsWith("/sdcard/") || rawPath.startsWith("/storage/")) {
            val normalized = rawPath.replace(Regex("^/sdcard(?=/|$)"), sdcardCanon.path)
            val candidate = File(normalized).canonicalFile
            require(candidate.path == sdcardCanon.path || candidate.path.startsWith(sdcardCanon.path + File.separator)) {
                "拒绝访问共享存储目录之外的文件：$rawPath"
            }
            candidate
        } else {
            MobileUseExtraOps.resolveSafeGuestPath(activeLinuxRootDir, rawPath)
        }
        require(src.isFile && src.canRead()) { "未找到要分享/打开的文件：$rawPath" }
        val stageDir = File(app.cacheDir, "exports").apply { mkdirs() }
        val staged = File(stageDir, src.name)
        src.copyTo(staged, overwrite = true)
        val ext = src.extension.lowercase()
        val mime = params.optString("mimeType").trim().ifEmpty {
            MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "*/*"
        }
        val uri = FileProvider.getUriForFile(app, "${app.packageName}.fileprovider", staged)
        val openMode = params.optBoolean("open", false)
        val intent = if (openMode) {
            Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, mime)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        } else {
            Intent(Intent.ACTION_SEND).apply {
                type = mime
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }
        val pkg = params.optString("packageName").trim()
        if (pkg.isNotEmpty()) intent.setPackage(pkg)
        val finalIntent = if (pkg.isEmpty() && !openMode) Intent.createChooser(intent, params.optString("title", "分享文件")) else intent
        launchIntent(app, finalIntent)
        return JSONObject().put("ok", true).put("operation", "share_file").put("file", src.name).put("mimeType", mime)
    }

    private fun shQuote(s: String): String = "'" + s.replace("'", "'\"'\"'") + "'"

    private suspend fun startActivity(
        app: Application,
        backend: MobileBackendKind,
        hasPriv: Boolean,
        params: JSONObject,
        privilegedExec: suspend (String, Int) -> RootFsDaemon.ExecOutput?,
    ): JSONObject {
        val action = params.optString("action").trim()
        val component = params.optString("component").trim()
        val data = params.optString("data").trim()
        val pkg = params.optString("packageName").trim()
        val extras = params.optJSONObject("extras")

        if (hasPriv && (component.isNotEmpty() || params.optBoolean("useAm", true))) {
            val sb = StringBuilder("am start -W --user 0")
            val displayId = params.optInt("displayId", -1)
            if (displayId > 0) sb.append(" --display ").append(displayId).append(" -f 0x18000000")
            if (action.isNotEmpty()) sb.append(" -a ").append(shQuote(action))
            if (component.isNotEmpty()) sb.append(" -n ").append(shQuote(component))
            if (data.isNotEmpty()) sb.append(" -d ").append(shQuote(data))
            if (pkg.isNotEmpty() && component.isEmpty()) sb.append(" -p ").append(shQuote(pkg))
            if (extras != null) {
                extras.keys().forEach { k ->
                    when (val v = extras.opt(k)) {
                        is Boolean -> sb.append(" --ez ").append(shQuote(k)).append(' ').append(v)
                        is Int -> sb.append(" --ei ").append(shQuote(k)).append(' ').append(v)
                        is Long -> sb.append(" --el ").append(shQuote(k)).append(' ').append(v)
                        else -> sb.append(" --es ").append(shQuote(k)).append(' ').append(shQuote(v?.toString().orEmpty()))
                    }
                }
            }
            val res = privilegedExec(sb.toString(), 15)
            if (res == null || res.exitCode != 0) throw IllegalStateException("am start 失败：${res?.stdout}")
            return JSONObject().put("ok", true).put("backend", backend.id).put("method", "${backend.id}_am").put("output", res.stdout.trim())
        }

        val intent = Intent().apply {
            if (action.isNotEmpty()) this.action = action
            if (data.isNotEmpty()) this.data = Uri.parse(data)
            if (component.isNotEmpty()) {
                val cn = ComponentName.unflattenFromString(component)
                    ?: throw IllegalArgumentException("组件名须使用包名/类名格式 · $component")
                this.component = cn
            } else if (pkg.isNotEmpty()) {
                setPackage(pkg)
            }
            if (extras != null) {
                extras.keys().forEach { k ->
                    when (val v = extras.opt(k)) {
                        is Boolean -> putExtra(k, v)
                        is Int -> putExtra(k, v)
                        is Long -> putExtra(k, v)
                        is Double -> putExtra(k, v)
                        else -> putExtra(k, v?.toString().orEmpty())
                    }
                }
            }
        }
        launchIntent(app, intent)
        return JSONObject().put("ok", true).put("backend", backend.id).put("method", "android_intent")
    }

    private suspend fun startServiceOp(
        backend: MobileBackendKind,
        hasPriv: Boolean,
        params: JSONObject,
        privilegedExec: suspend (String, Int) -> RootFsDaemon.ExecOutput?,
    ): JSONObject {
        if (!hasPriv) throw IllegalStateException("启动系统或应用后台服务需要 Root 或 Shizuku 驱动")
        val action = params.optString("action").trim()
        val component = params.optString("component").trim()
        val pkg = params.optString("packageName").trim()
        require(action.isNotEmpty() || component.isNotEmpty()) { "start_service 必须提供 component 或 action" }
        val cmdBase = if (params.optBoolean("foreground", false)) "am start-foreground-service --user 0" else "am startservice --user 0"
        val sb = StringBuilder(cmdBase)
        if (action.isNotEmpty()) sb.append(" -a ").append(shQuote(action))
        if (component.isNotEmpty()) sb.append(" -n ").append(shQuote(component))
        if (pkg.isNotEmpty() && component.isEmpty()) sb.append(" -p ").append(shQuote(pkg))
        val extras = params.optJSONObject("extras")
        if (extras != null) {
            extras.keys().forEach { k ->
                sb.append(" --es ").append(shQuote(k)).append(' ').append(shQuote(extras.opt(k)?.toString().orEmpty()))
            }
        }
        val res = privilegedExec(sb.toString(), 15)
        if (res == null || res.exitCode != 0) throw IllegalStateException("am startservice 失败：${res?.stdout}")
        return JSONObject().put("ok", true).put("backend", backend.id).put("output", res.stdout.trim())
    }

    private suspend fun sendBroadcastOp(
        backend: MobileBackendKind,
        hasPriv: Boolean,
        params: JSONObject,
        privilegedExec: suspend (String, Int) -> RootFsDaemon.ExecOutput?,
    ): JSONObject {
        if (!hasPriv) {
            throw IllegalStateException("发送系统级任意广播需要 Root 或 Shizuku 驱动")
        }
        val action = params.optString("action").trim()
        require(action.isNotEmpty()) { "broadcast 操作必须提供 action" }
        val sb = StringBuilder("am broadcast -a ").append(shQuote(action))
        val pkg = params.optString("packageName").trim()
        if (pkg.isNotEmpty()) sb.append(" -p ").append(shQuote(pkg))
        val extras = params.optJSONObject("extras")
        if (extras != null) {
            extras.keys().forEach { k ->
                val v = extras.opt(k)
                sb.append(" --es ").append(shQuote(k)).append(' ').append(shQuote(v?.toString().orEmpty()))
            }
        }
        val res = privilegedExec(sb.toString(), 15)
        if (res == null || res.exitCode != 0) throw IllegalStateException("am broadcast 失败：${res?.stdout}")
        return JSONObject().put("ok", true).put("backend", backend.id).put("output", res.stdout.trim())
    }
}
