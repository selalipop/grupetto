package com.spop.poverlay.overlay

import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import com.spop.poverlay.ConfigurationRepository
import com.spop.poverlay.OverlayItem
import com.spop.poverlay.StatusChipItem
import com.spop.poverlay.sensor.DeadSensorDetector
import com.spop.poverlay.sensor.interfaces.DummySensorInterface
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class StatusChipOverlayTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val snapshot = StatusChipSnapshot(
        StatusChipIcon.Bike, "Bike ✓", ChipSeverity.Connected, connectedCount = 3,
        radios = listOf(
            StatusChipRadio(StatusChipIcon.Bluetooth, "BT", ChipSeverity.Connected, 1),
            StatusChipRadio(StatusChipIcon.Wifi, "Wi-Fi", ChipSeverity.Connected, 2),
            StatusChipRadio(StatusChipIcon.AntPlus, "ANT+", ChipSeverity.Ready),
        ),
        heartRate = StatusChipHeartRate(null, ChipSeverity.Connected),
        overall = ChipSeverity.Connected,
    )

    @Test fun chipFollowsTheOverlayAndIsDisposedWhenHidden() {
        val activity = compose.activity
        val prefs = "status-overlay-test"
        activity.getSharedPreferences(prefs, Context.MODE_PRIVATE).edit().clear().apply()
        val config = compose.runOnIdle { ConfigurationRepository(activity, activity, prefs) }
        val edge = mutableStateOf(OverlayLocation.Bottom)
        var activeChips = 0
        compose.runOnUiThread {
            val context = activity.lifecycleScope.coroutineContext
            val sensor = DummySensorInterface()
            val timer = OverlayTimerViewModel(config, sensor.power, context)
            val readings = OverlaySensorViewModel(activity.application, sensor,
                DeadSensorDetector(sensor, context), timer, context)
            compose.setContent {
                Overlay(readings, timer, config.overlayMinimized, {}, 110.dp, edge, Modifier,
                    { _, _ -> }, { _, _ -> }, {}, statusChip = { bpm, _ ->
                        DisposableEffect(Unit) {
                            activeChips++
                            onDispose { activeChips-- }
                        }
                        StatusChipContent(snapshot, setOf(StatusChipItem.Equipment), bpm)
                    })
            }
        }
        val equipment = compose.onNodeWithText("Bike ✓")
        equipment.assertDoesNotExist()
        compose.runOnIdle { config.setOverlayItem(OverlayItem.StatusChip, true) }
        for (minimized in listOf(false, true)) {
            compose.runOnIdle { config.setOverlayMinimized(minimized) }
            for (dock in OverlayLocation.entries) {
                compose.runOnIdle { edge.value = dock }
                equipment.assertIsDisplayed()
                compose.runOnIdle { assertEquals(1, activeChips) }
            }
        }
        compose.runOnIdle { config.setOverlayItem(OverlayItem.StatusChip, false) }
        equipment.assertDoesNotExist()
        compose.runOnIdle { assertEquals(0, activeChips) }
    }

    @Test fun indicatorsWrapInTheNarrowDockAndCanBeHiddenIndependently() {
        val items = mutableStateOf(StatusChipItem.entries.toSet())
        val bpm = mutableStateOf<Int?>(146)
        compose.setContent {
            Box(Modifier.width(86.dp).testTag("dock")) {
                StatusChipContent(snapshot, items.value, bpm)
            }
        }
        val badge = compose.onNodeWithContentDescription("Grupetto status, Connected")
        val bluetooth = compose.onNodeWithContentDescription("BT Connected")
        val wifi = compose.onNodeWithContentDescription("Wi-Fi Connected")
        val heart = compose.onNodeWithContentDescription("Heart rate")
        val bike = compose.onNodeWithText("Bike ✓")
        val ant = compose.onNodeWithText("ANT+")
        val dock = compose.onNodeWithTag("dock")
        val bounds = dock.fetchSemanticsNode().boundsInRoot
        for (node in listOf(badge, bike, bluetooth, wifi, ant, heart)) {
            val rect = node.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            assertTrue(rect.left >= bounds.left && rect.right <= bounds.right)
        }
        assertTrue(heart.fetchSemanticsNode().boundsInRoot.top >= badge.fetchSemanticsNode().boundsInRoot.bottom)
        compose.onNodeWithText("1").assertIsDisplayed()
        compose.onNodeWithText("2").assertIsDisplayed()
        compose.onNodeWithText("146").assertIsDisplayed()
        compose.runOnIdle {
            items.value -= StatusChipItem.ClientCounts
            bpm.value = 151
        }
        compose.onNodeWithText("1").assertDoesNotExist()
        compose.onNodeWithText("2").assertDoesNotExist()
        compose.onNodeWithText("151").assertIsDisplayed()
        bluetooth.assertIsDisplayed()
        wifi.assertIsDisplayed()
        compose.runOnIdle { items.value = setOf(StatusChipItem.Wifi, StatusChipItem.ClientCounts) }
        for (node in listOf(badge, bike, bluetooth, ant, heart)) node.assertDoesNotExist()
        wifi.assertIsDisplayed()
        compose.onNodeWithText("2").assertIsDisplayed()
        compose.runOnIdle { items.value = setOf(StatusChipItem.ClientCounts) }
        wifi.assertDoesNotExist()
        dock.assertHeightIsEqualTo(0.dp)
    }
}
