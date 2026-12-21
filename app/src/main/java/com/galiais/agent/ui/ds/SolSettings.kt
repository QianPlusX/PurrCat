package com.galiais.agent.ui.ds

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.galiais.agent.ui.SolIcon
import com.galiais.agent.ui.D
import com.galiais.agent.ui.G
import com.galiais.agent.ui.GaliaisIcons
import com.galiais.agent.ui.rememberGaliaisHaptics

/** The parent owns the only action. A trailing switch or chevron is decorative. */
@Composable
private fun SolSettingsRow(
    title: String,
    subtitle: String,
    modifier: Modifier,
    icon: ImageVector?,
    iconTint: Color,
    iconBackground: Color,
    enabled: Boolean,
    navigation: Boolean,
    badge: @Composable (() -> Unit)? = null,
    trailing: @Composable RowScope.() -> Unit,
) {
    val d = D
    val largeText = LocalDensity.current.fontScale >= SolLayoutSpec.LargeFontScale
    val padding = if (navigation) PaddingValues(horizontal = SolLayoutSpec.RowPadding, vertical = d.space(10.dp))
        else PaddingValues(horizontal = 2.dp, vertical = 4.dp)
    val minHeight = if (navigation) SolControlSpec.SettingsLinkMinHeight else SolControlSpec.SettingsToggleMinHeight
    Row(
        modifier = modifier.defaultMinSize(minHeight = minHeight).padding(padding),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = if (navigation) Arrangement.spacedBy(12.dp) else Arrangement.spacedBy(SolControlSpec.SettingsToggleGap),
    ) {
        if (icon != null) {
            val shape = d.shape(9.dp)
            val border = if (iconBackground == G.surfaceSubtle) G.border.copy(alpha = 0.72f)
                else iconTint.copy(alpha = if (G.dark) 0.22f else 0.14f)
            Box(
                Modifier.size(SolControlSpec.SettingsIconSlot).clip(shape).background(iconBackground).border(0.65.dp, border, shape),
                contentAlignment = Alignment.Center,
            ) {
                SolIcon(icon, contentDescription = null, tint = iconTint, modifier = Modifier.size(17.dp))
            }
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(SolSpacing.Xxs)) {
            SolLabelBlock(
                title, subtitle = subtitle,
                titleLines = if (largeText) Int.MAX_VALUE else 2,
                subtitleLines = if (largeText) Int.MAX_VALUE else if (navigation) 2 else 3,
                titleWeight = if (navigation) SolTextRole.Title.emphasis else null,
                gap = if (navigation) 1.5.dp else 3.dp, enabled = enabled,
            )
            if (largeText) badge?.invoke()
        }
        if (!largeText && badge != null) Box(Modifier.widthIn(max = SolControlSpec.SettingsBadgeMaxWidth)) { badge() }
        trailing()
    }
}

@Composable
fun SolSettingsLink(
    title: String,
    subtitle: String,
    icon: ImageVector,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    iconTint: Color = G.accent,
    iconBackground: Color = G.accentContainer,
    badge: @Composable (() -> Unit)? = null,
) {
    SolSettingsRow(
        title, subtitle, modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onClick),
        icon, iconTint, iconBackground, enabled = true, navigation = true, badge = badge,
    ) {
        SolIcon(GaliaisIcons.ChevronRight, contentDescription = null, tint = G.inkSubtle, modifier = Modifier.size(16.dp))
    }
}

@Composable
fun SolSettingsToggle(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    icon: ImageVector? = null,
) {
    val haptics = rememberGaliaisHaptics()
    SolSettingsRow(
        title, subtitle,
        modifier.fillMaxWidth().clip(D.controlShape).toggleable(value = checked, enabled = enabled, role = Role.Switch) {
            if (enabled) {
                haptics.segmentTick()
                onCheckedChange(it)
            }
        },
        icon, G.inkMuted, G.surfaceSubtle, enabled, navigation = false,
    ) {
        SolSwitchVisual(checked = checked, enabled = enabled)
    }
}
