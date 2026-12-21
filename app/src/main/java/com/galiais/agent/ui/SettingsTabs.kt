package com.galiais.agent.ui

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavType
import androidx.navigation.compose.composable
import androidx.navigation.navArgument
import com.galiais.agent.ui.ds.SolLayoutSpec
import com.galiais.agent.ui.ds.solVerticalScrollFade
import kotlinx.coroutines.delay

internal val LocalSettingsTarget = staticCompositionLocalOf<SettingsTarget?> { null }

internal fun NavGraphBuilder.settingsDestination(route: String, content: @Composable () -> Unit) {
    composable(
        "$route?focus={focus}",
        arguments = listOf(navArgument("focus") { type = NavType.StringType; nullable = true; defaultValue = null }),
    ) { entry ->
        val target = settingsTargetFor(route, entry.arguments?.getString("focus"))
        CompositionLocalProvider(LocalSettingsTarget provides target, content = content)
    }
}

/** Only scroll on the first visit. A back gesture must not reposition an already visited page. */
@Composable
internal fun Modifier.settingsAnchor(target: SettingsTarget): Modifier {
    val tagged = testTag("settings-anchor-${target.name}")
    if (LocalSettingsTarget.current != target) return tagged
    val active = LocalPageAnimationsActive.current
    val requester = remember(target) { BringIntoViewRequester() }
    var visited by rememberSaveable(target.name) { mutableStateOf(false) }
    var highlight by remember(target) { mutableStateOf(false) }
    // Include the first controls under a section heading, not only its title at the viewport edge.
    val extent = with(LocalDensity.current) { 176.dp.toPx() }
    LaunchedEffect(target, active) {
        if (!active || visited) return@LaunchedEffect
        withFrameNanos { }
        requester.bringIntoView(Rect(0f, 0f, 1f, extent))
        visited = true
        highlight = true
        try {
            delay(1500)
        } finally {
            highlight = false
        }
    }
    val anchor = tagged.bringIntoViewRequester(requester)
    return if (highlight) anchor.border(1.dp, G.accent, D.shape(9.dp)) else anchor
}

/** Fixed controls stay outside the scrolling tab. Only the active tab and its outgoing animation are composed. */
@Composable
internal fun SettingsTabs(
    title: String,
    labels: List<String>,
    onBack: () -> Unit,
    snackbar: SnackbarHostState,
    loading: Boolean = false,
    actions: @Composable RowScope.() -> Unit = {},
    pinned: @Composable ColumnScope.() -> Unit = {},
    first: @Composable ColumnScope.() -> Unit,
    second: @Composable ColumnScope.() -> Unit,
    third: (@Composable ColumnScope.() -> Unit)? = null,
) {
    require(labels.size == if (third == null) 2 else 3)
    val focus = LocalSettingsTarget.current
    var selected by rememberSaveable { mutableIntStateOf(focus?.tab?.takeIf { it in labels.indices } ?: 0) }
    val holder = rememberSaveableStateHolder()
    val options = remember(labels) { labels.mapIndexed { index, label -> index to label } }
    SubPageScaffold(
        title = title, onBack = onBack, snackbar = snackbar, loading = loading, actions = actions,
        scrollable = false, contentPadding = PaddingValues(0.dp),
    ) {
        Column(
            Modifier.align(Alignment.CenterHorizontally).widthIn(max = SolLayoutSpec.DetailMaxWidth)
                .fillMaxSize().padding(start = SolLayoutSpec.PageGutter, end = SolLayoutSpec.PageGutter, top = D.space(12.dp)),
            verticalArrangement = Arrangement.spacedBy(D.space(8.dp)),
        ) {
            pinned()
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val available = maxWidth.value / LocalDensity.current.fontScale
                val narrow = available / labels.size < labels.maxOf { it.length } * 12 + 22
                if (narrow) {
                    GaliaisScrollableTabBar(options, selected, { selected = it })
                } else {
                    SegmentedPillBar(options, selected, { selected = it }, compact = true)
                }
            }
            AnimatedTabContent(
                targetState = selected, tabOrder = labels.indices.toList(), animateSize = false,
                modifier = Modifier.fillMaxWidth().weight(1f), label = "settingsTabs",
            ) { tab ->
                holder.SaveableStateProvider(tab) {
                    val scroll = rememberScrollState()
                    Column(
                        modifier = Modifier.fillMaxSize().testTag("settings-tab-$tab")
                            .solVerticalScrollFade(scroll, topFadeHeight = 0.dp, bottomFadeHeight = 0.dp)
                            .verticalScroll(scroll).padding(top = 4.dp, bottom = 20.dp),
                        verticalArrangement = Arrangement.spacedBy(D.space(SolLayoutSpec.RowGap)),
                    ) {
                        when (tab) {
                            0 -> first()
                            1 -> second()
                            else -> third?.invoke(this)
                        }
                    }
                }
            }
        }
    }
}
