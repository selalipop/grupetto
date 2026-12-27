package com.spop.poverlay

import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.spop.poverlay.ui.theme.PTONOverlayTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test

class StatusChipSettingsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun indicatorsCanBeConfiguredBeforeShowingTheChipAndUpdateTheRunningOverlay() {
        val activity = compose.activity
        val prefs = "status-chip-settings-test"
        activity.getSharedPreferences(prefs, Context.MODE_PRIVATE).edit().clear().apply()
        val settings = compose.runOnIdle { ConfigurationRepository(activity, activity, prefs) }
        val overlay = compose.runOnIdle { ConfigurationRepository(activity, activity, prefs) }
        val antSupported = mutableStateOf(false)
        compose.setContent {
            PTONOverlayTheme {
                Column {
                    StatusChipSettings(
                        OverlayItem.StatusChip in settings.overlayItems.collectAsState().value,
                        settings.statusChipItems.collectAsState().value,
                        antSupported.value, settings::setStatusChipItem,
                    )
                }
            }
        }
        compose.onNodeWithText("ANT+").assertDoesNotExist()
        val bluetooth = compose.onNodeWithText("Bluetooth")
        bluetooth.assertIsOn().performClick().assertIsOff()
        compose.runOnIdle {
            assertFalse(OverlayItem.StatusChip in overlay.overlayItems.value)
            assertEquals(StatusChipItem.entries.toSet() - StatusChipItem.Bluetooth, overlay.statusChipItems.value)
            settings.setOverlayItem(OverlayItem.StatusChip, true)
            antSupported.value = true
        }
        compose.onNodeWithText("ANT+").assertIsOn().performClick().assertIsOff()
        bluetooth.assertIsOff().performClick().assertIsOn()
        compose.runOnIdle {
            assertEquals(StatusChipItem.entries.toSet() - StatusChipItem.AntPlus, overlay.statusChipItems.value)
        }
    }
}
