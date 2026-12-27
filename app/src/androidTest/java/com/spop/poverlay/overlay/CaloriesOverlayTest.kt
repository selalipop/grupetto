package com.spop.poverlay.overlay

import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import com.spop.poverlay.ConfigurationRepository
import com.spop.poverlay.OverlayItem
import com.spop.poverlay.sensor.DeadSensorDetector
import com.spop.poverlay.sensor.interfaces.DeviceType
import com.spop.poverlay.sensor.interfaces.DummySensorInterface
import com.spop.poverlay.sensor.interfaces.SensorInterface
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Rule
import org.junit.Test

class CaloriesOverlayTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun caloriesFollowTheBikeSettingOnEveryEdgeWithTheTimerHidden() {
        val activity = compose.activity
        val edge = mutableStateOf(OverlayLocation.Bottom)
        val sensor = object : SensorInterface by DummySensorInterface() {
            override val deviceTypeFlow = MutableStateFlow(DeviceType.Bike)
        }
        val config = compose.runOnIdle {
            ConfigurationRepository(activity, activity, "calories-overlay-test").apply {
                // Isolate the calorie total so no other reading can match it.
                OverlayItem.entries.forEach { setOverlayItem(it, it == OverlayItem.Calories) }
                setShowTimerWhenMinimized(false)
                setOverlayMinimized(false)
            }
        }
        val readings = compose.runOnIdle {
            val context = activity.lifecycleScope.coroutineContext
            val timer = OverlayTimerViewModel(config, sensor.power, context)
            val readings = OverlaySensorViewModel(activity.application, sensor,
                DeadSensorDetector(sensor, context), timer, context)
            compose.setContent {
                Overlay(readings, timer, config.overlayMinimized, {}, 110.dp, edge, Modifier,
                    { _, _ -> }, { _, _ -> }, {})
            }
            readings
        }
        compose.waitUntil(5_000) { readings.caloriesValue.value != SensorValuePlaceholderText }
        val total = compose.onNodeWithText(readings.caloriesValue.value)
        val unit = compose.onNodeWithText("kcal")
        total.assertIsDisplayed()
        unit.assertIsDisplayed()
        compose.runOnIdle { config.setOverlayMinimized(true) }
        for (dock in OverlayLocation.entries) {
            compose.runOnIdle { edge.value = dock }
            total.assertIsDisplayed()
            unit.assertDoesNotExist()
            compose.runOnIdle { config.setOverlayItem(OverlayItem.Calories, false) }
            total.assertDoesNotExist()
            compose.runOnIdle { config.setOverlayItem(OverlayItem.Calories, true) }
            total.assertIsDisplayed()
        }
        compose.runOnIdle { sensor.deviceTypeFlow.value = DeviceType.Tread }
        total.assertDoesNotExist()
        compose.runOnIdle { edge.value = OverlayLocation.Top }
        total.assertDoesNotExist()
    }
}
