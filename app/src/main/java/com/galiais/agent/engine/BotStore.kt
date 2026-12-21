package com.galiais.agent.engine

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.TimeZone

internal interface BotStore {
    suspend fun load(env: String): BotSpace
    suspend fun save(before: BotSpace, after: BotSpace)
}

private fun JSONObject.route(): RoleRouteConfig {
    val value = getJSONObject("route")
    return RoleRouteConfig.fromJson(value, value.getString("engineId"))
}

private fun JSONObject.ids(key: String): List<String> {
    val a = optJSONArray(key) ?: return emptyList()
    return List(a.length()) { a.getString(it) }
}

private fun <T : Enum<T>> enumOr(value: String?, fallback: T, values: List<T>): T =
    values.firstOrNull { it.name == value } ?: fallback

internal object BotCodec {
    private fun encodePolicy(p: BotProfilePolicy) = jsonOf(
        "ctx" to p.contextStrategy.name,
        "style" to p.outputStyle.name,
        "maxCost" to p.maxCostMicros,
        "timeout" to p.timeoutSec,
    )

    private fun decodePolicy(o: JSONObject?): BotProfilePolicy {
        if (o == null) return BotProfilePolicy()
        return BotProfilePolicy(
            contextStrategy = enumOr(o.str("ctx"), BotContextStrategy.PERSISTENT_THREAD, BotContextStrategy.entries),
            outputStyle = enumOr(o.str("style"), BotOutputStyle.FREE, BotOutputStyle.entries),
            maxCostMicros = if (o.isNull("maxCost") || !o.has("maxCost")) null else o.optLong("maxCost"),
            timeoutSec = o.optInt("timeout", 0),
        )
    }

    private fun encodeBoardItem(b: BotBoardItem) = jsonOf(
        "id" to b.id, "kind" to b.kind.name, "title" to b.title, "content" to b.content,
        "round" to b.sourceRoundId, "bot" to b.sourceBotId, "commit" to b.baseCommit,
        "pinned" to b.pinned, "resolved" to b.resolved, "at" to b.updatedAt,
    )

    private fun decodeBoardItem(o: JSONObject) = BotBoardItem(
        id = o.getString("id"),
        kind = enumOr(o.str("kind"), BotBoardKind.FACT, BotBoardKind.entries),
        title = o.getString("title"),
        content = o.getString("content"),
        sourceRoundId = o.str("round"),
        sourceBotId = o.str("bot"),
        baseCommit = o.str("commit"),
        pinned = o.optBoolean("pinned", false),
        resolved = o.optBoolean("resolved", false),
        updatedAt = o.optLong("at", 0L),
    )

    private fun encodeThread(t: BotThreadBinding) = jsonOf(
        "engine" to t.engineId, "session" to t.sessionId, "cwd" to t.cwd,
        "workspace" to t.workspace.name, "approval" to t.approval.name,
        "provider" to t.providerId, "model" to t.model, "seq" to t.lastSyncedSeq, "at" to t.updatedAt,
    )

    private fun decodeThread(o: JSONObject) = BotThreadBinding(
        engineId = o.getString("engine"),
        sessionId = o.getString("session"),
        cwd = o.getString("cwd"),
        providerId = o.optString("provider", ""),
        model = o.str("model"),
        lastSyncedSeq = o.optInt("seq", 0),
        workspace = enumOr(o.str("workspace"), BotWorkspacePolicy.READ_ONLY, BotWorkspacePolicy.entries),
        approval = enumOr(o.str("approval"), BotApproval.DEFAULT, BotApproval.entries),
        updatedAt = o.optLong("at", 0L),
    )

    private fun encodeAttachment(a: BotAttachment) = jsonOf("kind" to a.kind, "path" to a.path, "label" to a.label)

    private fun decodeAttachment(o: JSONObject) = BotAttachment(
        kind = o.optString("kind", "file"),
        path = o.getString("path"),
        label = o.optString("label", ""),
    )

    private fun encodeWorktree(w: BotWorktreeState) = jsonOf(
        "repoRoot" to w.repoRoot, "worktreePath" to w.worktreePath, "targetCwd" to w.targetCwd,
        "branch" to w.branch, "baseBranch" to w.baseBranch, "baseCommit" to w.baseCommit,
        "previewId" to w.previewId, "diff" to w.diffText, "files" to JSONArray(w.filesChanged),
        "added" to w.addedLines, "removed" to w.removedLines, "warning" to w.warning,
        "verification" to w.verification?.toJson(), "delivered" to w.deliveredCommit, "discarded" to w.discarded,
    )

    private fun decodeWorktree(o: JSONObject?): BotWorktreeState? {
        if (o == null) return null
        val root = o.str("repoRoot") ?: return null
        return BotWorktreeState(
            repoRoot = root,
            worktreePath = o.optString("worktreePath"),
            targetCwd = o.optString("targetCwd"),
            branch = o.optString("branch"),
            baseBranch = o.optString("baseBranch"),
            baseCommit = o.optString("baseCommit"),
            previewId = o.str("previewId"),
            diffText = o.optString("diff"),
            filesChanged = o.ids("files"),
            addedLines = o.optInt("added", 0),
            removedLines = o.optInt("removed", 0),
            warning = o.str("warning"),
            verification = o.obj("verification")?.let { TicketVerification.fromJson(it) },
            deliveredCommit = o.str("delivered"),
            discarded = o.optBoolean("discarded", false),
        )
    }

    private fun encodeTrace(t: BotStepTrace) = jsonOf(
        "read" to t.filesRead, "cmd" to t.commandsRun, "edit" to t.filesEdited,
        "add" to t.addedLines, "del" to t.removedLines, "dur" to t.durationMs,
        "cost" to t.costMicros, "req" to t.requests, "est" to t.estimated,
        "cmds" to JSONArray(t.commandHighlights), "paths" to JSONArray(t.editedPaths),
    )

    private fun decodeTrace(o: JSONObject?): BotStepTrace? {
        if (o == null) return null
        return BotStepTrace(
            filesRead = o.optInt("read", 0),
            commandsRun = o.optInt("cmd", 0),
            filesEdited = o.optInt("edit", 0),
            addedLines = o.optInt("add", 0),
            removedLines = o.optInt("del", 0),
            durationMs = o.optLong("dur", 0L),
            costMicros = if (o.isNull("cost") || !o.has("cost")) null else o.optLong("cost"),
            requests = o.optInt("req", 0),
            estimated = o.optBoolean("est", false),
            commandHighlights = o.ids("cmds"),
            editedPaths = o.ids("paths"),
        )
    }

    fun encode(value: Any): String = when (value) {
        is BotProfile -> jsonOf(
            "id" to value.id, "name" to value.name, "route" to value.route.toJson(),
            "instructions" to value.instructions, "private" to value.privateMemory, "avatar" to value.avatar.code,
            "policy" to encodePolicy(value.policy),
            "projMem" to JSONObject().apply { value.projectMemories.forEach { (k, v) -> put(k, v) } },
        )
        is BotRoom -> jsonOf(
            "id" to value.id, "title" to value.title, "cwd" to value.cwd, "members" to JSONArray(value.members),
            "notes" to value.notes, "mode" to value.mode.name, "edit" to value.canEdit,
            "policy" to value.effectivePolicy.name, "ctx" to value.contextStrategy.name,
            "board" to JSONArray(value.board.map(::encodeBoardItem)),
            "approvals" to JSONObject().apply { value.memberApprovals.forEach { (k, v) -> put(k, v.name) } },
            "threads" to JSONObject().apply { value.memberThreads.forEach { (k, v) -> put(k, encodeThread(v)) } },
            "joinSeq" to JSONObject().apply { value.memberJoinSeq.forEach { (k, v) -> put(k, v) } },
            "resetSeq" to value.topicResetSeq,
            "archived" to value.archived,
        )
        is BotRoutine -> jsonOf(
            "id" to value.id, "room" to value.room, "prompt" to value.prompt,
            "mode" to value.mode.name, "targets" to JSONArray(value.targets), "minutes" to value.minutes,
            "repeat" to value.repeat, "due" to value.due, "binding" to value.binding, "notice" to value.notice,
            "trigger" to value.triggerKind.name, "hour" to value.dailyHour, "minute" to value.dailyMinute,
            "tz" to value.timeZone, "charging" to value.charging, "unmetered" to value.unmetered,
            "skipUnchanged" to value.skipIfUnchanged, "lastCommit" to value.lastCommit,
            "maxCost" to value.maxDailyMicros,
        )
        is BotRound -> jsonOf(
            "id" to value.id, "room" to value.room, "prompt" to value.prompt,
            "mode" to value.mode.name, "created" to value.created, "quote" to value.quote, "routine" to value.routine,
            "seq" to value.seq, "policy" to value.workspacePolicy.name,
            "attachments" to JSONArray(value.attachments.map(::encodeAttachment)),
            "worktree" to value.worktree?.let(::encodeWorktree),
            "steps" to JSONArray(value.steps.map {
                jsonOf(
                    "bot" to it.bot, "name" to it.name, "route" to it.route.toJson(),
                    "phase" to it.phase.name, "session" to it.session, "text" to it.text,
                    "pass" to it.pass, "worktree" to it.worktree?.let(::encodeWorktree),
                    "trace" to it.trace?.let(::encodeTrace), "approval" to it.approval.name,
                )
            }),
        )
        else -> error("未知的 Bot 记录")
    }.toString()

    fun profile(o: JSONObject): BotProfile {
        val projObj = o.optJSONObject("projMem")
        val projMap = buildMap {
            if (projObj != null) {
                val keys = projObj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    put(k, projObj.optString(k))
                }
            }
        }
        return BotProfile(
            id = o.getString("id"),
            name = o.getString("name"),
            route = o.route(),
            instructions = o.optString("instructions"),
            privateMemory = o.optString("private"),
            avatar = BotAvatar(o.opt("avatar") as? Int ?: -1),
            policy = decodePolicy(o.optJSONObject("policy")),
            projectMemories = projMap,
        )
    }

    fun room(o: JSONObject): BotRoom {
        val edit = o.optBoolean("edit", false)
        val policy = enumOr(
            o.str("policy"),
            if (edit && !o.has("policy")) BotWorkspacePolicy.DIRECT_WORKSPACE else BotWorkspacePolicy.READ_ONLY,
            BotWorkspacePolicy.entries,
        )
        val boardArr = o.optJSONArray("board")
        val board = if (boardArr == null) emptyList() else List(boardArr.length()) { decodeBoardItem(boardArr.getJSONObject(it)) }
        val threadsObj = o.optJSONObject("threads")
        val threads = buildMap {
            if (threadsObj != null) {
                val keys = threadsObj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    threadsObj.optJSONObject(k)?.let { put(k, decodeThread(it)) }
                }
            }
        }
        val joinObj = o.optJSONObject("joinSeq")
        val joinMap = buildMap {
            if (joinObj != null) {
                val keys = joinObj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    put(k, joinObj.optInt(k, 0))
                }
            }
        }
        return BotRoom(
            id = o.getString("id"),
            title = o.getString("title"),
            cwd = o.getString("cwd"),
            members = o.ids("members"),
            notes = o.optString("notes"),
            mode = enumOr(o.str("mode"), BotMode.PARALLEL, BotMode.entries),
            allowEdits = policy != BotWorkspacePolicy.READ_ONLY,
            workspacePolicy = policy,
            contextStrategy = enumOr(o.str("ctx"), BotContextStrategy.PERSISTENT_THREAD, BotContextStrategy.entries),
            board = board,
            memberThreads = threads,
            memberApprovals = buildMap {
                val permissions = o.optJSONObject("approvals") ?: return@buildMap
                for (id in o.ids("members")) {
                    val parsed = enumOr(permissions.str(id), BotApproval.DEFAULT, BotApproval.entries)
                    if (parsed != BotApproval.DEFAULT && (policy != BotWorkspacePolicy.READ_ONLY ||
                            parsed !in setOf(BotApproval.FULL_ACCESS, BotApproval.ACCEPT_EDITS, BotApproval.READ_ONLY))) put(id, parsed)
                }
            },
            memberJoinSeq = joinMap,
            topicResetSeq = o.optInt("resetSeq", 0),
            archived = o.optBoolean("archived", false),
        )
    }

    fun routine(o: JSONObject) = BotRoutine(
        id = o.getString("id"),
        room = o.getString("room"),
        prompt = o.getString("prompt"),
        mode = enumOr(o.str("mode"), BotMode.PARALLEL, BotMode.entries),
        targets = o.ids("targets"),
        minutes = o.optLong("minutes", 60L),
        repeat = o.optBoolean("repeat", false),
        due = if (o.isNull("due") || !o.has("due")) null else o.getLong("due"),
        binding = o.optString("binding"),
        notice = o.optString("notice"),
        triggerKind = enumOr(o.str("trigger"), BotTriggerKind.INTERVAL, BotTriggerKind.entries),
        dailyHour = o.optInt("hour", 9),
        dailyMinute = o.optInt("minute", 0),
        timeZone = o.str("tz") ?: TimeZone.getDefault().id,
        charging = o.optBoolean("charging", false),
        unmetered = o.optBoolean("unmetered", false),
        skipIfUnchanged = o.optBoolean("skipUnchanged", false),
        lastCommit = o.optString("lastCommit"),
        maxDailyMicros = if (o.isNull("maxCost") || !o.has("maxCost")) null else o.optLong("maxCost"),
    )

    fun round(o: JSONObject): BotRound {
        val steps = o.getJSONArray("steps")
        val attArr = o.optJSONArray("attachments")
        val attachments = if (attArr == null) emptyList() else List(attArr.length()) { decodeAttachment(attArr.getJSONObject(it)) }
        return BotRound(
            id = o.getString("id"),
            room = o.getString("room"),
            prompt = o.getString("prompt"),
            mode = enumOr(o.str("mode"), BotMode.PARALLEL, BotMode.entries),
            steps = List(steps.length()) { i ->
                val s = steps.getJSONObject(i)
                BotStep(
                    bot = s.getString("bot"),
                    name = s.getString("name"),
                    route = s.route(),
                    phase = enumOr(s.str("phase"), BotPhase.QUEUED, BotPhase.entries),
                    session = s.str("session"),
                    text = s.optString("text"),
                    pass = s.optInt("pass", 1),
                    worktree = decodeWorktree(s.optJSONObject("worktree")),
                    trace = decodeTrace(s.optJSONObject("trace")),
                    approval = enumOr(s.str("approval"), BotApproval.DEFAULT, BotApproval.entries),
                )
            },
            created = o.getLong("created"),
            quote = o.optString("quote"),
            routine = o.str("routine"),
            seq = o.optInt("seq", 0),
            workspacePolicy = enumOr(o.str("policy"), BotWorkspacePolicy.READ_ONLY, BotWorkspacePolicy.entries),
            attachments = attachments,
            worktree = decodeWorktree(o.optJSONObject("worktree")),
        )
    }
}

/**
 * SQLite v2 Bot 存储：
 * - 独立分表保存 profiles / rooms / rounds / routines / known_sessions，按房间与序数建索引；
 * - 保留 legacy `records` 兼容表，支持 v1->v2 事务无损迁移与旧测试直接注入迁移样本。
 */
internal class BotDatabase(context: Context) : SQLiteOpenHelper(context, "bot-rooms.db", null, 2), BotStore {
    private fun createV2Tables(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS records(env TEXT, kind TEXT, id TEXT, body TEXT NOT NULL, PRIMARY KEY(env,kind,id))")
        db.execSQL("CREATE TABLE IF NOT EXISTS bot_profiles(env TEXT NOT NULL, id TEXT NOT NULL, body TEXT NOT NULL, PRIMARY KEY(env,id))")
        db.execSQL("CREATE TABLE IF NOT EXISTS bot_rooms(env TEXT NOT NULL, id TEXT NOT NULL, body TEXT NOT NULL, PRIMARY KEY(env,id))")
        db.execSQL("CREATE TABLE IF NOT EXISTS bot_rounds(env TEXT NOT NULL, id TEXT NOT NULL, room_id TEXT NOT NULL, seq INTEGER NOT NULL, created_at INTEGER NOT NULL, body TEXT NOT NULL, PRIMARY KEY(env,id))")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_bot_rounds_room ON bot_rounds(env, room_id, seq, created_at)")
        db.execSQL("CREATE TABLE IF NOT EXISTS bot_routines(env TEXT NOT NULL, id TEXT NOT NULL, room_id TEXT NOT NULL, body TEXT NOT NULL, PRIMARY KEY(env,id))")
        db.execSQL("CREATE TABLE IF NOT EXISTS bot_known_sessions(env TEXT NOT NULL, engine TEXT NOT NULL, session_id TEXT NOT NULL, PRIMARY KEY(env,engine,session_id))")
    }

    override fun onCreate(db: SQLiteDatabase) = createV2Tables(db)

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion == 1 && newVersion == 2) {
            createV2Tables(db)
            db.rawQuery("SELECT env, kind, id, body FROM records ORDER BY rowid", null).use { c ->
                while (c.moveToNext()) {
                    val env = c.getString(0)
                    val kind = c.getString(1)
                    val id = c.getString(2)
                    val body = c.getString(3)
                    when (kind) {
                        "bot" -> db.execSQL("INSERT OR REPLACE INTO bot_profiles(env,id,body) VALUES(?,?,?)", arrayOf(env, id, body))
                        "room" -> db.execSQL("INSERT OR REPLACE INTO bot_rooms(env,id,body) VALUES(?,?,?)", arrayOf(env, id, body))
                        "routine" -> {
                            val roomId = runCatching { JSONObject(body).optString("room") }.getOrDefault("")
                            db.execSQL("INSERT OR REPLACE INTO bot_routines(env,id,room_id,body) VALUES(?,?,?,?)", arrayOf(env, id, roomId, body))
                        }
                        "round" -> {
                            val obj = runCatching { JSONObject(body) }.getOrNull()
                            val roomId = obj?.optString("room").orEmpty()
                            val seq = obj?.optInt("seq", 0) ?: 0
                            val created = obj?.optLong("created", 0L) ?: 0L
                            db.execSQL("INSERT OR REPLACE INTO bot_rounds(env,id,room_id,seq,created_at,body) VALUES(?,?,?,?,?,?)",
                                arrayOf(env, id, roomId, seq, created, body))
                        }
                    }
                }
            }
            db.delete("records", null, null)
        } else {
            error("未知的 Bot 数据版本：$oldVersion -> $newVersion")
        }
    }

    override fun onDowngrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        for (table in listOf("records", "bot_profiles", "bot_rooms", "bot_rounds", "bot_routines", "bot_known_sessions")) {
            db.execSQL("DROP TABLE IF EXISTS $table")
        }
        createV2Tables(db)
    }

    override suspend fun load(env: String): BotSpace = withContext(Dispatchers.IO) {
        val db = readableDatabase
        fun <T> readTable(table: String, decode: (JSONObject) -> T): List<T> = db.rawQuery(
            "SELECT body FROM $table WHERE env=? ORDER BY rowid", arrayOf(env),
        ).use { rows -> buildList { while (rows.moveToNext()) add(decode(JSONObject(rows.getString(0)))) } }

        fun <T> readLegacy(kind: String, decode: (JSONObject) -> T): List<T> = db.rawQuery(
            "SELECT body FROM records WHERE env=? AND kind=? ORDER BY rowid", arrayOf(env, kind),
        ).use { rows -> buildList { while (rows.moveToNext()) add(decode(JSONObject(rows.getString(0)))) } }

        fun <T> mergeById(primary: List<T>, legacy: List<T>, id: (T) -> String): List<T> {
            if (legacy.isEmpty()) return primary
            val seen = primary.map(id).toSet()
            return primary + legacy.filter { id(it) !in seen }
        }

        val profiles = mergeById(readTable("bot_profiles", BotCodec::profile), readLegacy("bot", BotCodec::profile), BotProfile::id)
        val rooms = mergeById(readTable("bot_rooms", BotCodec::room), readLegacy("room", BotCodec::room), BotRoom::id)
        val rounds = mergeById(readTable("bot_rounds", BotCodec::round), readLegacy("round", BotCodec::round), BotRound::id)
        val routines = mergeById(readTable("bot_routines", BotCodec::routine), readLegacy("routine", BotCodec::routine), BotRoutine::id)
        val known = db.rawQuery("SELECT engine, session_id FROM bot_known_sessions WHERE env=?", arrayOf(env)).use { rows ->
            buildSet {
                while (rows.moveToNext()) {
                    add(ConversationKey(EngineKind.of(rows.getString(0)), rows.getString(1)))
                }
            }
        }
        BotSpace(env, profiles, rooms, rounds, routines, known)
    }

    override suspend fun save(before: BotSpace, after: BotSpace) = withContext(Dispatchers.IO) {
        require(before.env == after.env)
        val db = writableDatabase
        fun upsert(table: String, id: String, values: ContentValues, existed: Boolean) {
            if (!existed || db.update(table, values, "env=? AND id=?", arrayOf(after.env, id)) == 0) {
                values.put("env", after.env)
                values.put("id", id)
                db.insertOrThrow(table, null, values)
            }
        }
        db.beginTransaction()
        try {
            val hasLegacy = db.rawQuery("SELECT 1 FROM records WHERE env=? LIMIT 1", arrayOf(after.env)).use { it.moveToFirst() }
            fun <T : Any> diffSimple(table: String, old: List<T>, new: List<T>, id: (T) -> String) {
                if (old === new && !hasLegacy) return
                val removed = old.associateBy(id).toMutableMap()
                for (item in new) {
                    val key = id(item)
                    val prior = removed.remove(key)
                    if (item == prior && !hasLegacy) continue
                    val cv = ContentValues().apply { put("body", BotCodec.encode(item)) }
                    upsert(table, key, cv, prior != null)
                }
                for (key in removed.keys) db.delete(table, "env=? AND id=?", arrayOf(after.env, key))
            }
            diffSimple("bot_profiles", before.profiles, after.profiles, BotProfile::id)
            diffSimple("bot_rooms", before.rooms, after.rooms, BotRoom::id)
            if (before.rounds !== after.rounds || hasLegacy) {
                val removed = before.rounds.associateBy(BotRound::id).toMutableMap()
                for (item in after.rounds) {
                    val prior = removed.remove(item.id)
                    if (item == prior && !hasLegacy) continue
                    val cv = ContentValues().apply {
                        put("room_id", item.room)
                        put("seq", item.seq)
                        put("created_at", item.created)
                        put("body", BotCodec.encode(item))
                    }
                    upsert("bot_rounds", item.id, cv, prior != null)
                }
                for (key in removed.keys) db.delete("bot_rounds", "env=? AND id=?", arrayOf(after.env, key))
            }
            if (before.routines !== after.routines || hasLegacy) {
                val removed = before.routines.associateBy(BotRoutine::id).toMutableMap()
                for (item in after.routines) {
                    val prior = removed.remove(item.id)
                    if (item == prior && !hasLegacy) continue
                    val cv = ContentValues().apply {
                        put("room_id", item.room)
                        put("body", BotCodec.encode(item))
                    }
                    upsert("bot_routines", item.id, cv, prior != null)
                }
                for (key in removed.keys) db.delete("bot_routines", "env=? AND id=?", arrayOf(after.env, key))
            }
            if (before.knownSessions != after.knownSessions) {
                for (key in after.knownSessions - before.knownSessions) {
                    db.execSQL("INSERT OR IGNORE INTO bot_known_sessions(env,engine,session_id) VALUES(?,?,?)",
                        arrayOf(after.env, key.engine.id, key.id))
                }
                for (key in before.knownSessions - after.knownSessions) {
                    db.delete("bot_known_sessions", "env=? AND engine=? AND session_id=?",
                        arrayOf(after.env, key.engine.id, key.id))
                }
            }
            if (hasLegacy) db.delete("records", "env=?", arrayOf(after.env))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }
}
