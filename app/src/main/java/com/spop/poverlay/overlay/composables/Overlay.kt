package com.spop.poverlay.overlay

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.TweenSpec
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.Button
import androidx.compose.material.Snackbar
import androidx.compose.material.Text
import androidx.compose.material.TextButton
import androidx.compose.runtime.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.motionEventSpy
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import androidx.compose.ui.unit.sp
import com.spop.poverlay.overlay.composables.OverlayMainContent
import com.spop.poverlay.overlay.composables.PowerZoneBar
import com.spop.poverlay.overlay.composables.PowerZoneBarHeight
import com.spop.poverlay.overlay.composables.OverlayMinimizedContent
import com.spop.poverlay.overlay.composables.OverlaySideContent
import com.spop.poverlay.overlay.composables.powerZone
import com.spop.poverlay.sensor.heartrate.HeartRateManager
import androidx.compose.ui.graphics.toArgb
import com.spop.poverlay.ui.theme.HrZone1Color
import com.spop.poverlay.ui.theme.HrZone2Color
import com.spop.poverlay.ui.theme.HrZone3Color
import com.spop.poverlay.ui.theme.HrZone4Color
import com.spop.poverlay.ui.theme.HrZone5Color
import com.spop.poverlay.ui.theme.LocalAppearance
import com.spop.poverlay.ui.theme.MetricHeartRateColor
import com.spop.poverlay.ui.theme.overlayAppearance
import com.spop.poverlay.util.livechart.ZoneBand
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.onEach
import timber.log.Timber
import kotlin.math.roundToInt

const val VisibilityChangeDurationMs = 150
val OverlayCornerRadius = 25.dp
val StatCardWidth = 105.dp
val PowerChartFullWidth = 200.dp
val PowerChartShrunkWidth = 120.dp
val BackgroundColorDefault = Color(20, 20, 20, 230)

// Shown when a sensor hasn't reported a value yet
const val SensorValuePlaceholderText = "-"

internal fun heartRateZoneColor(bpm: Int, zones: List<Int>): Color = when {
    bpm < zones[0] -> HrZone1Color
    bpm < zones[1] -> HrZone2Color
    bpm < zones[2] -> HrZone3Color
    bpm < zones[3] -> HrZone4Color
    else -> HrZone5Color
}

@Composable
internal fun SensorWarningBar(
    warning: SensorWarning, onRequestUsb: () -> Unit, onDismiss: () -> Unit, modifier: Modifier = Modifier,
) {
    Snackbar(
        modifier = modifier,
        backgroundColor = Color.White,
        actionOnNewLine = warning.requestUsb,
        action = {
            if (warning.requestUsb) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = onDismiss) { Text("Dismiss", color = Color.DarkGray) }
                    Button(onClick = onRequestUsb) { Text("Request USB access") }
                }
            } else {
                Button(onClick = onDismiss) { Text("Dismiss") }
            }
        },
    ) {
        Text(warning.message, color = Color.Black)
    }
}

@Composable
fun Overlay(
    sensorViewModel: OverlaySensorViewModel,
    timerViewModel: OverlayTimerViewModel,
    minimizedState: StateFlow<Boolean>,
    onMinimizeToggle: () -> Unit,
    height: Dp,
    locationState: State<OverlayLocation>,
    dragModifier: Modifier,
    offsetCallback: (Float, Float) -> Unit,
    onLayout: (IntSize, OverlayLocation) -> Unit,
    onTimerLayout: (IntSize) -> Unit,
    ftpWattsFlow: StateFlow<Int?>? = null,
    showPowerZonesWhenExpandedFlow: StateFlow<Boolean>? = null,
    statusChip: @Composable (State<Int?>, Boolean) -> Unit = { _, _ -> },
) {
    val displayedPower by sensorViewModel.powerDisplay.collectAsState()
    val powerWatts = remember(displayedPower.watts) {
        displayedPower.watts.takeIf { it.isFinite() }?.let {
            com.spop.poverlay.sensor.power.telemetryWatts(it)
        }
    }
    val power = remember(powerWatts) { powerWatts?.toString() ?: SensorValuePlaceholderText }
    val powerComparison = remember(displayedPower) { displayedPower.comparison }
    val powerSource = displayedPower.source.label

    val defaultMetric by sensorViewModel.defaultMetric.collectAsState()
    val selectedMetric by sensorViewModel.selectedMetric.collectAsState(initial = defaultMetric)
    val currentGraph = remember(selectedMetric) { sensorViewModel.getGraphForMetric(selectedMetric) }
    // Card visibility is initialized from the detected device before the first frame.
    // What the rider chose to show (settings › Show on the overlay), within what this machine has.
    val overlayItems by timerViewModel.overlayItems.collectAsState()
    val showPowerCard = sensorViewModel.showPowerCard.collectAsState().value &&
        com.spop.poverlay.OverlayItem.Power in overlayItems
    val showCadenceCard = sensorViewModel.showCadenceCard.collectAsState().value &&
        com.spop.poverlay.OverlayItem.Cadence in overlayItems
    val showResistanceCard = sensorViewModel.showResistanceCard.collectAsState().value &&
        com.spop.poverlay.OverlayItem.Resistance in overlayItems
    val showInclineCard = sensorViewModel.showInclineCard.collectAsState().value &&
        com.spop.poverlay.OverlayItem.Incline in overlayItems
    val showSpeed = com.spop.poverlay.OverlayItem.Speed in overlayItems
    val showHeartRate = com.spop.poverlay.OverlayItem.HeartRate in overlayItems
    val showChart = com.spop.poverlay.OverlayItem.Chart in overlayItems
    // Collected only by the chip itself, and only when switched on: temperature changes don't recompose the overlay.
    val flywheelLabel = sensorViewModel.flywheelLabel
        .takeIf { com.spop.poverlay.OverlayItem.FlywheelTemperature in overlayItems }
    val isTread by sensorViewModel.isTread.collectAsState()
    val rampLabel by sensorViewModel.rampRateLabel.collectAsState(initial = null)
    val rpm by sensorViewModel.rpmValue.collectAsState(initial = SensorValuePlaceholderText)
    val resistance by sensorViewModel.resistanceValue.collectAsState(initial = SensorValuePlaceholderText)
    val speed by sensorViewModel.speedValue.collectAsState(initial = SensorValuePlaceholderText)
    val speedLabel by sensorViewModel.speedLabel.collectAsState(initial = "")
    val incline by sensorViewModel.inclineValue.collectAsState(initial = SensorValuePlaceholderText)
    // Share one cycling estimate across layouts. Only the visible readout reads its value.
    val calories = sensorViewModel.caloriesValue
        .takeIf { !isTread && com.spop.poverlay.OverlayItem.Calories in overlayItems }
        ?.collectAsStateWithLifecycle()
    val liveBpm = HeartRateManager.heartRate.collectAsStateWithLifecycle()
    val heartRate = if (showHeartRate) liveBpm.value else null
    val heartRateZones by HeartRateManager.heartRateZones.collectAsStateWithLifecycle(initialValue = null)
    val connectedHeartRateDevice by HeartRateManager.connectedDevice.collectAsStateWithLifecycle(initialValue = null)
    // Share the monitor subscription. With the main HR card off, only the chip reads live beats.
    val showStatusChip = com.spop.poverlay.OverlayItem.StatusChip in overlayItems
    val chip = @Composable {
        if (showStatusChip) statusChip(liveBpm, connectedHeartRateDevice != null)
    }
    val heartRateColor = remember(heartRate, heartRateZones) {
        val bpm = heartRate
        val zones = heartRateZones
        if (bpm != null && bpm > 0 && zones != null) heartRateZoneColor(bpm, zones)
        else MetricHeartRateColor
    }
    val heartRateZoneBands = remember(heartRateZones) {
        val zones = heartRateZones ?: return@remember null
        listOf(
            ZoneBand(0f,          zones[0].toFloat(), HrZone1Color.copy(alpha = 0.3f).toArgb()),
            ZoneBand(zones[0].toFloat(), zones[1].toFloat(), HrZone2Color.copy(alpha = 0.3f).toArgb()),
            ZoneBand(zones[1].toFloat(), zones[2].toFloat(), HrZone3Color.copy(alpha = 0.3f).toArgb()),
            ZoneBand(zones[2].toFloat(), zones[3].toFloat(), HrZone4Color.copy(alpha = 0.3f).toArgb()),
            ZoneBand(zones[3].toFloat(), 220f,         HrZone5Color.copy(alpha = 0.3f).toArgb()),
        )
    }
    val timerLabel by timerViewModel.timerLabel.collectAsState(initial = "")
    val isTimerPaused by timerViewModel.timerPaused.collectAsState(initial = false)
    val errorMessage by sensorViewModel.errorMessage.collectAsState(initial = null)

    // Max values
    val maxPower by sensorViewModel.maxPower.collectAsState()
    val maxCadence by sensorViewModel.maxCadence.collectAsState()
    val maxResistance by sensorViewModel.maxResistance.collectAsState()
    val maxSpeed by sensorViewModel.maxSpeed.collectAsState()
    val maxHeartRate by sensorViewModel.maxHeartRate.collectAsState()

    // Session totals and averages
    val totalEnergy by sensorViewModel.totalEnergy.collectAsState()
    val totalDistance by sensorViewModel.totalDistance.collectAsState()
    val avgCadence by sensorViewModel.avgCadence.collectAsState()
    val avgResistance by sensorViewModel.avgResistance.collectAsState()
    val avgHeartRate by sensorViewModel.avgHeartRate.collectAsState()

    val minimized by minimizedState.collectAsState()
    val showHeartRateCard = connectedHeartRateDevice != null && showHeartRate
    val location by locationState
    LaunchedEffect(showHeartRateCard, selectedMetric) {
        if (!showHeartRateCard && selectedMetric == MetricType.HEART_RATE) {
            sensorViewModel.onMetricSelected(defaultMetric)
        }
    }

    val ftpWatts = ftpWattsFlow?.collectAsState()?.value?.takeIf { showPowerCard && !isTread }
    val showPowerZonesWhenExpanded = showPowerZonesWhenExpandedFlow?.collectAsState()?.value ?: true
    val expandedFtpWatts = if (showPowerZonesWhenExpanded) ftpWatts else null
    val contentHeight = height + (if (powerComparison != null) 14.dp else 0.dp) +
        (if (expandedFtpWatts != null) PowerZoneBarHeight else 0.dp)
    val currentPowerZone = if (ftpWatts != null && powerWatts != null && (minimized || showPowerZonesWhenExpanded)) {
        remember(powerWatts, ftpWatts) { powerZone(powerWatts, ftpWatts) }
    } else null
    val mainContentHeight = with(LocalDensity.current) {
        contentHeight.roundToPx()
    }

    // Only a mode change animates. A drag can change the edge or measured height on any frame.
    val minimizeProgress by animateFloatAsState(
        if (minimized) 1f else 0f,
        animationSpec = TweenSpec(VisibilityChangeDurationMs, 0, LinearEasing)
    )
    val appearance = LocalAppearance.current
    val timerAlpha = appearance.timerAlpha(minimizeProgress)
    val compactBar = minimized && minimizeProgress == 1f
    val slideY = if (compactBar) 0 else when (location) {
        OverlayLocation.Top -> (-mainContentHeight * minimizeProgress).roundToInt()
        OverlayLocation.Bottom -> (mainContentHeight * minimizeProgress).roundToInt()
        OverlayLocation.Left, OverlayLocation.Right -> 0
    }
    // The temporary touch window covers the slide. Once settled, the visible row handles its own controls.
    offsetCallback(if (errorMessage == null) slideY.toFloat() else 0f, mainContentHeight.toFloat())

    val backgroundShape = when (location) {
        OverlayLocation.Top -> RoundedCornerShape(
            bottomStart = OverlayCornerRadius, bottomEnd = OverlayCornerRadius
        )
        OverlayLocation.Bottom -> RoundedCornerShape(
            topStart = OverlayCornerRadius, topEnd = OverlayCornerRadius
        )
        OverlayLocation.Left, OverlayLocation.Right -> RoundedCornerShape(OverlayCornerRadius)
    }
    val timer = @Composable {
        val showTimerWhenMinimizedFlow = remember {
            timerViewModel.showTimerWhenMinimized.onEach {
                Timber.i("Show Timer: $it")
            }
        }
        val showTimerWhenMinimized by showTimerWhenMinimizedFlow
            .collectAsState(initial = true)

        OverlayMinimizedContent(
            isMinimized = minimized,
            timerPaused = isTimerPaused,
            showTimerWhenMinimized = showTimerWhenMinimized,
            location = location,
            isTread = isTread,
            powerLabel = power,
            powerComparison = powerComparison,
            powerZone = currentPowerZone,
            powerSourceLabel = if (displayedPower.source == com.spop.poverlay.sensor.power.DisplayPowerSource.Corrected) powerSource else null,
            contentAlpha = timerAlpha,
            timerLabel = timerLabel,
            cadenceLabel = rpm,
            speedLabel = speed,
            resistanceLabel = resistance,
            inclineLabel = incline,
            heartRateLabel = heartRate?.toString() ?: SensorValuePlaceholderText,
            caloriesLabel = calories,
            showPowerField = showPowerCard,
            showCadenceField = showCadenceCard,
            showResistanceField = showResistanceCard,
            showInclineField = showInclineCard,
            showSpeedField = showSpeed,
            showHeartRateField = showHeartRate,
            flywheelLabel = flywheelLabel,
            statusChip = chip,
            rampLabel = rampLabel,
            onRampTap = { sensorViewModel.cycleRampRate() },
            heartRateColor = heartRateColor,
            onTap = { timerViewModel.onTimerTap() },
            onLongPress = { timerViewModel.onTimerLongPress() },
            onOpenSettings = { sensorViewModel.onOverlayDoubleTap() },
            onMinimizeToggle = onMinimizeToggle,
            onLayout = onTimerLayout,
            emulationLabel = sensorViewModel.emulatedModel
        )
    }
    var shrinkChart by remember { mutableStateOf(false) }
    val mainContent = @Composable {
        if (!compactBar) {
            Box(modifier = Modifier
                .requiredHeight(contentHeight)
                .wrapContentWidth(unbounded = true)
                .background(
                    color = BackgroundColorDefault,
                    shape = backgroundShape,
                )) {


                val rowAlignment = when (location) {
                    OverlayLocation.Bottom -> Alignment.Bottom
                    else -> Alignment.Top
                }

                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    OverlayMainContent(
                        modifier = Modifier
                            .wrapContentWidth(unbounded = true)
                            .padding(horizontal = 9.dp)
                            .padding(bottom = 5.dp),
                        rowAlignment = rowAlignment,
                        isTread = isTread,
                        power = power,
                        powerComparison = powerComparison,
                        powerSourceLabel = powerSource,
                        rpm = rpm,
                        pauseChart = slideY != 0,
                        currentGraph = currentGraph,
                        selectedMetric = selectedMetric,
                        resistance = resistance,
                        speed = speed,
                        speedLabel = speedLabel,
                        heartRate = heartRate?.toString() ?: SensorValuePlaceholderText,
                        heartRateColor = heartRateColor,
                        heartRateZoneBands = heartRateZoneBands,
                        calories = calories,
                        maxPower = remember(maxPower) { "%.0f".format(maxPower) },
                        maxCadence = remember(maxCadence) { "%.0f".format(maxCadence) },
                        maxResistance = remember(maxResistance) { "%.0f".format(maxResistance) },
                        maxSpeed = remember(maxSpeed) { "%.1f".format(maxSpeed) },
                        maxPowerValue = maxPower,
                        maxCadenceValue = maxCadence,
                        maxResistanceValue = maxResistance,
                        maxSpeedValue = maxSpeed,
                        totalEnergy = remember(totalEnergy) { "%.0f".format(totalEnergy) },
                        totalDistance = remember(totalDistance, speedLabel) {
                            if (speedLabel == "mph") "%.2f".format(totalDistance) else "%.2f".format(totalDistance * 1.60934f)
                        },
                        distanceUnit = if (speedLabel == "mph") "mi" else "km",
                        avgCadence = remember(avgCadence) { "%.0f".format(avgCadence) },
                        avgResistance = remember(avgResistance) { "%.0f".format(avgResistance) },
                        maxHeartRate = remember(maxHeartRate) { "%.0f".format(maxHeartRate) },
                        avgHeartRate = remember(avgHeartRate) { "%.0f".format(avgHeartRate) },
                        showHeartRateCard = showHeartRateCard,
                        incline = incline,
                        showInclineCard = showInclineCard,
                        showPowerCard = showPowerCard,
                        showCadenceCard = showCadenceCard,
                        showResistanceCard = showResistanceCard,
                        onMetricSelected = { sensorViewModel.onMetricSelected(it) },
                        onSpeedUnitClicked = { sensorViewModel.onClickedSpeedUnit() },
                        onChartClicked = onMinimizeToggle,
                        shrinkChart = shrinkChart,
                        onShrinkChartToggled = { shrinkChart = !shrinkChart },
                        showSpeedCard = showSpeed,
                        showChart = showChart
                    )
                    if (expandedFtpWatts != null) {
                        PowerZoneBar(
                            ftpWatts = expandedFtpWatts,
                            watts = powerWatts,
                            zone = currentPowerZone,
                        )
                    }
                }
            }
        }
    }


    // The overlay Box is laid out with unbounded constraints so its content can extend
    // past the window bounds. A Snackbar internally applies fillMaxWidth(), which under
    // an unbounded (infinite) max width crashes in measure ("Can't represent a size ...
    // in Constraints"). Cap the Snackbar to the screen width so it always has a bounded
    // width regardless of the unbounded parent.
    val maxSnackbarWidth = LocalConfiguration.current.screenWidthDp.dp
    Box(
        modifier = Modifier
            .wrapContentSize(unbounded = true)
            .overlayAppearance(appearance)
            .then(if (errorMessage == null) dragModifier else Modifier)
    ) {
        errorMessage?.let { warning ->
            SensorWarningBar(warning, sensorViewModel::requestUsbAccess, sensorViewModel::onDismissErrorPressed,
                modifier = Modifier
                    .widthIn(max = minOf(maxSnackbarWidth, 360.dp))
                    .onSizeChanged { size ->
                        // The warning temporarily occupies the window in either mode.
                        onTimerLayout(size)
                        onLayout(size, location)
                    }
                    .padding(8.dp)
                    .zIndex(1f)
            )
            return@Box
        }
        if (location.isSide) {
            val showTimerWhenMinimized by timerViewModel.showTimerWhenMinimized.collectAsState(initial = true)
            OverlaySideContent(
                location = location,
                isMinimized = minimized,
                showTimerWhenMinimized = showTimerWhenMinimized,
                contentAlpha = timerAlpha,
                isTread = isTread,
                timerLabel = timerLabel,
                timerPaused = isTimerPaused,
                powerLabel = power,
                powerSourceLabel = if (displayedPower.source == com.spop.poverlay.sensor.power.DisplayPowerSource.Corrected) powerSource else null,
                cadenceLabel = rpm,
                resistanceLabel = resistance,
                inclineLabel = incline,
                speedLabel = speed,
                speedUnit = speedLabel,
                heartRateLabel = heartRate?.toString() ?: SensorValuePlaceholderText,
                heartRateColor = heartRateColor,
                caloriesLabel = calories,
                showPowerField = showPowerCard,
                showPowerZones = expandedFtpWatts != null,
                currentPowerZone = currentPowerZone,
                showCadenceField = showCadenceCard,
                showResistanceField = showResistanceCard,
                showInclineField = showInclineCard,
                showSpeedField = showSpeed,
                showHeartRateField = showHeartRate,
                flywheelLabel = flywheelLabel,
                statusChip = chip,
                emulationLabel = sensorViewModel.emulatedModel,
                rampLabel = rampLabel,
                onRampTap = { sensorViewModel.cycleRampRate() },
                onTimerTap = { timerViewModel.onTimerTap() },
                onTimerLongPress = { timerViewModel.onTimerLongPress() },
                onOpenSettings = { sensorViewModel.onOverlayDoubleTap() },
                onMinimizeToggle = onMinimizeToggle,
                onLayout = { onLayout(it, location) },
            )
            return@Box
        }
        Column(
            modifier = Modifier
                .wrapContentSize()
                .onSizeChanged { onLayout(it, location) }
                .offset { IntOffset(0, slideY) },
            horizontalAlignment = Alignment.CenterHorizontally
        ) {

            when (location) {
                OverlayLocation.Bottom -> {
                    timer()
                    mainContent()
                }
                else -> {
                    mainContent()

                    timer()
                }
            }
        }
    }

}

@Composable
@OptIn(ExperimentalComposeUiApi::class)
internal fun overlayDragModifier(dialog: OverlayDialogViewModel, onDragFinished: () -> Unit): Modifier {
    // Android's raw coordinates stay under the finger while the overlay window moves or resizes.
    // Keep them outside Compose state: pointer samples do not need to recompose the overlay.
    val finger = remember { android.graphics.PointF() }
    val overlayView = LocalView.current
    return Modifier.motionEventSpy { event ->
        if (event.pointerCount == 1) finger.set(event.rawX, event.rawY) else finger.set(Float.NaN, Float.NaN)
    }.pointerInput(dialog) {
        var previousX = Float.NaN
        var previousY = Float.NaN
        val windowAt = IntArray(2)
        var verticalDragOffset = 0f
        detectDragGestures(onDragStart = {
            previousX = Float.NaN
            verticalDragOffset = 0f
        }, onDrag = { change, offset ->
            // Use Compose's over-slop delta for the first sample and its active pointer for multi-touch.
            val hasPrevious = previousX.isFinite() && finger.x.isFinite()
            val dx = if (hasPrevious) finger.x - previousX else offset.x
            val dy = if (hasPrevious) finger.y - previousY else offset.y
            previousX = finger.x
            previousY = finger.y
            change.consume()
            if (dialog.dialogLocation.value.isSide) {
                dialog.processSideDrag(dx, dy)
                verticalDragOffset = 0f
            } else {
                val fingerScreenX = if (finger.x.isFinite()) finger.x else {
                    overlayView.getLocationOnScreen(windowAt)
                    change.position.x + windowAt[0]
                }
                dialog.processHorizontalDrag(dx)
                dialog.processFingerAtEdge(fingerScreenX)
                verticalDragOffset = dialog.processVerticalDrag(verticalDragOffset + dy)
            }
        }, onDragEnd = {
            verticalDragOffset = 0f
            onDragFinished()
        }, onDragCancel = {
            verticalDragOffset = 0f
            onDragFinished()
        })
    }
}
