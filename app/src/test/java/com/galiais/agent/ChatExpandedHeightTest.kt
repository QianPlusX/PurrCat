package com.galiais.agent

import com.galiais.agent.engine.CHAT_EXPANDED_HEIGHT_CAPPED
import com.galiais.agent.engine.CHAT_EXPANDED_HEIGHT_DEFAULT_VALUE
import com.galiais.agent.engine.CHAT_EXPANDED_HEIGHT_FULL
import com.galiais.agent.engine.CHAT_EXPANDED_HEIGHT_MAX_DP
import com.galiais.agent.engine.CHAT_EXPANDED_HEIGHT_MIN_DP
import com.galiais.agent.engine.CHAT_EXPANDED_HEIGHT_UNIT_DP
import com.galiais.agent.engine.CHAT_EXPANDED_HEIGHT_UNIT_PERCENT
import androidx.compose.ui.unit.dp
import com.galiais.agent.engine.SettingsState
import com.galiais.agent.ui.chatExpandedHeightSaneValue
import com.galiais.agent.ui.chatExpandedHeightValueInRange
import com.galiais.agent.ui.chatExpandedMaxHeight
import com.galiais.agent.ui.chatExpandedMaxHeightDp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ChatExpandedHeightTest {

    @Test
    fun fullModeNeverCapsTheExpandedContent() {
        assertNull(chatExpandedMaxHeightDp(CHAT_EXPANDED_HEIGHT_FULL, CHAT_EXPANDED_HEIGHT_UNIT_DP, 800, 900))
        assertNull(chatExpandedMaxHeightDp(CHAT_EXPANDED_HEIGHT_FULL, CHAT_EXPANDED_HEIGHT_UNIT_PERCENT, 50, 900))
        assertNull(chatExpandedMaxHeight(settings = SettingsState(), pageHeightDp = 900))
    }

    @Test
    fun cappedModeUsesTheConcreteHeightValue() {
        assertEquals(
            800,
            chatExpandedMaxHeightDp(CHAT_EXPANDED_HEIGHT_CAPPED, CHAT_EXPANDED_HEIGHT_UNIT_DP, 800, 900),
        )
    }

    @Test
    fun concreteHeightValueIsClampedIntoTheAllowedRange() {
        assertEquals(
            CHAT_EXPANDED_HEIGHT_MIN_DP,
            chatExpandedMaxHeightDp(CHAT_EXPANDED_HEIGHT_CAPPED, CHAT_EXPANDED_HEIGHT_UNIT_DP, 10, 900),
        )
        assertEquals(
            CHAT_EXPANDED_HEIGHT_MAX_DP,
            chatExpandedMaxHeightDp(CHAT_EXPANDED_HEIGHT_CAPPED, CHAT_EXPANDED_HEIGHT_UNIT_DP, 99999, 900),
        )
        assertEquals(CHAT_EXPANDED_HEIGHT_MIN_DP, chatExpandedHeightValueInRange(CHAT_EXPANDED_HEIGHT_UNIT_DP, 0))
        assertEquals(CHAT_EXPANDED_HEIGHT_MAX_DP, chatExpandedHeightValueInRange(CHAT_EXPANDED_HEIGHT_UNIT_DP, 5000))
    }

    @Test
    fun cappedModeUsesPercentageOfTheActualPageHeight() {
        assertEquals(
            450,
            chatExpandedMaxHeightDp(CHAT_EXPANDED_HEIGHT_CAPPED, CHAT_EXPANDED_HEIGHT_UNIT_PERCENT, 50, 900),
        )
        assertEquals(
            270,
            chatExpandedMaxHeightDp(CHAT_EXPANDED_HEIGHT_CAPPED, CHAT_EXPANDED_HEIGHT_UNIT_PERCENT, 30, 900),
        )
        assertEquals(
            900,
            chatExpandedMaxHeightDp(CHAT_EXPANDED_HEIGHT_CAPPED, CHAT_EXPANDED_HEIGHT_UNIT_PERCENT, 100, 900),
        )
    }

    @Test
    fun percentageModeFallsBackToNothingWhenPageHeightIsUnknown() {
        assertNull(chatExpandedMaxHeightDp(CHAT_EXPANDED_HEIGHT_CAPPED, CHAT_EXPANDED_HEIGHT_UNIT_PERCENT, 50, 0))
    }

    @Test
    fun unitSwitchKeepsSaneValuesForTheNewUnit() {
        assertEquals(800, chatExpandedHeightSaneValue(CHAT_EXPANDED_HEIGHT_UNIT_DP, 800))
        assertEquals(
            CHAT_EXPANDED_HEIGHT_DEFAULT_VALUE,
            chatExpandedHeightSaneValue(CHAT_EXPANDED_HEIGHT_UNIT_DP, 50),
        )
        assertEquals(50, chatExpandedHeightSaneValue(CHAT_EXPANDED_HEIGHT_UNIT_PERCENT, 50))
        assertEquals(50, chatExpandedHeightSaneValue(CHAT_EXPANDED_HEIGHT_UNIT_PERCENT, 800))
    }

    @Test
    fun settingsStateExposesTheExpandedHeightDefaults() {
        val state = SettingsState()
        assertEquals(CHAT_EXPANDED_HEIGHT_FULL, state.chatExpandedHeightMode)
        assertEquals(CHAT_EXPANDED_HEIGHT_UNIT_DP, state.chatExpandedHeightUnit)
        assertEquals(CHAT_EXPANDED_HEIGHT_DEFAULT_VALUE, state.chatExpandedHeightValue)
    }

    @Test
    fun cappedSettingsProduceTheConfiguredMaximumHeight() {
        val state = SettingsState(
            chatExpandedHeightMode = CHAT_EXPANDED_HEIGHT_CAPPED,
            chatExpandedHeightUnit = CHAT_EXPANDED_HEIGHT_UNIT_PERCENT,
            chatExpandedHeightValue = 40,
        )
        assertEquals(360.dp, chatExpandedMaxHeight(settings = state, pageHeightDp = 900))
    }
}
