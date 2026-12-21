package com.galiais.agent.engine.mobile

import kotlinx.coroutines.CancellationException

/** Never forward editor contents. The mutation check also needs focus from the very same window snapshot. */
internal object MainDisplayIme {
    private const val METHOD =
        "dumpsys input_method | grep -oE 'm(InputShown|ImeWindowVis|ShowRequested|CurTokenDisplayId)=[[:alnum:]-]+'; "
    private const val WINDOWS = "dumpsys window displays | grep -oE 'Display: mDisplayId=[0-9]+|" +
        "type=ime .*visible=(true|false)|mImeShowing=(true|false)|showImePostLayout scheduled"
    const val PROBE = METHOD + WINDOWS + "'"
    const val PROBE_WITH_FOCUS = METHOD + WINDOWS + "|mCurrentFocus=.*|mFocusedApp=.*'"

    private val inputShown = Regex("""\bmInputShown=(true|false)\b""", RegexOption.IGNORE_CASE)
    private val showRequested = Regex("""\bmShowRequested=true\b""", RegexOption.IGNORE_CASE)
    private val windowVis = Regex("""\bmImeWindowVis=(0x[0-9a-f]+|[0-9]+)\b""", RegexOption.IGNORE_CASE)
    private val tokenDisplay = Regex("""\bmCurTokenDisplayId=(-?\d+)\b""")
    private val display = Regex("""^\s*Display: mDisplayId=(\d+)\b""")
    private val imeSource = Regex("""\btype=ime\b.*?\bvisible=(true|false)\b|\bmImeShowing=(true|false)\b""")

    // Android can clear mInputShown before the IME window has gone, or set it before the first frame.
    // mIsInputViewShown describes the IME's own view and can remain true even when the window is hidden.
    fun inputMethodVisible(snapshot: String): Boolean? {
        var hidden = false
        if (showRequested.containsMatchIn(snapshot)) return true
        for (match in inputShown.findAll(snapshot)) {
            if (match.groupValues[1].equals("true", ignoreCase = true)) return true
            hidden = true
        }
        for (match in windowVis.findAll(snapshot)) {
            val raw = match.groupValues[1]
            val flags = (if (raw.startsWith("0x", true)) raw.drop(2).toIntOrNull(16) else raw.toIntOrNull())
                ?: continue
            if (flags and 2 != 0) return true
            hidden = true
        }
        return if (hidden) false else null
    }

    /** A missing or unreadable sample never authorizes input. A positive signal always wins. */
    fun visible(snapshot: String): Boolean? {
        var onMain = false
        var hidden = false
        for (line in snapshot.lineSequence()) {
            val header = display.find(line)
            if (header != null) {
                onMain = header.groupValues[1] == "0"
                continue
            }
            if (!onMain) continue
            if (line.contains("showImePostLayout scheduled")) return true
            val source = imeSource.find(line) ?: continue
            if (source.value.endsWith("=true")) return true
            hidden = true
        }
        // A token belonging to another display cannot establish that the main IME is hidden.
        val method = inputMethodVisible(snapshot)
        if (method == true) return true
        if (hidden || (method == false && tokenDisplay.findAll(snapshot).all { it.groupValues[1] == "0" })) return false
        return null
    }

    suspend fun read(
        accessibilityVisible: suspend () -> Boolean = { false },
        snapshot: suspend () -> String?,
    ): Boolean? {
        try {
            if (accessibilityVisible()) return true
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            // A disconnected service cannot rule out an IME. Check the window manager directly.
        }
        return try {
            snapshot()?.let(::visible)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            null
        }
    }
}
