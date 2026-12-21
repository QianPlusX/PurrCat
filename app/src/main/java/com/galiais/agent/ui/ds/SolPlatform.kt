package com.galiais.agent.ui.ds

import android.content.ClipData
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.toClipEntry
import com.galiais.sol.SolClipboard
import com.galiais.sol.SolHaptic
import com.galiais.sol.SolPlatform

/** Supply once per window. No adapter is allowed to turn an unavailable write into success. */
interface SolPlatformAdapter {
    val platform: SolPlatform
    val clipboard: SolClipboard
    fun safePadding(requested: PaddingValues, scrollable: Boolean): PaddingValues = requested
    fun haptic(effect: SolHaptic) {}
    fun sound(cue: SolSoundCue) {}
    fun shader(source: String): SolAgslHandle? = null
}

/** A null adapter selects Android's per-window services, including the user's ringer policy. */
val LocalSolPlatform = staticCompositionLocalOf<SolPlatformAdapter?> { null }

@Composable
fun rememberSolClipboard(): SolClipboard {
    LocalSolPlatform.current?.let { return it.clipboard }
    val clipboard = LocalClipboard.current
    return remember(clipboard) {
        SolClipboard { label, text ->
            clipboard.setClipEntry(ClipData.newPlainText(label, text).toClipEntry())
        }
    }
}
