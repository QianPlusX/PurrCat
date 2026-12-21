package com.galiais.agent.engine.mobile

import android.Manifest
import android.app.ActivityManager
import android.app.Application
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.location.LocationManager
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import android.os.StatFs
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.view.KeyEvent
import androidx.core.content.ContextCompat
import com.galiais.agent.engine.fs.RootFsDaemon
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/** 设备遥测与硬件/系统开关执行器（Root/Shizuku 全控 + PRoot 原生硬件/设置面板拉满）。 */
internal object MobileUseDeviceOps {
    @Volatile private var ttsEngine: TextToSpeech? = null
    private fun shQuote(s: String): String = "'" + s.replace("'", "'\"'\"'") + "'"

    suspend fun execute(
        app: Application,
        backend: MobileBackendKind,
        params: JSONObject,
        guard: MobileOperationGuard,
        privilegedExec: suspend (String, Int) -> RootFsDaemon.ExecOutput?,
    ): JSONObject {
        val op = params.optString("operation", "telemetry").trim().lowercase()
        val hasPriv = backend == MobileBackendKind.ROOT || backend == MobileBackendKind.SHIZUKU
        return when (op) {
            "telemetry", "info" -> collectTelemetry(app)
            "network_info" -> collectNetworkInfo(app, hasPriv, privilegedExec)
            "battery_stats" -> collectBatteryStats(app, hasPriv, privilegedExec)
            "sensors_thermal" -> collectThermalAndCpu(hasPriv, privilegedExec)
            "get_location" -> readLocation(app, hasPriv, privilegedExec)
            "wifi_list" -> listWifiNetworks(backend, hasPriv, params, privilegedExec)
            "wifi_connect" -> connectWifi(backend, hasPriv, params, privilegedExec)
            "hotspot" -> toggleHotspot(app, backend, hasPriv, params, guard, privilegedExec)
            "bluetooth_devices" -> listBluetoothDevices(app, backend, hasPriv, privilegedExec)
            "ime" -> handleIme(backend, hasPriv, params, privilegedExec)
            "tts" -> handleTts(app, params)
            "volume" -> handleVolume(app, params)
            "ringer_mode" -> handleRingerMode(app, params)
            "torch", "flashlight" -> handleTorch(app, params)
            "vibrate" -> handleVibrate(app, params)
            "media" -> handleMedia(app, params)
            "brightness" -> handleBrightness(app, hasPriv, params, privilegedExec)
            "auto_rotate" -> handleSystemIntSetting(
                app, hasPriv, Settings.System.ACCELEROMETER_ROTATION,
                if (params.optBoolean("enabled", true)) 1 else 0, "auto_rotate", privilegedExec,
            )
            "rotation" -> {
                val deg = params.optInt("degrees", 0)
                val rot = when (deg) { 0 -> 0; 90 -> 1; 180 -> 2; 270 -> 3; else -> deg.coerceIn(0, 3) }
                handleSystemIntSetting(app, hasPriv, Settings.System.ACCELEROMETER_ROTATION, 0, "auto_rotate", privilegedExec)
                handleSystemIntSetting(app, hasPriv, Settings.System.USER_ROTATION, rot, "rotation", privilegedExec)
            }
            "screen_timeout" -> {
                val sec = params.optInt("seconds", 60).coerceIn(15, 3600)
                handleSystemIntSetting(
                    app, hasPriv, Settings.System.SCREEN_OFF_TIMEOUT, sec * 1000, "screen_timeout", privilegedExec,
                )
            }
            "wifi", "data", "bluetooth", "airplane", "nfc", "dark_mode", "dnd", "wake", "sleep",
            "dismiss_keyguard", "location", "power_save", "stay_awake", "wm_size", "wm_density" ->
                handlePrivilegedToggle(app, op, backend, hasPriv, params, guard, privilegedExec)
            else -> throw IllegalArgumentException(
                "不支持的 device 操作：$op。可选 telemetry / network_info / battery_stats / sensors_thermal / get_location / wifi_list / wifi_connect / hotspot / bluetooth_devices / ime / tts / volume / ringer_mode / torch / vibrate / media / brightness / auto_rotate / rotation / screen_timeout / wifi / data / bluetooth / airplane / nfc / dark_mode / dnd / wake / sleep / dismiss_keyguard / location / power_save / stay_awake / wm_size / wm_density",
            )
        }
    }

    private fun collectTelemetry(app: Application): JSONObject {
        val batIntent = app.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = batIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = batIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val pct = if (level >= 0 && scale > 0) (level * 100 / scale) else -1
        val status = batIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
        val tempC = (batIntent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0) / 10.0

        val pm = app.getSystemService(PowerManager::class.java)
        val cm = app.getSystemService(ConnectivityManager::class.java)
        val caps = cm?.activeNetwork?.let { cm.getNetworkCapabilities(it) }
        val netType = when {
            caps == null -> "offline"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
            else -> "other"
        }
        val vpnActive = caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true

        val am = app.getSystemService(ActivityManager::class.java)
        val mi = ActivityManager.MemoryInfo()
        am?.getMemoryInfo(mi)
        val statFs = StatFs(Environment.getDataDirectory().absolutePath)

        val audio = app.getSystemService(AudioManager::class.java)
        fun volJson(stream: Int) = JSONObject()
            .put("current", audio?.getStreamVolume(stream) ?: 0)
            .put("max", audio?.getStreamMaxVolume(stream) ?: 0)

        val brightness = runCatching {
            Settings.System.getInt(app.contentResolver, Settings.System.SCREEN_BRIGHTNESS)
        }.getOrDefault(-1)
        val autoRotate = runCatching {
            Settings.System.getInt(app.contentResolver, Settings.System.ACCELEROMETER_ROTATION) == 1
        }.getOrDefault(false)
        val night = (app.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        val km = app.getSystemService(KeyguardManager::class.java)
        val ringer = when (audio?.ringerMode) {
            AudioManager.RINGER_MODE_SILENT -> "silent"
            AudioManager.RINGER_MODE_VIBRATE -> "vibrate"
            else -> "normal"
        }

        return JSONObject()
            .put("ok", true)
            .put("model", "${Build.MANUFACTURER} ${Build.MODEL}".trim())
            .put("androidVersion", Build.VERSION.RELEASE)
            .put("sdkInt", Build.VERSION.SDK_INT)
            .put("abi", Build.SUPPORTED_ABIS.firstOrNull().orEmpty())
            .put("screenOn", pm?.isInteractive ?: true)
            .put("keyguardLocked", km?.isKeyguardLocked ?: false)
            .put("deviceLocked", km?.isDeviceLocked ?: false)
            .put("deviceSecure", km?.isDeviceSecure ?: false)
            .put("ringerMode", ringer)
            .put("powerSaveMode", pm?.isPowerSaveMode ?: false)
            .put("darkMode", night)
            .put("brightness", brightness)
            .put("autoRotate", autoRotate)
            .put("writeSettingsGranted", Settings.System.canWrite(app))
            .put("battery", JSONObject().put("percent", pct).put("charging", charging).put("temperatureC", tempC))
            .put("network", JSONObject().put("type", netType).put("vpn", vpnActive))
            .put("memoryMb", JSONObject().put("available", mi.availMem / (1024 * 1024)).put("total", mi.totalMem / (1024 * 1024)))
            .put("storageGb", JSONObject()
                .put("available", String.format("%.2f", statFs.availableBytes / 1_073_741_824.0).toDouble())
                .put("total", String.format("%.2f", statFs.totalBytes / 1_073_741_824.0).toDouble()))
            .put("volumes", JSONObject()
                .put("music", volJson(AudioManager.STREAM_MUSIC))
                .put("ring", volJson(AudioManager.STREAM_RING))
                .put("alarm", volJson(AudioManager.STREAM_ALARM))
                .put("notification", volJson(AudioManager.STREAM_NOTIFICATION)))
    }

    private suspend fun collectNetworkInfo(
        app: Application,
        hasPriv: Boolean,
        privilegedExec: suspend (String, Int) -> RootFsDaemon.ExecOutput?,
    ): JSONObject {
        val cm = app.getSystemService(ConnectivityManager::class.java)
        val active = cm?.activeNetwork
        val caps = active?.let { cm.getNetworkCapabilities(it) }
        val link = active?.let { cm.getLinkProperties(it) }
        val addrs = JSONArray().apply { link?.linkAddresses?.forEach { put(it.address.hostAddress) } }
        val dns = JSONArray().apply { link?.dnsServers?.forEach { put(it.hostAddress) } }
        val res = JSONObject()
            .put("ok", true)
            .put("connected", caps != null)
            .put("wifi", caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true)
            .put("cellular", caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true)
            .put("vpn", caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true)
            .put("interfaceName", link?.interfaceName.orEmpty())
            .put("addresses", addrs)
            .put("dnsServers", dns)
            .put("downKbps", caps?.linkDownstreamBandwidthKbps ?: 0)
            .put("upKbps", caps?.linkUpstreamBandwidthKbps ?: 0)
        if (hasPriv) {
            val wifiLine = privilegedExec("dumpsys wifi | grep -m1 'mWifiInfo'", 8)?.stdout?.trim().orEmpty()
            if (wifiLine.isNotEmpty()) res.put("wifiDetail", wifiLine.take(320))
            val btLine = privilegedExec("dumpsys bluetooth_manager | grep -E 'enabled:|name:' | head -n 6", 8)?.stdout?.trim().orEmpty()
            if (btLine.isNotEmpty()) res.put("bluetoothDetail", btLine.take(320))
        }
        return res
    }

    private suspend fun collectBatteryStats(
        app: Application,
        hasPriv: Boolean,
        privilegedExec: suspend (String, Int) -> RootFsDaemon.ExecOutput?,
    ): JSONObject {
        val base = collectTelemetry(app)
        val bm = app.getSystemService(BatteryManager::class.java)
        val currentUa = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW) ?: 0
        val out = JSONObject()
            .put("ok", true)
            .put("battery", base.optJSONObject("battery"))
            .put("currentMicroAmps", currentUa)
        if (hasPriv) {
            val dump = privilegedExec("dumpsys battery | head -n 30", 8)?.stdout?.trim().orEmpty()
            if (dump.isNotEmpty()) out.put("rawBattery", dump.take(2000))
        }
        return out
    }

    @Suppress("MissingPermission")
    private suspend fun readLocation(
        app: Application,
        hasPriv: Boolean,
        privilegedExec: suspend (String, Int) -> RootFsDaemon.ExecOutput?,
    ): JSONObject {
        val fine = ContextCompat.checkSelfPermission(app, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(app, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (fine || coarse) {
            val lm = app.getSystemService(LocationManager::class.java)
            val providers = listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER)
            val loc = providers.mapNotNull { p -> runCatching { lm?.getLastKnownLocation(p) }.getOrNull() }
                .maxByOrNull { it.time }
            if (loc != null) {
                return JSONObject()
                    .put("ok", true)
                    .put("method", "location_manager")
                    .put("provider", loc.provider.orEmpty())
                    .put("latitude", loc.latitude)
                    .put("longitude", loc.longitude)
                    .put("accuracyMeters", loc.accuracy.toDouble())
                    .put("timestampMs", loc.time)
            }
        }
        if (hasPriv) {
            val dump = privilegedExec("dumpsys location | grep -iE 'last location|Location\\[' | head -n 12", 10)?.stdout?.trim().orEmpty()
            val m = Regex("""(-?\d+\.\d+)\s*,\s*(-?\d+\.\d+)""").find(dump)
            if (m != null) {
                return JSONObject()
                    .put("ok", true)
                    .put("method", "privileged_dumpsys")
                    .put("latitude", m.groupValues[1].toDouble())
                    .put("longitude", m.groupValues[2].toDouble())
                    .put("raw", dump.take(400))
            }
            return JSONObject().put("ok", true).put("method", "privileged_dumpsys").put("found", false).put("raw", dump.take(400))
        }
        throw IllegalStateException("缺少设备定位权限。请在「设置 → 手机操控」开启定位开关并授予定位权限")
    }

    private fun handleRingerMode(app: Application, params: JSONObject): JSONObject {
        val audio = app.getSystemService(AudioManager::class.java)
            ?: throw IllegalStateException("AudioManager 不可用")
        val modeStr = params.optString("mode", "normal").trim().lowercase()
        val mode = when (modeStr) {
            "normal", "ring" -> AudioManager.RINGER_MODE_NORMAL
            "vibrate" -> AudioManager.RINGER_MODE_VIBRATE
            "silent", "mute" -> AudioManager.RINGER_MODE_SILENT
            else -> throw IllegalArgumentException("不支持的响铃模式：$modeStr。可选 normal / vibrate / silent")
        }
        audio.ringerMode = mode
        return JSONObject().put("ok", true).put("operation", "ringer_mode").put("mode", modeStr)
    }

    private suspend fun collectThermalAndCpu(
        hasPriv: Boolean,
        privilegedExec: suspend (String, Int) -> RootFsDaemon.ExecOutput?,
    ): JSONObject {
        val out = JSONObject().put("ok", true)
        if (hasPriv) {
            val thermal = privilegedExec("dumpsys thermalservice | head -n 60", 10)?.stdout?.trim().orEmpty()
            val load = privilegedExec("cat /proc/loadavg 2>/dev/null; uptime 2>/dev/null", 6)?.stdout?.trim().orEmpty()
            out.put("thermal", thermal.take(4000)).put("load", load.take(300))
        } else {
            val load = runCatching { java.io.File("/proc/loadavg").readText().trim() }.getOrDefault("")
            out.put("load", load).put("note", "详细热温区数据需要 Root 或 Shizuku")
        }
        return out
    }

    private suspend fun listWifiNetworks(
        backend: MobileBackendKind,
        hasPriv: Boolean,
        params: JSONObject,
        privilegedExec: suspend (String, Int) -> RootFsDaemon.ExecOutput?,
    ): JSONObject {
        if (!hasPriv) throw IllegalStateException("扫描和列出 Wi-Fi 网络需要 Root 或 Shizuku")
        val saved = params.optBoolean("saved", false)
        val cmd = if (saved) "cmd wifi list-networks | head -n 80" else "cmd wifi start-scan >/dev/null 2>&1; cmd wifi list-scan-results | head -n 80"
        val res = privilegedExec(cmd, 15)
        if (res == null || res.exitCode != 0) throw IllegalStateException("获取 Wi-Fi 列表失败：${res?.stdout}")
        return JSONObject().put("ok", true).put("backend", backend.id).put("saved", saved).put("output", res.stdout.trim().take(12_000))
    }

    private suspend fun connectWifi(
        backend: MobileBackendKind,
        hasPriv: Boolean,
        params: JSONObject,
        privilegedExec: suspend (String, Int) -> RootFsDaemon.ExecOutput?,
    ): JSONObject {
        if (!hasPriv) throw IllegalStateException("连接指定 Wi-Fi 需要 Root 或 Shizuku")
        val ssid = params.optString("ssid").trim()
        require(ssid.isNotEmpty() && ssid.length <= 64 && !ssid.any { it == '\n' || it == '\r' || it == '\u0000' }) { "请提供有效的 Wi-Fi SSID" }
        val security = params.optString("security", "wpa2").trim().lowercase()
        require(security in setOf("open", "wpa2", "wpa3")) { "security 须为 open / wpa2 / wpa3" }
        val password = params.optString("password")
        val cmd = if (security == "open") {
            "cmd wifi connect-network ${shQuote(ssid)} open"
        } else {
            require(password.length in 8..63) { "Wi-Fi 密码长度须为 8–63 位" }
            "cmd wifi connect-network ${shQuote(ssid)} $security ${shQuote(password)}"
        }
        val res = privilegedExec(cmd, 20)
        if (res == null || res.exitCode != 0) throw IllegalStateException("连接 Wi-Fi 失败：${res?.stdout}")
        return JSONObject().put("ok", true).put("backend", backend.id).put("ssid", ssid).put("security", security).put("output", res.stdout.trim())
    }

    private suspend fun toggleHotspot(
        app: Application,
        backend: MobileBackendKind,
        hasPriv: Boolean,
        params: JSONObject,
        guard: MobileOperationGuard,
        privilegedExec: suspend (String, Int) -> RootFsDaemon.ExecOutput?,
    ): JSONObject {
        val enabled = params.optBoolean("enabled", true)
        if (hasPriv) {
            val cmd = if (enabled) {
                val ssid = params.optString("ssid").trim()
                val pass = params.optString("password").trim()
                if (ssid.isNotEmpty() && pass.length >= 8) {
                    "cmd wifi start-softap ${shQuote(ssid)} wpa2 ${shQuote(pass)}"
                } else {
                    "cmd wifi start-softap"
                }
            } else {
                "cmd wifi stop-softap"
            }
            val res = privilegedExec(cmd, 15)
            if (res != null && res.exitCode == 0) {
                return JSONObject().put("ok", true).put("backend", backend.id).put("hotspot", enabled).put("output", res.stdout.trim())
            }
        }
        if (params.optBoolean("openPanelFallback", true)) {
            withContext(Dispatchers.Main) {
                val intent = Intent(Settings.ACTION_WIRELESS_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                guard.requireMainScreen()
                app.startActivity(intent)
            }
            return JSONObject().put("ok", true).put("fallback", "settings_panel").put("message", "已打开网络设置页，可继续通过 UI 操控切换热点")
        }
        throw IllegalStateException("静默切换个人热点需要 Root 或 Shizuku 支持")
    }

    @Suppress("MissingPermission")
    private suspend fun listBluetoothDevices(
        app: Application,
        backend: MobileBackendKind,
        hasPriv: Boolean,
        privilegedExec: suspend (String, Int) -> RootFsDaemon.ExecOutput?,
    ): JSONObject {
        val hasPerm = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            ContextCompat.checkSelfPermission(app, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
        if (hasPerm) {
            val bm = app.getSystemService(android.bluetooth.BluetoothManager::class.java)
            val adapter = bm?.adapter
            if (adapter != null) {
                val arr = JSONArray()
                runCatching { adapter.bondedDevices.orEmpty() }.getOrDefault(emptySet()).forEach { dev ->
                    arr.put(JSONObject().put("name", dev.name.orEmpty()).put("address", dev.address.orEmpty()))
                }
                return JSONObject().put("ok", true).put("enabled", adapter.isEnabled).put("count", arr.length()).put("devices", arr)
            }
        }
        if (hasPriv) {
            val dump = privilegedExec("dumpsys bluetooth_manager | grep -E 'enabled:|Bonded devices|AdapterProperties|name:' | head -n 60", 10)?.stdout?.trim().orEmpty()
            return JSONObject().put("ok", true).put("backend", backend.id).put("raw", dump.take(6000))
        }
        throw IllegalStateException("读取蓝牙已配对设备需要 BLUETOOTH_CONNECT 权限、Root 或 Shizuku")
    }

    private suspend fun handleIme(
        backend: MobileBackendKind,
        hasPriv: Boolean,
        params: JSONObject,
        privilegedExec: suspend (String, Int) -> RootFsDaemon.ExecOutput?,
    ): JSONObject {
        if (!hasPriv) throw IllegalStateException("列出或切换系统输入法需要 Root 或 Shizuku")
        val mode = params.optString("mode", "list").trim().lowercase()
        return when (mode) {
            "list" -> {
                val res = privilegedExec("ime list -s", 10)
                val imes = res?.stdout?.lineSequence()?.map(String::trim)?.filter(String::isNotEmpty)?.toList().orEmpty()
                val cur = privilegedExec("settings get secure default_input_method", 8)?.stdout?.trim().orEmpty()
                JSONObject().put("ok", true).put("current", cur).put("imes", JSONArray(imes))
            }
            "set" -> {
                val id = params.optString("imeId").trim()
                require(Regex("""^[a-zA-Z0-9._/$]+$""").matches(id)) { "请提供有效的输入法 ID，如 com.google.android.inputmethod.latin/.LatinIME" }
                val res = privilegedExec("ime enable ${shQuote(id)} >/dev/null 2>&1; ime set ${shQuote(id)}", 12)
                if (res == null || res.exitCode != 0) throw IllegalStateException("切换输入法失败：${res?.stdout}")
                JSONObject().put("ok", true).put("imeId", id).put("output", res.stdout.trim())
            }
            else -> throw IllegalArgumentException("ime mode 须为 list 或 set")
        }
    }

    private suspend fun handleTts(app: Application, params: JSONObject): JSONObject {
        val stopOnly = params.optBoolean("stop", false)
        if (stopOnly) {
            runCatching { ttsEngine?.stop() }
            return JSONObject().put("ok", true).put("stopped", true)
        }
        val text = params.optString("text").trim()
        require(text.isNotEmpty() && text.length <= 800) { "tts 播报文本不能为空且不超过 800 字" }
        val engine = ttsEngine ?: run {
            val ready = CompletableDeferred<Boolean>()
            var created: TextToSpeech? = null
            created = withContext(Dispatchers.Main) {
                TextToSpeech(app) { status -> ready.complete(status == TextToSpeech.SUCCESS) }
            }
            val ok = withTimeoutOrNull(4_000L) { ready.await() } == true
            if (!ok) {
                runCatching { created.shutdown() }
                throw IllegalStateException("系统语音合成 (TTS) 引擎初始化失败")
            }
            ttsEngine = created
            created
        }
        val lang = params.optString("lang").trim().lowercase()
        val locale = when {
            lang.startsWith("en") -> Locale.US
            lang.startsWith("ja") -> Locale.JAPAN
            else -> Locale.SIMPLIFIED_CHINESE
        }
        runCatching { engine.language = locale }
        val rate = params.optDouble("rate", 1.0).toFloat().coerceIn(0.5f, 2.5f)
        runCatching { engine.setSpeechRate(rate) }
        val rc = engine.speak(text, TextToSpeech.QUEUE_FLUSH, null, "galiais-tts-${System.currentTimeMillis()}")
        return JSONObject().put("ok", rc == TextToSpeech.SUCCESS).put("length", text.length).put("lang", locale.toLanguageTag())
    }

    private fun handleVolume(app: Application, params: JSONObject): JSONObject {
        val audio = app.getSystemService(AudioManager::class.java)
            ?: throw IllegalStateException("AudioManager 不可用")
        val streamName = params.optString("stream", "music").trim().lowercase()
        val stream = when (streamName) {
            "music", "media" -> AudioManager.STREAM_MUSIC
            "ring" -> AudioManager.STREAM_RING
            "alarm" -> AudioManager.STREAM_ALARM
            "notification", "notif" -> AudioManager.STREAM_NOTIFICATION
            "call", "voice" -> AudioManager.STREAM_VOICE_CALL
            else -> throw IllegalArgumentException("不支持的音量通道：$streamName。可选 music / ring / alarm / notification / call")
        }
        val max = audio.getStreamMaxVolume(stream)
        val showUi = if (params.optBoolean("showUi", false)) AudioManager.FLAG_SHOW_UI else 0
        when {
            params.has("mute") -> {
                val dir = if (params.optBoolean("mute")) AudioManager.ADJUST_MUTE else AudioManager.ADJUST_UNMUTE
                audio.adjustStreamVolume(stream, dir, showUi)
            }
            params.has("percent") -> {
                val pct = params.optInt("percent").coerceIn(0, 100)
                val target = kotlin.math.round(max * pct / 100.0).toInt().coerceIn(0, max)
                audio.setStreamVolume(stream, target, showUi)
            }
            params.has("level") -> {
                val target = params.optInt("level").coerceIn(0, max)
                audio.setStreamVolume(stream, target, showUi)
            }
            params.has("delta") -> {
                val d = params.optInt("delta")
                val target = (audio.getStreamVolume(stream) + d).coerceIn(0, max)
                audio.setStreamVolume(stream, target, showUi)
            }
        }
        return JSONObject()
            .put("ok", true)
            .put("stream", streamName)
            .put("current", audio.getStreamVolume(stream))
            .put("max", max)
    }

    private fun handleTorch(app: Application, params: JSONObject): JSONObject {
        val enabled = params.optBoolean("enabled", true)
        val cm = app.getSystemService(CameraManager::class.java)
            ?: throw IllegalStateException("CameraManager 不可用")
        val camId = cm.cameraIdList.firstOrNull { id ->
            val chars = cm.getCameraCharacteristics(id)
            chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true &&
                chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
        } ?: cm.cameraIdList.firstOrNull { id ->
            cm.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        } ?: throw IllegalStateException("设备未检测到可用闪光灯")
        cm.setTorchMode(camId, enabled)
        return JSONObject().put("ok", true).put("torch", enabled).put("cameraId", camId)
    }

    private fun handleVibrate(app: Application, params: JSONObject): JSONObject {
        val ms = params.optLong("durationMs", 150L).coerceIn(30L, 2000L)
        val vib = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            app.getSystemService(VibratorManager::class.java)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            app.getSystemService(Vibrator::class.java)
        } ?: throw IllegalStateException("震动马达服务不可用")
        vib.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE))
        return JSONObject().put("ok", true).put("durationMs", ms)
    }

    private fun handleMedia(app: Application, params: JSONObject): JSONObject {
        val audio = app.getSystemService(AudioManager::class.java)
            ?: throw IllegalStateException("AudioManager 不可用")
        val cmd = params.optString("command", "play_pause").trim().lowercase()
        val code = when (cmd) {
            "play_pause", "toggle" -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
            "play" -> KeyEvent.KEYCODE_MEDIA_PLAY
            "pause" -> KeyEvent.KEYCODE_MEDIA_PAUSE
            "next" -> KeyEvent.KEYCODE_MEDIA_NEXT
            "previous", "prev" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
            "stop" -> KeyEvent.KEYCODE_MEDIA_STOP
            else -> throw IllegalArgumentException("不支持的媒体控制指令：$cmd")
        }
        val now = SystemClock.uptimeMillis()
        audio.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, code, 0))
        audio.dispatchMediaKeyEvent(KeyEvent(now, now + 15, KeyEvent.ACTION_UP, code, 0))
        return JSONObject().put("ok", true).put("mediaCommand", cmd)
    }

    private suspend fun handleBrightness(
        app: Application,
        hasPriv: Boolean,
        params: JSONObject,
        privilegedExec: suspend (String, Int) -> RootFsDaemon.ExecOutput?,
    ): JSONObject {
        val auto = if (params.has("auto")) params.optBoolean("auto") else null
        val value = when {
            params.has("percent") -> kotlin.math.round(params.optInt("percent").coerceIn(0, 100) * 2.55).toInt().coerceIn(1, 255)
            params.has("value") -> params.optInt("value").coerceIn(1, 255)
            else -> null
        }
        if (hasPriv) {
            if (auto != null) {
                privilegedExec("settings put system screen_brightness_mode ${if (auto) 1 else 0}", 10)
            }
            if (value != null) {
                if (auto == null) privilegedExec("settings put system screen_brightness_mode 0", 10)
                privilegedExec("settings put system screen_brightness $value", 10)
            }
            return JSONObject().put("ok", true).put("method", "privileged").put("brightness", value).put("auto", auto)
        }
        if (!Settings.System.canWrite(app)) {
            throw IllegalStateException("请在「设置 → 手机操控」授予修改系统设置权限，再调整亮度。")
        }
        if (auto != null) {
            Settings.System.putInt(app.contentResolver, Settings.System.SCREEN_BRIGHTNESS_MODE, if (auto) 1 else 0)
        }
        if (value != null) {
            if (auto == null) Settings.System.putInt(app.contentResolver, Settings.System.SCREEN_BRIGHTNESS_MODE, 0)
            Settings.System.putInt(app.contentResolver, Settings.System.SCREEN_BRIGHTNESS, value)
        }
        return JSONObject().put("ok", true).put("method", "write_settings").put("brightness", value).put("auto", auto)
    }

    private suspend fun handleSystemIntSetting(
        app: Application,
        hasPriv: Boolean,
        key: String,
        value: Int,
        label: String,
        privilegedExec: suspend (String, Int) -> RootFsDaemon.ExecOutput?,
    ): JSONObject {
        if (hasPriv) {
            val res = privilegedExec("settings put system $key $value", 10)
            if (res == null || res.exitCode != 0) throw IllegalStateException("写入系统设置失败：${res?.stdout}")
            return JSONObject().put("ok", true).put("method", "privileged").put(label, value)
        }
        if (!Settings.System.canWrite(app)) {
            throw IllegalStateException("免 Root 修改 $label 需要授予「修改系统设置」权限，请先在「设置 → 手机操控」授权")
        }
        Settings.System.putInt(app.contentResolver, key, value)
        return JSONObject().put("ok", true).put("method", "write_settings").put(label, value)
    }

    private suspend fun handlePrivilegedToggle(
        app: Application,
        op: String,
        backend: MobileBackendKind,
        hasPriv: Boolean,
        params: JSONObject,
        guard: MobileOperationGuard,
        privilegedExec: suspend (String, Int) -> RootFsDaemon.ExecOutput?,
    ): JSONObject {
        val enabled = params.optBoolean("enabled", true)
        val onOff = if (enabled) "enable" else "disable"
        if (!hasPriv) {
            val panelAction = when (op) {
                "wifi", "data", "airplane" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) Settings.Panel.ACTION_INTERNET_CONNECTIVITY else Settings.ACTION_WIFI_SETTINGS
                "nfc" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) Settings.Panel.ACTION_NFC else Settings.ACTION_NFC_SETTINGS
                "bluetooth" -> Settings.ACTION_BLUETOOTH_SETTINGS
                "dark_mode" -> Settings.ACTION_DISPLAY_SETTINGS
                "location" -> Settings.ACTION_LOCATION_SOURCE_SETTINGS
                else -> null
            }
            if (panelAction != null && params.optBoolean("openPanelFallback", true)) {
                withContext(Dispatchers.Main) {
                    guard.requireMainScreen()
                    app.startActivity(Intent(panelAction).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }
                return JSONObject()
                    .put("ok", true)
                    .put("backend", backend.id)
                    .put("fallback", "settings_panel")
                    .put("panelAction", panelAction)
                    .put("message", "免 Root 模式无法静默改写 $op，已弹出系统设置面板，可继续结合 UI 树与点击完成切换")
            }
            throw IllegalStateException("无障碍模式无法静默执行 $op。请启用 Root 或 Shizuku，或设置 openPanelFallback=true 打开系统面板")
        }

        val cmd = when (op) {
            "wifi" -> "svc wifi $onOff"
            "data" -> "svc data $onOff"
            "bluetooth" -> "svc bluetooth $onOff"
            "nfc" -> "svc nfc $onOff"
            "airplane" -> "cmd connectivity airplane-mode $onOff"
            "dark_mode" -> "cmd uimode night ${if (enabled) "yes" else "no"}"
            "dnd" -> "cmd notification set_dnd ${if (enabled) "on" else "off"}"
            "wake" -> "input keyevent 224"
            "sleep" -> "input keyevent 223"
            "dismiss_keyguard" -> {
                val km = app.getSystemService(KeyguardManager::class.java)
                if (km != null && km.isDeviceSecure && km.isKeyguardLocked) {
                    throw SecurityException("设备已启用安全锁屏（密码/图案/生物识别），安全护栏禁止自动绕过锁屏，请手动解锁")
                }
                "input keyevent 224 && wm dismiss-keyguard"
            }
            "location" -> if (enabled) {
                "(cmd location set-location-enabled true 2>/dev/null || settings put secure location_mode 3)"
            } else {
                "(cmd location set-location-enabled false 2>/dev/null || settings put secure location_mode 0)"
            }
            "power_save" -> "cmd power set-mode ${if (enabled) 1 else 0}"
            "stay_awake" -> "svc power stayon ${if (enabled) "true" else "false"}"
            "wm_size" -> {
                val spec = params.optString("value").trim()
                require(spec == "reset" || Regex("^\\d{3,4}x\\d{3,4}$").matches(spec)) { "wm_size 请填写宽度x高度，如 1080x2400，或填写 reset" }
                "wm size $spec"
            }
            "wm_density" -> {
                val spec = params.optString("value").trim()
                require(spec == "reset" || (spec.toIntOrNull() in 120..800)) { "wm_density 须为 120–800 整数或 reset" }
                "wm density $spec"
            }
            else -> throw IllegalArgumentException("未知操作：$op")
        }
        val res = privilegedExec(cmd, 15)
        if (res == null || res.exitCode != 0) {
            throw IllegalStateException("执行 $op 失败：${res?.stdout?.ifBlank { "exit=${res.exitCode}" }}")
        }
        return JSONObject()
            .put("ok", true)
            .put("backend", backend.id)
            .put("operation", op)
            .put("output", res.stdout.trim())
    }
}
