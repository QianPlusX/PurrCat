package com.galiais.agent.island

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.SoundPool
import android.os.SystemClock
import com.galiais.agent.R

/**
 * 审批与异步提问轻提示音播放器（对标 ChatGPT `elicitation_approval` 与 Claude `tool_approval_needed`）：
 * - 使用低延迟 `SoundPool` 预载短谐波提示音（<20 KB），极低音量且不抢占媒体播放焦点；
 * - 严格尊重系统响铃模式（静音/震动时绝不发声）与 1.2 秒防抖，避免并发请求连响。
 */
internal class ApprovalCuePlayer(context: Context) {
    private val appContext = context.applicationContext
    private val lock = Any()
    private var pool: SoundPool? = null
    private var approvalSoundId: Int = 0
    private var questionSoundId: Int = 0
    private var approvalLoaded: Boolean = false
    private var questionLoaded: Boolean = false
    private var pendingKind: CueKind? = null
    private var lastPlayedAtMs: Long = 0L

    enum class CueKind { APPROVAL, QUESTION }

    private fun ensurePoolLocked(): SoundPool? {
        pool?.let { return it }
        return runCatching {
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
            val sp = SoundPool.Builder()
                .setMaxStreams(1)
                .setAudioAttributes(attrs)
                .build()
            sp.setOnLoadCompleteListener { loadedPool, sampleId, status ->
                if (status != 0) return@setOnLoadCompleteListener
                synchronized(lock) {
                    if (sampleId == approvalSoundId) approvalLoaded = true
                    if (sampleId == questionSoundId) questionLoaded = true
                    val queued = pendingKind
                    if (queued != null && canPlayNow(queued)) {
                        pendingKind = null
                        playLoadedLocked(loadedPool, queued)
                    }
                }
            }
            approvalSoundId = sp.load(appContext, R.raw.galiais_approval_chime, 1)
            questionSoundId = sp.load(appContext, R.raw.galiais_question_chime, 1)
            pool = sp
            sp
        }.getOrNull()
    }

    private fun canPlayNow(kind: CueKind): Boolean = when (kind) {
        CueKind.APPROVAL -> approvalLoaded && approvalSoundId != 0
        CueKind.QUESTION -> questionLoaded && questionSoundId != 0
    }

    private fun playLoadedLocked(sp: SoundPool, kind: CueKind) {
        val sid = if (kind == CueKind.APPROVAL) approvalSoundId else questionSoundId
        if (sid == 0) return
        lastPlayedAtMs = SystemClock.uptimeMillis()
        runCatching { sp.play(sid, 0.55f, 0.55f, 1, 0, 1.0f) }
    }

    fun play(kind: CueKind) {
        val am = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        if (am != null && am.ringerMode != AudioManager.RINGER_MODE_NORMAL) return
        synchronized(lock) {
            val now = SystemClock.uptimeMillis()
            if (now - lastPlayedAtMs < 1200L) return
            val sp = ensurePoolLocked() ?: return
            if (canPlayNow(kind)) {
                playLoadedLocked(sp, kind)
            } else {
                pendingKind = kind
            }
        }
    }
}
