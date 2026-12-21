package com.galiais.agent.ui.ds

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.dp
import com.galiais.agent.ui.D

/** A scrollable page includes the navigation inset at the end of the content. */
@Composable
fun SolPageFrame(
    modifier: Modifier = Modifier,
    padding: PaddingValues = PaddingValues(0.dp),
    contentPadding: PaddingValues = PaddingValues(horizontal = SolLayoutSpec.PageGutter, vertical = SolSpacing.Md),
    scrollable: Boolean = true,
    scrollState: ScrollState = rememberScrollState(),
    content: @Composable ColumnScope.() -> Unit,
) {
    val layoutDirection = LocalLayoutDirection.current
    val safe = LocalSolPlatform.current?.safePadding(padding, scrollable) ?: padding
    val padStart = safe.calculateStartPadding(layoutDirection)
    val padTop = safe.calculateTopPadding()
    val padEnd = safe.calculateEndPadding(layoutDirection)
    val navBottom = safe.calculateBottomPadding()
    val consumedOuterInsets = PaddingValues(
        start = padStart,
        top = padTop,
        end = padEnd,
        bottom = if (scrollable) 0.dp else navBottom,
    )
    val baseMod = modifier
        .fillMaxSize()
        .padding(consumedOuterInsets)
        .consumeWindowInsets(consumedOuterInsets)
        .imePadding()
    if (scrollable) {
        Column(
            modifier = baseMod
                .solVerticalScrollFade(
                    state = scrollState,
                    topFadeHeight = 0.dp,
                    bottomFadeHeight = 0.dp,
                )
                .verticalScroll(scrollState)
                .wrapContentWidth()
                .widthIn(max = SolLayoutSpec.DetailMaxWidth)
                .fillMaxWidth()
                .padding(
                    start = contentPadding.calculateStartPadding(layoutDirection),
                    top = contentPadding.calculateTopPadding(),
                    end = contentPadding.calculateEndPadding(layoutDirection),
                    bottom = contentPadding.calculateBottomPadding() + navBottom + SolSpacing.Md,
                ),
            verticalArrangement = Arrangement.spacedBy(D.space(SolLayoutSpec.RowGap)),
            content = content,
        )
    } else {
        Column(
            modifier = baseMod.padding(contentPadding),
            verticalArrangement = Arrangement.spacedBy(D.space(SolLayoutSpec.RowGap)),
            content = content,
        )
    }
}

/** Keep large workspace toolbars and their weighted bodies in separate Compose restart scopes. */
@Composable
fun SolWorkspaceFrame(
    modifier: Modifier = Modifier.fillMaxSize(),
    header: @Composable ColumnScope.() -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(modifier) {
        header()
        content()
    }
}
