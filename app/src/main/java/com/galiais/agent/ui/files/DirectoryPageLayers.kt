package com.galiais.agent.ui.files

import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.galiais.agent.ui.BackPreview
import com.galiais.agent.ui.G
import com.galiais.agent.ui.GaliaisMotion
import com.galiais.agent.ui.LocalReducedMotion
import com.galiais.agent.ui.PageLayers
import com.galiais.agent.ui.SolTheme
import com.galiais.agent.ui.Text
import com.galiais.agent.ui.ds.SolMotionTokens
import com.galiais.agent.ui.rememberTabChange
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive

internal data class DirectoryListing<T>(
    val path: String,
    val source: Any?,
    val rows: List<T>? = null,
    val loading: Boolean = true,
    val error: String? = null,
)

/** A new path gets its own result slot. Refreshes keep the current rows and scroll state. */
@Composable
internal fun <T> rememberDirectoryListing(
    path: String,
    reload: Int = 0,
    source: Any? = null,
    load: suspend (String) -> Pair<String, List<T>>,
): DirectoryListing<T> {
    var result by remember(source, path) { mutableStateOf(DirectoryListing<T>(path, source)) }
    LaunchedEffect(source, path, reload) {
        result = if (result.error == null) result.copy(loading = true) else DirectoryListing(path, source)
        val next = try {
            val (resolved, rows) = load(path)
            DirectoryListing(resolved.ifBlank { path }, source, rows, loading = false)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (failure: Exception) {
            DirectoryListing<T>(path, source, loading = false, error = failure.message ?: "读取目录失败")
        }
        ensureActive()
        result = next
    }
    return result
}

/** Compact pickers and remote sheets use the same pending, error and empty states. */
@Composable
internal fun <T> DirectoryListContent(
    listing: DirectoryListing<T>,
    emptyText: String? = "当前目录为空",
    content: @Composable (path: String, rows: List<T>, interactive: Boolean) -> Unit,
) {
    if (listing.error != null) {
        Text(listing.error, style = SolTheme.typography.bodySmall, color = G.danger, modifier = Modifier.padding(12.dp))
        return
    }
    val path = listing.path
    key(listing.source) {
        DirectoryPageLayers(
            requested = path,
            rows = listing.rows,
            modifier = Modifier.fillMaxWidth(),
            isBack = { from ->
                val parent = path.replace('\\', '/').trimEnd('/')
                from.replace('\\', '/').startsWith("$parent/")
            },
        ) { page, rows, interactive ->
            if (rows == null) return@DirectoryPageLayers
            if (rows.isEmpty() && emptyText != null) {
                Text(emptyText, style = SolTheme.typography.bodySmall, color = G.inkMuted, modifier = Modifier.padding(12.dp))
            } else {
                content(page, rows, interactive)
            }
        }
    }
}

private class DisplayedDirectory<K>(var key: K, var index: Int, var canHold: Boolean = false)
private class DisplayedRows<T>(var value: List<T>?)

/**
 * Null rows mean pending, an empty list is a completed read. Start motion only when the new
 * directory can be drawn. Each keyed layer retains its own rows until it leaves composition.
 */
@Composable
internal fun <K : Any, T> DirectoryPageLayers(
    requested: K,
    rows: List<T>?,
    modifier: Modifier,
    index: Int = 0,
    previous: K? = null,
    preview: BackPreview? = null,
    previewRows: List<T>? = null,
    animateSize: Boolean = true,
    retainWhileLoading: (K) -> Boolean = { true },
    isBack: (K) -> Boolean,
    content: @Composable (page: K, rows: List<T>?, interactive: Boolean) -> Unit,
) {
    val shown = remember { DisplayedDirectory(requested, index) }
    val holding = rows == null && shown.canHold && retainWhileLoading(shown.key)
    val active = if (holding) shown.key else requested
    val position = if (holding) shown.index else index
    val gesture = preview?.takeIf { active == requested && rows != null && previous != null && previous != active }
    val change = rememberTabChange(
        active, position, previewing = gesture != null || (rows == null && !holding),
        isBack = isBack, label = "directory",
    )
    SideEffect {
        shown.key = active
        shown.index = position
        shown.canHold = gesture == null && (rows != null || holding)
    }
    val behind = if (gesture != null) previous else change?.outgoing
    val pages = if (behind != null && behind != active) listOf(active, behind) else listOf(active)
    val sized = if (animateSize && !LocalReducedMotion.current) {
        modifier.animateContentSize(tween(SolMotionTokens.TAB_CONTENT_MS, easing = GaliaisMotion.NavEasing))
    } else modifier
    PageLayers(pages, active, sized, previous, gesture, change, inputEnabled = rows != null) { page ->
        val saved = remember { DisplayedRows<T>(null) }
        val current = page == active && rows != null
        val displayed = when {
            current -> rows
            gesture != null && page == previous -> previewRows
            else -> saved.value
        }
        if (current) SideEffect { saved.value = rows }
        content(page, displayed, current && gesture == null)
    }
}
