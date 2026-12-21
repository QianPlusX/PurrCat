package com.galiais.agent.ui.ds

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import com.galiais.agent.ui.GaliaisIcons
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private enum class CopyStatus { Idle, Copying, Copied, Failed }

/** The caller owns the clipboard and payload. A completed write is the only success signal. */
@Composable
fun SolCopyAction(
    label: String,
    modifier: Modifier = Modifier,
    targetKey: Any = label,
    onCopy: suspend () -> Unit,
) = androidx.compose.runtime.key(remember(label, targetKey) { Any() }) {
    var status by remember { mutableStateOf(CopyStatus.Idle) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(status) {
        if (status == CopyStatus.Copied) {
            delay(SolFeedbackSpec.CopyConfirmationMs)
            status = CopyStatus.Idle
        }
    }
    SolButton(
        text = when (status) {
            CopyStatus.Idle -> label
            CopyStatus.Copying -> "正在复制"
            CopyStatus.Copied -> "已复制"
            CopyStatus.Failed -> "复制失败，重试"
        },
        onClick = {
            if (status != CopyStatus.Copying) {
                status = CopyStatus.Copying
                scope.launch {
                    status = try {
                        onCopy()
                        CopyStatus.Copied
                    } catch (cancelled: CancellationException) {
                        status = CopyStatus.Idle
                        throw cancelled
                    } catch (_: Exception) {
                        CopyStatus.Failed
                    }
                }
            }
        },
        modifier = modifier.semantics { liveRegion = LiveRegionMode.Polite },
        variant = SolButtonVariant.Tonal,
        tone = when (status) {
            CopyStatus.Copied -> SolTone.Success
            CopyStatus.Failed -> SolTone.Danger
            else -> SolTone.Neutral
        },
        leadingIcon = if (status == CopyStatus.Copied) GaliaisIcons.Check else GaliaisIcons.Copy,
        size = SolSize.Xs,
        loading = status == CopyStatus.Copying,
        hapticFeedback = false,
    )
}
