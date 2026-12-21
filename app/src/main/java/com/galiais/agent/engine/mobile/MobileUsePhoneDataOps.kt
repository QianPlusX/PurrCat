package com.galiais.agent.engine.mobile

import android.Manifest
import android.app.Application
import android.content.ContentProviderOperation
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.CalendarContract
import android.provider.CallLog
import android.provider.ContactsContract
import android.provider.MediaStore
import android.provider.Telephony
import android.telecom.TelecomManager
import android.telephony.SmsManager
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat
import com.galiais.agent.engine.fs.RootFsDaemon
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * 全手机数据与通信执行器（短信、通讯录、通话记录/拨号、日历、相册/媒体库/下载、受保护 ContentProvider）：
 * - chroot (Root) / Shizuku：优先原生 ContentResolver/SmsManager（开启按需自动授权时仅授已开启域权限），
 *   未授权时读操作平滑走 `content query`，零手动干预；
 * - PRoot 免 Root：完整利用 Android 运行时权限 + ContentResolver + SmsManager + Intent 草稿降级。
 */
internal object MobileUsePhoneDataOps {

    private val SAFE_CONTENT_URI_RE = Regex("""^content://[a-zA-Z0-9._-]+(?:/[a-zA-Z0-9._:/-]*)?$""")
    private val SAFE_COL_RE = Regex("""^[a-zA-Z0-9_]+$""")
    private val SENSITIVE_URI_KEYWORDS = listOf(
        "keystore", "credential", "password", "locksettings", "biometric", "keyguard",
        "accounts", "auth_token", "onepassword", "bitwarden", "keepass", "authenticator",
    )

    private fun shQuote(s: String): String = "'" + s.replace("'", "'\"'\"'") + "'"

    internal fun hasPermission(app: Application, perm: String): Boolean =
        ContextCompat.checkSelfPermission(app, perm) == PackageManager.PERMISSION_GRANTED

    /** 校验通用 ContentProvider URI 合法性，默认硬拒绝凭据、密钥库、锁屏及用户黑名单包对应的 URI；用户解除内置硬限制后仅保留用户黑名单。 */
    internal fun validateContentUri(
        rawUri: String,
        userBlockedPackages: List<String> = emptyList(),
        bypassBuiltinGuards: Boolean = false,
    ): String {
        val clean = rawUri.trim()
        require(SAFE_CONTENT_URI_RE.matches(clean) && !clean.contains("..")) {
            "无效的 ContentProvider URI：$rawUri"
        }
        val lower = clean.lowercase()
        val authority = lower.removePrefix("content://").substringBefore('/')
        if (MobileUseLogic.isHardDeniedPackage(authority, userBlockedPackages, bypassBuiltinGuards = bypassBuiltinGuards)) {
            throw SecurityException("禁止访问受硬拒绝保护的 ContentProvider：$authority")
        }
        if (!bypassBuiltinGuards && SENSITIVE_URI_KEYWORDS.any { kw -> authority.contains(kw) || lower.contains("/$kw") }) {
            throw SecurityException("安全护栏禁止通过通用 ContentProvider 访问凭据/锁屏敏感数据：$clean")
        }
        return clean
    }

    internal fun callTypeLabel(type: Int): String = when (type) {
        1 -> "incoming"
        2 -> "outgoing"
        3 -> "missed"
        4 -> "voicemail"
        5 -> "rejected"
        6 -> "blocked"
        else -> "other"
    }

    internal fun smsTypeLabel(type: Int): String = when (type) {
        1 -> "inbox"
        2 -> "sent"
        3 -> "draft"
        4 -> "outbox"
        5 -> "failed"
        6 -> "queued"
        else -> "other"
    }

    private suspend fun ensurePermissionOrAutoGrant(
        app: Application,
        cfg: MobileUseConfig,
        backend: MobileBackendKind,
        permission: String,
        privilegedExec: suspend (String, Int) -> RootFsDaemon.ExecOutput?,
    ): Boolean {
        if (hasPermission(app, permission)) return true
        val hasPriv = backend == MobileBackendKind.ROOT || backend == MobileBackendKind.SHIZUKU
        if (hasPriv && cfg.allowAutoGrantPermissions) {
            privilegedExec("pm grant ${shQuote(app.packageName)} ${shQuote(permission)}", 10)
            if (hasPermission(app, permission)) return true
        }
        return false
    }

    // ==================== 1. 短信（读取 / 搜索 / 会话 / 验证码 / 发送 / 草稿） ====================

    suspend fun executeSms(
        app: Application,
        cfg: MobileUseConfig,
        backend: MobileBackendKind,
        params: JSONObject,
        rateLimiter: MobileOutboundRateLimiter,
        guard: MobileOperationGuard,
        privilegedExec: suspend (String, Int) -> RootFsDaemon.ExecOutput?,
    ): JSONObject {
        val op = params.optString("operation", "list").trim().lowercase()
        val hasPriv = backend == MobileBackendKind.ROOT || backend == MobileBackendKind.SHIZUKU
        return when (op) {
            "status" -> JSONObject()
                .put("ok", true)
                .put("allowSmsRead", cfg.allowSmsRead)
                .put("allowSmsSend", cfg.allowSmsSend)
                .put("readSmsGranted", hasPermission(app, Manifest.permission.READ_SMS))
                .put("sendSmsGranted", hasPermission(app, Manifest.permission.SEND_SMS))
                .put("privilegedFallback", hasPriv)
                .put("recipientWhitelistCount", cfg.allowedSmsRecipients.size)
            "list", "search", "read", "otp", "threads" -> {
                val limit = params.optInt("limit", if (op == "otp") 25 else 30).coerceIn(1, 100)
                val box = params.optString("box", "all").trim().lowercase()
                val query = params.optString("query").trim()
                val addressFilter = params.optString("address").trim()
                val rows = readSmsRows(app, cfg, backend, box, limit * 3, privilegedExec)
                val filtered = rows.filter { row ->
                    val addr = row["address"].orEmpty()
                    val body = row["body"].orEmpty()
                    val addrOk = addressFilter.isEmpty() || addr.contains(addressFilter, ignoreCase = true)
                    val qOk = query.isEmpty() || body.contains(query, ignoreCase = true) || addr.contains(query, ignoreCase = true)
                    addrOk && qOk
                }
                if (op == "otp") {
                    val maxAgeMs = params.optLong("maxAgeSec", 600L).coerceIn(30L, 86400L) * 1000L
                    val now = System.currentTimeMillis()
                    for (row in filtered) {
                        val ts = row["date"]?.toLongOrNull() ?: 0L
                        if (ts > 0L && now - ts > maxAgeMs) continue
                        val body = row["body"].orEmpty()
                        val code = MobileUseLogic.extractOtpCode(body) ?: continue
                        return JSONObject()
                            .put("ok", true)
                            .put("found", true)
                            .put("source", "sms")
                            .put("otp", JSONObject()
                                .put("code", code)
                                .put("address", row["address"].orEmpty())
                                .put("body", body.take(280))
                                .put("date", ts)
                                .put("id", row["_id"].orEmpty()))
                    }
                    // 若同时开启了通知读取，平滑补充查通知栏近期验证码
                    if (cfg.allowNotifications) {
                        GaliaisNotificationListenerService.instance?.findRecentOtp(maxAgeMs)?.let { hit ->
                            return JSONObject().put("ok", true).put("found", true).put("source", "notification").put("otp", hit)
                        }
                    }
                    return JSONObject().put("ok", true).put("found", false)
                }
                if (op == "threads") {
                    val byThread = LinkedHashMap<String, JSONObject>()
                    for (row in filtered) {
                        val tid = row["thread_id"].orEmpty().ifBlank { row["address"].orEmpty() }
                        if (tid.isEmpty() || byThread.containsKey(tid)) continue
                        byThread[tid] = smsRowToJson(row)
                        if (byThread.size >= limit) break
                    }
                    val arr = JSONArray().apply { byThread.values.forEach { put(it) } }
                    return JSONObject().put("ok", true).put("count", arr.length()).put("threads", arr)
                }
                val out = JSONArray()
                filtered.take(limit).forEach { out.put(smsRowToJson(it)) }
                JSONObject().put("ok", true).put("count", out.length()).put("messages", out)
            }
            "wait_otp" -> {
                val timeoutSec = params.optInt("timeoutSec", 45).coerceIn(5, 120)
                val startedAt = System.currentTimeMillis() - params.optLong("lookbackSec", 5L).coerceIn(0L, 60L) * 1000L
                val deadline = System.currentTimeMillis() + timeoutSec * 1000L
                val addrFilter = params.optString("address").trim()
                val query = params.optString("query").trim()
                while (System.currentTimeMillis() <= deadline) {
                    currentCoroutineContext().ensureActive()
                    val smsHit = runCatching {
                        readSmsRows(app, cfg, backend, "inbox", 15, privilegedExec).firstOrNull { row ->
                            val ts = row["date"]?.toLongOrNull() ?: 0L
                            val addr = row["address"].orEmpty()
                            val body = row["body"].orEmpty()
                            ts >= startedAt &&
                                (addrFilter.isEmpty() || addr.contains(addrFilter, ignoreCase = true)) &&
                                (query.isEmpty() || body.contains(query, ignoreCase = true)) &&
                                MobileUseLogic.extractOtpCode(body) != null
                        }
                    }.getOrNull()
                    if (smsHit != null) {
                        val body = smsHit["body"].orEmpty()
                        return JSONObject()
                            .put("ok", true)
                            .put("found", true)
                            .put("source", "sms")
                            .put("elapsedMs", System.currentTimeMillis() - startedAt)
                            .put("otp", JSONObject()
                                .put("code", MobileUseLogic.extractOtpCode(body))
                                .put("address", smsHit["address"].orEmpty())
                                .put("body", body.take(280))
                                .put("date", smsHit["date"]?.toLongOrNull() ?: 0L))
                    }
                    if (cfg.allowNotifications) {
                        val notifHit = GaliaisNotificationListenerService.instance?.findRecentOtp((System.currentTimeMillis() - startedAt).coerceAtLeast(1000L))
                        if (notifHit != null && notifHit.optLong("postTime", 0L) >= startedAt) {
                            return JSONObject()
                                .put("ok", true)
                                .put("found", true)
                                .put("source", "notification")
                                .put("elapsedMs", System.currentTimeMillis() - startedAt)
                                .put("otp", notifHit)
                        }
                    }
                    delay(1200L)
                }
                JSONObject().put("ok", true).put("found", false).put("timedOut", true).put("timeoutSec", timeoutSec)
            }
            "mark_read" -> {
                val id = params.optString("id").trim()
                val threadId = params.optString("threadId").trim()
                require((id.isNotEmpty() && id.all(Char::isDigit)) || (threadId.isNotEmpty() && threadId.all(Char::isDigit))) {
                    "mark_read 需要提供数字类型的 id 或 threadId"
                }
                val where = if (id.isNotEmpty()) "_id=$id" else "thread_id=$threadId"
                if (hasPriv) {
                    val res = privilegedExec("content update --uri content://sms --bind read:i:1 --where ${shQuote(where)}", 12)
                    if (res != null && res.exitCode == 0) {
                        return JSONObject().put("ok", true).put("operation", "mark_read").put("where", where).put("method", "${backend.id}_content")
                    }
                }
                throw IllegalStateException("标记短信已读需要 Root、Shizuku 或默认短信应用权限")
            }
            "draft" -> {
                val phone = MobileUseLogic.normalizePhoneNumber(params.optString("phone"))
                require(MobileUseLogic.isValidDialablePhone(phone)) { "请提供有效的收件人号码 phone" }
                val body = params.optString("body")
                val intent = Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:${Uri.encode(phone)}")).apply {
                    putExtra("sms_body", body)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                withContext(Dispatchers.Main) { guard.requireMainScreen(); app.startActivity(intent) }
                JSONObject().put("ok", true).put("operation", "draft").put("phone", phone).put("length", body.length)
            }
            "send" -> {
                val phone = MobileUseSecurityPolicy.validateOutboundRecipient(cfg, params.optString("phone"), "发送短信")
                val body = MobileUseSecurityPolicy.smsBody(params)
                if (!cfg.bypassBuiltinGuards) rateLimiter.checkAndRecord("sms_send", label = "发送短信")
                val granted = ensurePermissionOrAutoGrant(app, cfg, backend, Manifest.permission.SEND_SMS, privilegedExec)
                if (!granted) {
                    if (params.optBoolean("draftFallback", false)) {
                        val intent = Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:${Uri.encode(phone)}")).apply {
                            putExtra("sms_body", body)
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        withContext(Dispatchers.Main) { guard.requireMainScreen(); app.startActivity(intent) }
                        return JSONObject().put("ok", true).put("operation", "send").put("fallback", "sms_draft").put("phone", phone)
                    }
                    throw IllegalStateException("缺少发送短信权限（SEND_SMS），请在「设置 → 手机操控」授权或开启「自动授予已开能力权限」")
                }
                val simSlot = params.optInt("simSlot", -1)
                val smsMgr = resolveSmsManager(app, simSlot)
                val parts = smsMgr.divideMessage(body)
                guard.checkActive()
                if (parts.size > 1) {
                    smsMgr.sendMultipartTextMessage(phone, null, parts, null, null)
                } else {
                    smsMgr.sendTextMessage(phone, null, body, null, null)
                }
                JSONObject()
                    .put("ok", true)
                    .put("operation", "send")
                    .put("phone", phone)
                    .put("parts", parts.size)
                    .put("length", body.length)
            }
            else -> throw IllegalArgumentException("不支持的 sms 操作：$op。可选 status / list / search / read / threads / otp / wait_otp / mark_read / send / draft")
        }
    }

    @Suppress("DEPRECATION")
    private fun resolveSmsManager(app: Application, simSlot: Int): SmsManager {
        if (simSlot >= 0 && hasPermission(app, Manifest.permission.READ_PHONE_STATE)) {
            val subMgr = app.getSystemService(SubscriptionManager::class.java)
            val subId = runCatching {
                subMgr?.activeSubscriptionInfoList?.firstOrNull { it.simSlotIndex == simSlot }?.subscriptionId
            }.getOrNull()
            if (subId != null) {
                return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    app.getSystemService(SmsManager::class.java).createForSubscriptionId(subId)
                } else {
                    SmsManager.getSmsManagerForSubscriptionId(subId)
                }
            }
        }
        check(simSlot < 0) { "无法确认指定的 SIM 卡，已停止发送" }
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            app.getSystemService(SmsManager::class.java)
        } else {
            SmsManager.getDefault()
        }
    }

    private fun smsRowToJson(row: Map<String, String>): JSONObject {
        val typeInt = row["type"]?.toIntOrNull() ?: 0
        return JSONObject()
            .put("id", row["_id"].orEmpty())
            .put("threadId", row["thread_id"].orEmpty())
            .put("address", row["address"].orEmpty())
            .put("body", row["body"].orEmpty().take(1000))
            .put("date", row["date"]?.toLongOrNull() ?: 0L)
            .put("type", smsTypeLabel(typeInt))
            .put("read", row["read"] == "1")
    }

    private suspend fun readSmsRows(
        app: Application,
        cfg: MobileUseConfig,
        backend: MobileBackendKind,
        box: String,
        limit: Int,
        privilegedExec: suspend (String, Int) -> RootFsDaemon.ExecOutput?,
    ): List<Map<String, String>> {
        val uriStr = when (box) {
            "inbox" -> "content://sms/inbox"
            "sent" -> "content://sms/sent"
            "draft" -> "content://sms/draft"
            else -> "content://sms"
        }
        val cols = listOf("_id", "thread_id", "address", "body", "date", "type", "read")
        if (ensurePermissionOrAutoGrant(app, cfg, backend, Manifest.permission.READ_SMS, privilegedExec)) {
            val rows = ArrayList<Map<String, String>>()
            app.contentResolver.query(
                Uri.parse(uriStr),
                cols.toTypedArray(),
                null,
                null,
                "${Telephony.Sms.DATE} DESC",
            )?.use { c ->
                while (c.moveToNext() && rows.size < limit) {
                    val m = LinkedHashMap<String, String>(cols.size)
                    for ((i, col) in cols.withIndex()) m[col] = c.getString(i).orEmpty()
                    rows += m
                }
            }
            return rows
        }
        val hasPriv = backend == MobileBackendKind.ROOT || backend == MobileBackendKind.SHIZUKU
        if (hasPriv) {
            val cmd = "content query --uri ${shQuote(uriStr)} --projection ${cols.joinToString(":")} --sort ${shQuote("date DESC")} | head -n ${limit * 4}"
            val res = privilegedExec(cmd, 15)
            if (res != null && res.exitCode == 0) {
                return MobileUseLogic.parseContentQueryRows(res.stdout, cols).take(limit)
            }
        }
        throw IllegalStateException("缺少读取短信权限（READ_SMS），请在「设置 → 手机操控」授予")
    }

    // ==================== 2. 通讯录（读取 / 搜索 / 号码反查 / 新建） ====================

    suspend fun executeContacts(
        app: Application,
        cfg: MobileUseConfig,
        backend: MobileBackendKind,
        params: JSONObject,
        guard: MobileOperationGuard,
        privilegedExec: suspend (String, Int) -> RootFsDaemon.ExecOutput?,
    ): JSONObject {
        val op = params.optString("operation", "list").trim().lowercase()
        val hasPriv = backend == MobileBackendKind.ROOT || backend == MobileBackendKind.SHIZUKU
        return when (op) {
            "status" -> JSONObject()
                .put("ok", true)
                .put("allowContacts", cfg.allowContacts)
                .put("readContactsGranted", hasPermission(app, Manifest.permission.READ_CONTACTS))
                .put("writeContactsGranted", hasPermission(app, Manifest.permission.WRITE_CONTACTS))
                .put("privilegedFallback", hasPriv)
            "list", "search", "lookup" -> {
                val query = params.optString("query").trim()
                val phoneQuery = MobileUseLogic.normalizePhoneNumber(params.optString("phone"))
                val limit = params.optInt("limit", 50).coerceIn(1, 200)
                val cols = listOf("contact_id", "display_name", "data1")
                val rows = readContactRows(app, cfg, backend, cols, limit * 4, privilegedExec)
                val out = JSONArray()
                val seen = HashSet<String>()
                for (row in rows) {
                    if (out.length() >= limit) break
                    val name = row["display_name"].orEmpty()
                    val num = row["data1"].orEmpty()
                    val normNum = MobileUseLogic.normalizePhoneNumber(num)
                    if (query.isNotEmpty() && !name.contains(query, ignoreCase = true) && !num.contains(query, ignoreCase = true)) continue
                    if (phoneQuery.isNotEmpty() && !normNum.endsWith(phoneQuery.takeLast(minOf(7, phoneQuery.length))) && !normNum.contains(phoneQuery)) continue
                    val dedupKey = "$name|$normNum"
                    if (!seen.add(dedupKey)) continue
                    out.put(JSONObject()
                        .put("contactId", row["contact_id"].orEmpty())
                        .put("name", name)
                        .put("phone", num))
                }
                JSONObject().put("ok", true).put("count", out.length()).put("contacts", out)
            }
            "add" -> {
                val name = params.optString("name").trim()
                val phone = MobileUseLogic.normalizePhoneNumber(params.optString("phone"))
                require(name.isNotEmpty() && MobileUseLogic.isValidDialablePhone(phone)) { "新建联系人须提供 name 与有效 phone" }
                if (ensurePermissionOrAutoGrant(app, cfg, backend, Manifest.permission.WRITE_CONTACTS, privilegedExec)) {
                    val ops = ArrayList<ContentProviderOperation>()
                    ops += ContentProviderOperation.newInsert(ContactsContract.RawContacts.CONTENT_URI)
                        .withValue(ContactsContract.RawContacts.ACCOUNT_TYPE, null)
                        .withValue(ContactsContract.RawContacts.ACCOUNT_NAME, null)
                        .build()
                    ops += ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
                        .withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, 0)
                        .withValue(ContactsContract.Data.MIMETYPE, ContactsContract.CommonDataKinds.StructuredName.CONTENT_ITEM_TYPE)
                        .withValue(ContactsContract.CommonDataKinds.StructuredName.DISPLAY_NAME, name)
                        .build()
                    ops += ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
                        .withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, 0)
                        .withValue(ContactsContract.Data.MIMETYPE, ContactsContract.CommonDataKinds.Phone.CONTENT_ITEM_TYPE)
                        .withValue(ContactsContract.CommonDataKinds.Phone.NUMBER, phone)
                        .withValue(ContactsContract.CommonDataKinds.Phone.TYPE, ContactsContract.CommonDataKinds.Phone.TYPE_MOBILE)
                        .build()
                    app.contentResolver.applyBatch(ContactsContract.AUTHORITY, ops)
                    JSONObject().put("ok", true).put("operation", "add").put("name", name).put("phone", phone)
                } else {
                    val intent = Intent(ContactsContract.Intents.Insert.ACTION).apply {
                        type = ContactsContract.RawContacts.CONTENT_TYPE
                        putExtra(ContactsContract.Intents.Insert.NAME, name)
                        putExtra(ContactsContract.Intents.Insert.PHONE, phone)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    withContext(Dispatchers.Main) { guard.requireMainScreen(); app.startActivity(intent) }
                    JSONObject().put("ok", true).put("operation", "add").put("fallback", "contacts_ui").put("name", name).put("phone", phone)
                }
            }
            "delete" -> {
                val contactId = params.optString("contactId").trim()
                require(contactId.isNotEmpty() && contactId.all(Char::isDigit)) { "delete 必须提供数字类型的 contactId" }
                if (ensurePermissionOrAutoGrant(app, cfg, backend, Manifest.permission.WRITE_CONTACTS, privilegedExec)) {
                    val deleted = app.contentResolver.delete(
                        ContactsContract.RawContacts.CONTENT_URI,
                        "${ContactsContract.RawContacts.CONTACT_ID}=?",
                        arrayOf(contactId),
                    )
                    JSONObject().put("ok", deleted > 0).put("operation", "delete").put("contactId", contactId).put("deletedRows", deleted)
                } else if (hasPriv) {
                    val res = privilegedExec("content delete --uri content://com.android.contacts/raw_contacts --where ${shQuote("contact_id=$contactId")}", 12)
                    if (res == null || res.exitCode != 0) throw IllegalStateException("删除联系人失败：${res?.stdout}")
                    JSONObject().put("ok", true).put("operation", "delete").put("contactId", contactId).put("method", "${backend.id}_content")
                } else {
                    throw IllegalStateException("删除联系人需要 WRITE_CONTACTS 权限、Root 或 Shizuku")
                }
            }
            else -> throw IllegalArgumentException("不支持的 contacts 操作：$op。可选 status / list / search / lookup / add / delete")
        }
    }

    private suspend fun readContactRows(
        app: Application,
        cfg: MobileUseConfig,
        backend: MobileBackendKind,
        cols: List<String>,
        limit: Int,
        privilegedExec: suspend (String, Int) -> RootFsDaemon.ExecOutput?,
    ): List<Map<String, String>> {
        if (ensurePermissionOrAutoGrant(app, cfg, backend, Manifest.permission.READ_CONTACTS, privilegedExec)) {
            val rows = ArrayList<Map<String, String>>()
            app.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                cols.toTypedArray(),
                null,
                null,
                "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} ASC",
            )?.use { c ->
                while (c.moveToNext() && rows.size < limit) {
                    val m = LinkedHashMap<String, String>(cols.size)
                    for ((i, col) in cols.withIndex()) m[col] = c.getString(i).orEmpty()
                    rows += m
                }
            }
            return rows
        }
        val hasPriv = backend == MobileBackendKind.ROOT || backend == MobileBackendKind.SHIZUKU
        if (hasPriv) {
            val cmd = "content query --uri content://com.android.contacts/data/phones --projection ${cols.joinToString(":")} | head -n $limit"
            val res = privilegedExec(cmd, 15)
            if (res != null && res.exitCode == 0) {
                return MobileUseLogic.parseContentQueryRows(res.stdout, cols).take(limit)
            }
        }
        throw IllegalStateException("缺少读取通讯录权限（READ_CONTACTS），请在「设置 → 手机操控」授予")
    }

    // ==================== 3. 通话记录 / 电话状态 / 拨号 / 接听挂断 ====================

    @Suppress("DEPRECATION")
    suspend fun executePhone(
        app: Application,
        cfg: MobileUseConfig,
        backend: MobileBackendKind,
        params: JSONObject,
        rateLimiter: MobileOutboundRateLimiter,
        guard: MobileOperationGuard,
        privilegedExec: suspend (String, Int) -> RootFsDaemon.ExecOutput?,
    ): JSONObject {
        val op = params.optString("operation", "state").trim().lowercase()
        val hasPriv = backend == MobileBackendKind.ROOT || backend == MobileBackendKind.SHIZUKU
        return when (op) {
            "status" -> JSONObject()
                .put("ok", true)
                .put("allowPhoneCalls", cfg.allowPhoneCalls)
                .put("callLogGranted", hasPermission(app, Manifest.permission.READ_CALL_LOG))
                .put("callPhoneGranted", hasPermission(app, Manifest.permission.CALL_PHONE))
                .put("phoneStateGranted", hasPermission(app, Manifest.permission.READ_PHONE_STATE))
                .put("answerCallsGranted", hasPermission(app, Manifest.permission.ANSWER_PHONE_CALLS))
                .put("privilegedFallback", hasPriv)
            "state" -> {
                val tm = app.getSystemService(TelephonyManager::class.java)
                val stateGranted = ensurePermissionOrAutoGrant(app, cfg, backend, Manifest.permission.READ_PHONE_STATE, privilegedExec)
                var callState = "unknown"
                if (stateGranted && tm != null) {
                    callState = when (runCatching { tm.callState }.getOrDefault(-1)) {
                        TelephonyManager.CALL_STATE_IDLE -> "idle"
                        TelephonyManager.CALL_STATE_RINGING -> "ringing"
                        TelephonyManager.CALL_STATE_OFFHOOK -> "offhook"
                        else -> "unknown"
                    }
                } else if (hasPriv) {
                    val dump = privilegedExec("dumpsys telephony.registry | grep -m1 'mCallState='", 8)?.stdout.orEmpty()
                    callState = when {
                        dump.contains("mCallState=0") -> "idle"
                        dump.contains("mCallState=1") -> "ringing"
                        dump.contains("mCallState=2") -> "offhook"
                        else -> "unknown"
                    }
                }
                JSONObject()
                    .put("ok", true)
                    .put("callState", callState)
                    .put("networkOperatorName", runCatching { tm?.networkOperatorName.orEmpty() }.getOrDefault(""))
                    .put("simOperatorName", runCatching { tm?.simOperatorName.orEmpty() }.getOrDefault(""))
                    .put("simState", runCatching { tm?.simState ?: -1 }.getOrDefault(-1))
            }
            "sim_info" -> {
                val granted = ensurePermissionOrAutoGrant(app, cfg, backend, Manifest.permission.READ_PHONE_STATE, privilegedExec)
                val sims = JSONArray()
                if (granted) {
                    val subMgr = app.getSystemService(SubscriptionManager::class.java)
                    runCatching { subMgr?.activeSubscriptionInfoList.orEmpty() }.getOrDefault(emptyList()).forEach { info ->
                        sims.put(JSONObject()
                            .put("subscriptionId", info.subscriptionId)
                            .put("simSlot", info.simSlotIndex)
                            .put("displayName", info.displayName?.toString().orEmpty())
                            .put("carrierName", info.carrierName?.toString().orEmpty())
                            .put("countryIso", info.countryIso.orEmpty())
                            .put("roaming", info.dataRoaming == SubscriptionManager.DATA_ROAMING_ENABLE))
                    }
                }
                val defaultSmsSub = SubscriptionManager.getDefaultSmsSubscriptionId()
                val defaultDataSub = SubscriptionManager.getDefaultDataSubscriptionId()
                val defaultVoiceSub = SubscriptionManager.getDefaultVoiceSubscriptionId()
                JSONObject()
                    .put("ok", true)
                    .put("count", sims.length())
                    .put("defaultSmsSubId", defaultSmsSub)
                    .put("defaultDataSubId", defaultDataSub)
                    .put("defaultVoiceSubId", defaultVoiceSub)
                    .put("sims", sims)
            }
            "call_log" -> {
                val limit = params.optInt("limit", 30).coerceIn(1, 100)
                val query = params.optString("query").trim()
                val cols = listOf("_id", "number", "name", "type", "date", "duration")
                val rows = readCallLogRows(app, cfg, backend, cols, limit * 3, privilegedExec)
                val out = JSONArray()
                for (row in rows) {
                    if (out.length() >= limit) break
                    val number = row["number"].orEmpty()
                    val name = row["name"].orEmpty()
                    if (query.isNotEmpty() && !number.contains(query, ignoreCase = true) && !name.contains(query, ignoreCase = true)) continue
                    out.put(JSONObject()
                        .put("id", row["_id"].orEmpty())
                        .put("number", number)
                        .put("name", name)
                        .put("type", callTypeLabel(row["type"]?.toIntOrNull() ?: 0))
                        .put("date", row["date"]?.toLongOrNull() ?: 0L)
                        .put("durationSec", row["duration"]?.toLongOrNull() ?: 0L))
                }
                JSONObject().put("ok", true).put("count", out.length()).put("calls", out)
            }
            "dial" -> {
                guard.requireMainScreen()
                val phone = MobileUseLogic.normalizePhoneNumber(params.optString("phone"))
                require(MobileUseLogic.isValidDialablePhone(phone)) { "请提供有效号码 phone" }
                if (hasPriv) {
                    val res = privilegedExec("am start -W --user 0 -a android.intent.action.DIAL -d ${shQuote("tel:$phone")}", 12)
                    if (res != null && res.exitCode == 0) {
                        return JSONObject().put("ok", true).put("operation", "dial").put("method", "${backend.id}_am").put("phone", phone)
                    }
                }
                val intent = Intent(Intent.ACTION_DIAL, Uri.parse("tel:${Uri.encode(phone)}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                withContext(Dispatchers.Main) { guard.requireMainScreen(); app.startActivity(intent) }
                JSONObject().put("ok", true).put("operation", "dial").put("method", "android_intent").put("phone", phone)
            }
            "call" -> {
                val phone = MobileUseSecurityPolicy.validateOutboundRecipient(cfg, params.optString("phone"), "直接拨打电话")
                if (!cfg.bypassBuiltinGuards) rateLimiter.checkAndRecord("phone_call", label = "直接拨打电话")
                if (hasPriv) {
                    val res = privilegedExec("am start -W --user 0 -a android.intent.action.CALL -d ${shQuote("tel:$phone")}", 15)
                    if (res != null && res.exitCode == 0 && !res.stdout.contains("Error:")) {
                        return JSONObject().put("ok", true).put("operation", "call").put("method", "${backend.id}_am").put("phone", phone)
                    }
                }
                val granted = ensurePermissionOrAutoGrant(app, cfg, backend, Manifest.permission.CALL_PHONE, privilegedExec)
                if (!granted) {
                    if (params.optBoolean("dialFallback", true)) {
                        val intent = Intent(Intent.ACTION_DIAL, Uri.parse("tel:${Uri.encode(phone)}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        withContext(Dispatchers.Main) { guard.requireMainScreen(); app.startActivity(intent) }
                        return JSONObject().put("ok", true).put("operation", "call").put("fallback", "dial_ui").put("phone", phone)
                    }
                    throw IllegalStateException("缺少直接拨号权限（CALL_PHONE），请在「设置 → 手机操控」授予")
                }
                val intent = Intent(Intent.ACTION_CALL, Uri.parse("tel:${Uri.encode(phone)}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                withContext(Dispatchers.Main) { guard.checkActive(); app.startActivity(intent) }
                JSONObject().put("ok", true).put("operation", "call").put("method", "android_call").put("phone", phone)
            }
            "answer", "end_call" -> {
                val isAnswer = op == "answer"
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
                    ensurePermissionOrAutoGrant(app, cfg, backend, Manifest.permission.ANSWER_PHONE_CALLS, privilegedExec)
                ) {
                    val telecom = app.getSystemService(TelecomManager::class.java)
                    if (telecom != null) {
                        val ok = runCatching {
                            if (isAnswer) {
                                telecom.acceptRingingCall()
                                true
                            } else {
                                telecom.endCall()
                            }
                        }.getOrDefault(false)
                        if (ok) return JSONObject().put("ok", true).put("operation", op).put("method", "telecom_manager")
                    }
                }
                if (hasPriv) {
                    val code = if (isAnswer) 79 else 6 // KEYCODE_HEADSETHOOK / KEYCODE_ENDCALL
                    val res = privilegedExec("input keyevent $code", 10)
                    if (res != null && res.exitCode == 0) {
                        return JSONObject().put("ok", true).put("operation", op).put("method", "${backend.id}_keyevent")
                    }
                }
                throw IllegalStateException("执行 $op 需要 Root、Shizuku 或授予 ANSWER_PHONE_CALLS 权限")
            }
            else -> throw IllegalArgumentException("不支持的 phone 操作：$op。可选 status / state / sim_info / call_log / dial / call / answer / end_call")
        }
    }

    private suspend fun readCallLogRows(
        app: Application,
        cfg: MobileUseConfig,
        backend: MobileBackendKind,
        cols: List<String>,
        limit: Int,
        privilegedExec: suspend (String, Int) -> RootFsDaemon.ExecOutput?,
    ): List<Map<String, String>> {
        if (ensurePermissionOrAutoGrant(app, cfg, backend, Manifest.permission.READ_CALL_LOG, privilegedExec)) {
            val rows = ArrayList<Map<String, String>>()
            app.contentResolver.query(
                CallLog.Calls.CONTENT_URI,
                cols.toTypedArray(),
                null,
                null,
                "${CallLog.Calls.DATE} DESC",
            )?.use { c ->
                while (c.moveToNext() && rows.size < limit) {
                    val m = LinkedHashMap<String, String>(cols.size)
                    for ((i, col) in cols.withIndex()) m[col] = c.getString(i).orEmpty()
                    rows += m
                }
            }
            return rows
        }
        val hasPriv = backend == MobileBackendKind.ROOT || backend == MobileBackendKind.SHIZUKU
        if (hasPriv) {
            val cmd = "content query --uri content://call_log/calls --projection ${cols.joinToString(":")} --sort ${shQuote("date DESC")} | head -n $limit"
            val res = privilegedExec(cmd, 15)
            if (res != null && res.exitCode == 0) {
                return MobileUseLogic.parseContentQueryRows(res.stdout, cols).take(limit)
            }
        }
        throw IllegalStateException("缺少读取通话记录权限（READ_CALL_LOG），请在「设置 → 手机操控」授予")
    }

    // ==================== 4. 全手机数据（日历 / 相册媒体库 / 下载 / 受保护 ContentProvider） ====================

    suspend fun executeData(
        app: Application,
        cfg: MobileUseConfig,
        backend: MobileBackendKind,
        params: JSONObject,
        guard: MobileOperationGuard,
        privilegedExec: suspend (String, Int) -> RootFsDaemon.ExecOutput?,
    ): JSONObject {
        val op = params.optString("operation", "status").trim().lowercase()
        val hasPriv = backend == MobileBackendKind.ROOT || backend == MobileBackendKind.SHIZUKU
        return when (op) {
            "status" -> JSONObject()
                .put("ok", true)
                .put("allowCalendarAndMedia", cfg.allowCalendarAndMedia)
                .put("allowHostShell", cfg.allowHostShell)
                .put("readCalendarGranted", hasPermission(app, Manifest.permission.READ_CALENDAR))
                .put("writeCalendarGranted", hasPermission(app, Manifest.permission.WRITE_CALENDAR))
                .put("mediaGranted", hasMediaReadPermission(app))
                .put("privilegedFallback", hasPriv)
            "calendar_list" -> readCalendars(app, cfg, backend, privilegedExec)
            "calendar_events" -> readCalendarEvents(app, cfg, backend, params, privilegedExec)
            "calendar_add" -> addCalendarEvent(app, cfg, backend, params, guard, privilegedExec)
            "calendar_delete" -> deleteCalendarEvent(app, cfg, backend, params, privilegedExec)
            "alarms" -> readAlarms(backend, hasPriv, privilegedExec)
            "media_list", "media_search", "downloads" -> queryMediaStore(app, cfg, backend, op, params, privilegedExec)
            "content_query", "content_insert", "content_update", "content_delete" ->
                executeContentProvider(cfg, backend, hasPriv, op, params, privilegedExec)
            else -> throw IllegalArgumentException(
                "不支持的 data 操作：$op。可选 status / calendar_list / calendar_events / calendar_add / calendar_delete / alarms / media_list / media_search / downloads / content_query / content_insert / content_update / content_delete",
            )
        }
    }

    internal fun hasMediaReadPermission(app: Application): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            hasPermission(app, Manifest.permission.READ_MEDIA_IMAGES) ||
                hasPermission(app, Manifest.permission.READ_MEDIA_VIDEO) ||
                hasPermission(app, Manifest.permission.READ_MEDIA_AUDIO) ||
                android.os.Environment.isExternalStorageManager()
        } else {
            hasPermission(app, Manifest.permission.READ_EXTERNAL_STORAGE) ||
                (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && android.os.Environment.isExternalStorageManager())
        }

    private suspend fun readCalendars(
        app: Application,
        cfg: MobileUseConfig,
        backend: MobileBackendKind,
        privilegedExec: suspend (String, Int) -> RootFsDaemon.ExecOutput?,
    ): JSONObject {
        val cols = listOf("_id", "calendar_displayName", "account_name", "visible")
        val rows = if (ensurePermissionOrAutoGrant(app, cfg, backend, Manifest.permission.READ_CALENDAR, privilegedExec)) {
            ArrayList<Map<String, String>>().also { list ->
                app.contentResolver.query(CalendarContract.Calendars.CONTENT_URI, cols.toTypedArray(), null, null, null)?.use { c ->
                    while (c.moveToNext() && list.size < 40) {
                        list += cols.indices.associate { i -> cols[i] to c.getString(i).orEmpty() }
                    }
                }
            }
        } else if (backend == MobileBackendKind.ROOT || backend == MobileBackendKind.SHIZUKU) {
            val res = privilegedExec("content query --uri content://com.android.calendar/calendars --projection ${cols.joinToString(":")}", 12)
            if (res == null || res.exitCode != 0) throw IllegalStateException("读取日历失败：${res?.stdout}")
            MobileUseLogic.parseContentQueryRows(res.stdout, cols)
        } else {
            throw IllegalStateException("缺少读取日历权限（READ_CALENDAR），请在「设置 → 手机操控」授予")
        }
        val arr = JSONArray()
        rows.forEach { r ->
            arr.put(JSONObject()
                .put("id", r["_id"].orEmpty())
                .put("name", r["calendar_displayName"].orEmpty())
                .put("account", r["account_name"].orEmpty())
                .put("visible", r["visible"] != "0"))
        }
        return JSONObject().put("ok", true).put("count", arr.length()).put("calendars", arr)
    }

    private suspend fun readCalendarEvents(
        app: Application,
        cfg: MobileUseConfig,
        backend: MobileBackendKind,
        params: JSONObject,
        privilegedExec: suspend (String, Int) -> RootFsDaemon.ExecOutput?,
    ): JSONObject {
        val limit = params.optInt("limit", 40).coerceIn(1, 100)
        val query = params.optString("query").trim()
        val now = System.currentTimeMillis()
        val fromMs = params.optLong("fromMs", now - 24L * 3600_000L)
        val toMs = params.optLong("toMs", now + 30L * 86400_000L)
        val cols = listOf("_id", "calendar_id", "title", "description", "eventLocation", "dtstart", "dtend", "allDay")
        val rows = if (ensurePermissionOrAutoGrant(app, cfg, backend, Manifest.permission.READ_CALENDAR, privilegedExec)) {
            ArrayList<Map<String, String>>().also { list ->
                app.contentResolver.query(
                    CalendarContract.Events.CONTENT_URI,
                    cols.toTypedArray(),
                    "${CalendarContract.Events.DTSTART} >= ? AND ${CalendarContract.Events.DTSTART} <= ?",
                    arrayOf(fromMs.toString(), toMs.toString()),
                    "${CalendarContract.Events.DTSTART} ASC",
                )?.use { c ->
                    while (c.moveToNext() && list.size < limit * 2) {
                        list += cols.indices.associate { i -> cols[i] to c.getString(i).orEmpty() }
                    }
                }
            }
        } else if (backend == MobileBackendKind.ROOT || backend == MobileBackendKind.SHIZUKU) {
            val res = privilegedExec(
                "content query --uri content://com.android.calendar/events --projection ${cols.joinToString(":")} --where ${shQuote("dtstart>=$fromMs AND dtstart<=$toMs")} --sort ${shQuote("dtstart ASC")} | head -n ${limit * 3}",
                15,
            )
            if (res == null || res.exitCode != 0) throw IllegalStateException("读取日程失败：${res?.stdout}")
            MobileUseLogic.parseContentQueryRows(res.stdout, cols)
        } else {
            throw IllegalStateException("缺少读取日历权限（READ_CALENDAR），请在「设置 → 手机操控」授予")
        }
        val arr = JSONArray()
        for (r in rows) {
            if (arr.length() >= limit) break
            val title = r["title"].orEmpty()
            val desc = r["description"].orEmpty()
            val loc = r["eventLocation"].orEmpty()
            if (query.isNotEmpty() && !title.contains(query, true) && !desc.contains(query, true) && !loc.contains(query, true)) continue
            arr.put(JSONObject()
                .put("id", r["_id"].orEmpty())
                .put("calendarId", r["calendar_id"].orEmpty())
                .put("title", title)
                .put("description", desc.take(400))
                .put("location", loc)
                .put("startMs", r["dtstart"]?.toLongOrNull() ?: 0L)
                .put("endMs", r["dtend"]?.toLongOrNull() ?: 0L)
                .put("allDay", r["allDay"] == "1"))
        }
        return JSONObject().put("ok", true).put("count", arr.length()).put("events", arr)
    }

    private suspend fun addCalendarEvent(
        app: Application,
        cfg: MobileUseConfig,
        backend: MobileBackendKind,
        params: JSONObject,
        guard: MobileOperationGuard,
        privilegedExec: suspend (String, Int) -> RootFsDaemon.ExecOutput?,
    ): JSONObject {
        val title = params.optString("title").trim()
        require(title.isNotEmpty()) { "新建日程必须提供 title" }
        val startMs = params.optLong("startMs", System.currentTimeMillis() + 3600_000L)
        val endMs = params.optLong("endMs", startMs + 3600_000L).coerceAtLeast(startMs + 60_000L)
        val desc = params.optString("description")
        val location = params.optString("location")
        if (ensurePermissionOrAutoGrant(app, cfg, backend, Manifest.permission.WRITE_CALENDAR, privilegedExec)) {
            val calId = params.optLong("calendarId", -1L).takeIf { it > 0L } ?: run {
                var found = 1L
                app.contentResolver.query(CalendarContract.Calendars.CONTENT_URI, arrayOf("_id"), "visible=1", null, null)?.use { c ->
                    if (c.moveToFirst()) found = c.getLong(0)
                }
                found
            }
            val values = ContentValues().apply {
                put(CalendarContract.Events.CALENDAR_ID, calId)
                put(CalendarContract.Events.TITLE, title)
                put(CalendarContract.Events.DESCRIPTION, desc)
                put(CalendarContract.Events.EVENT_LOCATION, location)
                put(CalendarContract.Events.DTSTART, startMs)
                put(CalendarContract.Events.DTEND, endMs)
                put(CalendarContract.Events.EVENT_TIMEZONE, java.util.TimeZone.getDefault().id)
            }
            val uri = app.contentResolver.insert(CalendarContract.Events.CONTENT_URI, values)
                ?: throw IllegalStateException("写入日历事件失败")
            return JSONObject().put("ok", true).put("operation", "calendar_add").put("uri", uri.toString()).put("title", title)
        }
        val intent = Intent(Intent.ACTION_INSERT).apply {
            data = CalendarContract.Events.CONTENT_URI
            putExtra(CalendarContract.Events.TITLE, title)
            putExtra(CalendarContract.Events.DESCRIPTION, desc)
            putExtra(CalendarContract.Events.EVENT_LOCATION, location)
            putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, startMs)
            putExtra(CalendarContract.EXTRA_EVENT_END_TIME, endMs)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        withContext(Dispatchers.Main) { guard.requireMainScreen(); app.startActivity(intent) }
        return JSONObject().put("ok", true).put("operation", "calendar_add").put("fallback", "calendar_ui").put("title", title)
    }

    private suspend fun deleteCalendarEvent(
        app: Application,
        cfg: MobileUseConfig,
        backend: MobileBackendKind,
        params: JSONObject,
        privilegedExec: suspend (String, Int) -> RootFsDaemon.ExecOutput?,
    ): JSONObject {
        val eventId = params.optString("eventId").trim()
        require(eventId.isNotEmpty() && eventId.all(Char::isDigit)) { "calendar_delete 需要提供数字类型的 eventId" }
        if (ensurePermissionOrAutoGrant(app, cfg, backend, Manifest.permission.WRITE_CALENDAR, privilegedExec)) {
            val uri = android.content.ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, eventId.toLong())
            val deleted = app.contentResolver.delete(uri, null, null)
            return JSONObject().put("ok", deleted > 0).put("operation", "calendar_delete").put("eventId", eventId).put("deletedRows", deleted)
        }
        if (backend == MobileBackendKind.ROOT || backend == MobileBackendKind.SHIZUKU) {
            val res = privilegedExec("content delete --uri content://com.android.calendar/events --where ${shQuote("_id=$eventId")}", 12)
            if (res == null || res.exitCode != 0) throw IllegalStateException("删除日程失败：${res?.stdout}")
            return JSONObject().put("ok", true).put("operation", "calendar_delete").put("eventId", eventId).put("method", "${backend.id}_content")
        }
        throw IllegalStateException("删除日程需要 WRITE_CALENDAR 权限、Root 或 Shizuku")
    }

    private suspend fun readAlarms(
        backend: MobileBackendKind,
        hasPriv: Boolean,
        privilegedExec: suspend (String, Int) -> RootFsDaemon.ExecOutput?,
    ): JSONObject {
        if (!hasPriv) throw IllegalStateException("查询系统闹钟调度信息需要 Root 或 Shizuku")
        val res = privilegedExec("dumpsys alarm | grep -iE 'Next alarm|AlarmClockInfo|RTC_WAKEUP.*clock' | head -n 40", 12)
        return JSONObject().put("ok", res?.exitCode == 0).put("backend", backend.id).put("output", res?.stdout?.trim().orEmpty().take(8000))
    }

    private suspend fun queryMediaStore(
        app: Application,
        cfg: MobileUseConfig,
        backend: MobileBackendKind,
        op: String,
        params: JSONObject,
        privilegedExec: suspend (String, Int) -> RootFsDaemon.ExecOutput?,
    ): JSONObject {
        val kind = if (op == "downloads") "downloads" else params.optString("kind", "images").trim().lowercase()
        val limit = params.optInt("limit", 30).coerceIn(1, 100)
        val query = params.optString("query").trim()
        val (uri, uriStr) = when (kind) {
            "images", "photos", "screenshots" -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI to "content://media/external/images/media"
            "video", "videos" -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI to "content://media/external/video/media"
            "audio", "music" -> MediaStore.Audio.Media.EXTERNAL_CONTENT_URI to "content://media/external/audio/media"
            "downloads" -> (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) MediaStore.Downloads.EXTERNAL_CONTENT_URI else MediaStore.Files.getContentUri("external")) to
                "content://media/external/downloads"
            else -> MediaStore.Files.getContentUri("external") to "content://media/external/file"
        }
        val cols = listOf("_id", "_display_name", "_data", "mime_type", "_size", "date_modified")
        val neededPerm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            when (kind) {
                "video", "videos" -> Manifest.permission.READ_MEDIA_VIDEO
                "audio", "music" -> Manifest.permission.READ_MEDIA_AUDIO
                else -> Manifest.permission.READ_MEDIA_IMAGES
            }
        } else Manifest.permission.READ_EXTERNAL_STORAGE
        val hasPerm = hasMediaReadPermission(app) || ensurePermissionOrAutoGrant(app, cfg, backend, neededPerm, privilegedExec)
        val rows = if (hasPerm) {
            ArrayList<Map<String, String>>().also { list ->
                app.contentResolver.query(uri, cols.toTypedArray(), null, null, "date_modified DESC")?.use { c ->
                    while (c.moveToNext() && list.size < limit * 3) {
                        list += cols.indices.associate { i -> cols[i] to c.getString(i).orEmpty() }
                    }
                }
            }
        } else if (backend == MobileBackendKind.ROOT || backend == MobileBackendKind.SHIZUKU) {
            val res = privilegedExec("content query --uri ${shQuote(uriStr)} --projection ${cols.joinToString(":")} --sort ${shQuote("date_modified DESC")} | head -n ${limit * 3}", 15)
            if (res == null || res.exitCode != 0) throw IllegalStateException("查询媒体库失败：${res?.stdout}")
            MobileUseLogic.parseContentQueryRows(res.stdout, cols)
        } else {
            throw IllegalStateException("缺少相册/媒体读取权限。请在「设置 → 手机操控」授予媒体或文件权限")
        }
        val arr = JSONArray()
        for (r in rows) {
            if (arr.length() >= limit) break
            val name = r["_display_name"].orEmpty()
            val path = r["_data"].orEmpty()
            if (kind == "screenshots" && !path.contains("screenshot", true) && !name.contains("screenshot", true)) continue
            if (query.isNotEmpty() && !name.contains(query, true) && !path.contains(query, true)) continue
            arr.put(JSONObject()
                .put("id", r["_id"].orEmpty())
                .put("name", name)
                .put("path", path)
                .put("mimeType", r["mime_type"].orEmpty())
                .put("size", r["_size"]?.toLongOrNull() ?: 0L)
                .put("modifiedSec", r["date_modified"]?.toLongOrNull() ?: 0L))
        }
        return JSONObject().put("ok", true).put("kind", kind).put("count", arr.length()).put("items", arr)
    }

    private suspend fun executeContentProvider(
        cfg: MobileUseConfig,
        backend: MobileBackendKind,
        hasPriv: Boolean,
        op: String,
        params: JSONObject,
        privilegedExec: suspend (String, Int) -> RootFsDaemon.ExecOutput?,
    ): JSONObject {
        if (!hasPriv) throw IllegalStateException("通用 ContentProvider 操作需要 Root 或 Shizuku 驱动")
        val uri = validateContentUri(params.optString("uri"), cfg.blockedPackages, bypassBuiltinGuards = cfg.bypassBuiltinGuards)
        val sub = op.removePrefix("content_")
        val sb = StringBuilder("content ").append(sub).append(" --uri ").append(shQuote(uri))
        val proj = params.optString("projection").trim()
        if (proj.isNotEmpty()) {
            val cols = proj.split(':').map(String::trim).filter(String::isNotEmpty)
            require(cols.isNotEmpty() && cols.all { SAFE_COL_RE.matches(it) }) { "非法 projection 字段名：$proj" }
            sb.append(" --projection ").append(shQuote(cols.joinToString(":")))
        }
        val where = params.optString("where").trim()
        if (where.isNotEmpty()) sb.append(" --where ").append(shQuote(where))
        val sort = params.optString("sort").trim()
        if (sort.isNotEmpty()) sb.append(" --sort ").append(shQuote(sort))
        val binds = params.optJSONObject("values")
        if (binds != null && sub in setOf("insert", "update")) {
            binds.keys().forEach { k ->
                require(SAFE_COL_RE.matches(k)) { "非法字段名：$k" }
                val v = binds.opt(k)
                val typed = when (v) {
                    is Boolean -> "$k:b:$v"
                    is Int -> "$k:i:$v"
                    is Long -> "$k:l:$v"
                    is Double, is Float -> "$k:d:$v"
                    else -> "$k:s:${v?.toString().orEmpty()}"
                }
                sb.append(" --bind ").append(shQuote(typed))
            }
        }
        val limit = params.optInt("limit", 120).coerceIn(1, 500)
        val fullCmd = if (sub == "query") "$sb | head -n $limit" else sb.toString()
        val res = privilegedExec(fullCmd, 20) ?: throw IllegalStateException("特权执行器未就绪")
        if (res.exitCode != 0) throw IllegalStateException("content $sub 失败：${res.stdout.take(400)}")
        val out = res.stdout.take(36_000)
        return JSONObject()
            .put("ok", true)
            .put("backend", backend.id)
            .put("operation", op)
            .put("uri", uri)
            .put("output", out)
    }
}
