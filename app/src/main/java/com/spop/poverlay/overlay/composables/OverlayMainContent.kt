package com.spop.poverlay.overlay.composables

// import androidx.compose.material.Text
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import com.spop.poverlay.R
import com.spop.poverlay.overlay.MetricType
import com.spop.poverlay.overlay.PowerChartFullWidth
import com.spop.poverlay.overlay.PowerChartShrunkWidth
import com.spop.poverlay.overlay.StatCard
import com.spop.poverlay.overlay.StatCardWidth
import androidx.compose.ui.graphics.Color
import com.spop.poverlay.ui.theme.LocalAppearance
import com.spop.poverlay.ui.theme.MetricCadenceColor
import com.spop.poverlay.ui.theme.MetricCalorieColor
import com.spop.poverlay.ui.theme.MetricHeartRateColor
import com.spop.poverlay.ui.theme.MetricInclineColor
import com.spop.poverlay.ui.theme.MetricPowerColor
import com.spop.poverlay.ui.theme.MetricResistanceColor
import com.spop.poverlay.ui.theme.MetricSpeedColor
import com.spop.poverlay.util.LineChart
import com.spop.poverlay.util.livechart.ZoneBand

@Composable
fun OverlayMainContent(
        modifier: Modifier,
        rowAlignment: Alignment.Vertical,
        isTread: Boolean,
        power: String,
        rpm: String,
        currentGraph: List<Float>,
        selectedMetric: MetricType,
        resistance: String,
        speed: String,
        speedLabel: String,
        heartRate: String,
        heartRateColor: Color,
        heartRateZoneBands: List<ZoneBand>?,
        calories: State<String>?,
        pauseChart: Boolean,
        maxPower: String,
        maxCadence: String,
        maxResistance: String,
        maxSpeed: String,
        maxPowerValue: Float,
        maxCadenceValue: Float,
        maxResistanceValue: Float,
        maxSpeedValue: Float,
        totalEnergy: String,
        totalDistance: String,
        distanceUnit: String,
        avgCadence: String,
        avgResistance: String,
        maxHeartRate: String,
        avgHeartRate: String,
        showHeartRateCard: Boolean,
        incline: String,
        showInclineCard: Boolean,
        showPowerCard: Boolean,
        showCadenceCard: Boolean,
        showResistanceCard: Boolean,
        onMetricSelected: (MetricType) -> Unit,
        onSpeedUnitClicked: () -> Unit,
        onChartClicked: () -> Unit,
        // Hoisted so the setting survives the content being dropped while minimized.
        shrinkChart: Boolean,
        onShrinkChartToggled: () -> Unit,
        // Settings › Show on the overlay: off hides the card (power, cadence, resistance, incline and
        // heart rate come in already combined with what the machine has).
        showSpeedCard: Boolean = true,
        showChart: Boolean = true,
        powerComparison: String? = null,
        powerSourceLabel: String = if (powerComparison != null) "External" else "Power"
) {

    // Dark red otherwise desaturates to nearly the same grey as the background.
    val resistanceColor = if (LocalAppearance.current.greyscale) Color.LightGray else MetricResistanceColor
    val chartColor =
            when (selectedMetric) {
                MetricType.POWER -> MetricPowerColor
                MetricType.CADENCE -> MetricCadenceColor
                MetricType.RESISTANCE -> resistanceColor
                MetricType.SPEED -> MetricSpeedColor
                MetricType.HEART_RATE -> MetricHeartRateColor
                MetricType.INCLINE -> MetricInclineColor
            }

    // Define minimum thresholds to prevent chart from getting too compressed at low values
    // Use session max if higher than threshold, otherwise use threshold
    val chartMaxValue =
            when (selectedMetric) {
                MetricType.POWER -> maxOf(250f, maxPowerValue)
                MetricType.CADENCE -> maxOf(160f, maxCadenceValue)
                MetricType.RESISTANCE -> maxOf(100f, maxResistanceValue)
                MetricType.SPEED -> maxOf(40f, maxSpeedValue)
                MetricType.HEART_RATE -> 220f
                MetricType.INCLINE -> 15f
            }

    val statCardModifier = Modifier.requiredWidth(StatCardWidth)

    // The live chart plots the currently-selected metric. Long-press shrinks it.
    // Shared between the bike and tread layouts so the tap-to-select behavior and
    // shrink state are identical in both.
    val chart = @Composable {
        val chartWidth =
                if (shrinkChart) {
                    PowerChartShrunkWidth
                } else {
                    PowerChartFullWidth
                }
        val chartPadding =
                if (shrinkChart) {
                    15.dp
                } else {
                    8.dp
                }

        Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier =
                        Modifier.pointerInput(Unit) {
                            detectTapGestures(
                                    onTap = { onChartClicked() },
                                    onLongPress = { onShrinkChartToggled() }
                            )
                        }
        ) {
            LineChart(
                    data = currentGraph,
                    maxValue = chartMaxValue,
                    pauseChart = pauseChart,
                    modifier =
                            Modifier.requiredWidth(chartWidth)
                                    .requiredHeight(90.dp)
                                    .padding(horizontal = chartPadding),
                    fillColor = if (selectedMetric == MetricType.HEART_RATE) Color.Transparent
                               else chartColor.copy(alpha = 0.6f),
                    lineColor = if (selectedMetric == MetricType.HEART_RATE) Color.White
                                else chartColor,
                    zoneBands = if (selectedMetric == MetricType.HEART_RATE) heartRateZoneBands else null,
            )
        }
    }

    val powerCard = @Composable {
        StatCard(
                name = powerSourceLabel,
                value = power,
                secondaryValue = powerComparison,
                unit = "watts",
                modifier = statCardModifier,
                iconDrawable = R.drawable.ic_power,
                maxValue = maxPower,
                totalValue = totalEnergy,
                totalUnit = "kJ",
                color = MetricPowerColor,
                onClick = { onMetricSelected(MetricType.POWER) }
        )
    }

    val cadenceCard = @Composable {
        StatCard(
                name = "Cadence",
                value = rpm,
                unit = "rpm",
                modifier = statCardModifier,
                iconDrawable = R.drawable.ic_cadence,
                maxValue = maxCadence,
                totalValue = avgCadence,
                totalUnit = "avg",
                color = MetricCadenceColor,
                onClick = { onMetricSelected(MetricType.CADENCE) }
        )
    }

    val resistanceCard = @Composable {
        StatCard(
                name = "Resistance",
                value = resistance,
                unit = "%",
                modifier = statCardModifier,
                iconDrawable = R.drawable.ic_resistance,
                maxValue = maxResistance,
                totalValue = avgResistance,
                totalUnit = "avg",
                color = resistanceColor,
                onClick = { onMetricSelected(MetricType.RESISTANCE) }
        )
    }

    val speedCard = @Composable {
        StatCard(
                name = "Speed",
                value = speed,
                unit = speedLabel,
                modifier = statCardModifier,
                iconDrawable = R.drawable.ic_speed,
                maxValue = maxSpeed,
                totalValue = totalDistance,
                totalUnit = distanceUnit,
                color = MetricSpeedColor,
                onClick = { onMetricSelected(MetricType.SPEED) },
                onUnitClick = onSpeedUnitClicked
        )
    }

    val inclineCard = @Composable {
        // Placeholder icon: reuses ic_speed until a dedicated incline/slope
        // drawable is added (follow-up).
        StatCard(
                name = "Incline",
                value = incline,
                unit = "%",
                modifier = statCardModifier,
                iconDrawable = R.drawable.ic_speed,
                maxValue = "",
                color = MetricInclineColor,
                onClick = { onMetricSelected(MetricType.INCLINE) }
        )
    }

    val heartRateCard = @Composable {
        StatCard(
                name = "Heart Rate",
                value = heartRate,
                unit = "bpm",
                modifier = statCardModifier,
                iconDrawable = R.drawable.ic_hrm,
                maxValue = maxHeartRate,
                totalValue = avgHeartRate,
                totalUnit = "avg",
                color = heartRateColor,
                onClick = { onMetricSelected(MetricType.HEART_RATE) }
        )
    }

    val caloriesCard = @Composable {
        if (calories != null) StatCard(
                "Calories",
                calories.value,
                color = MetricCalorieColor,
                unit = "kcal",
                maxValue = "",
                modifier = statCardModifier,
                iconDrawable = R.drawable.ic_calories
        )
    }

    Row(
            modifier = modifier,
            verticalAlignment = rowAlignment,
            horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        if (isTread) {
            // Mirror the Peloton Tread's physical controls: incline on the left,
            // the live graph in the middle, speed on the right. Cycling-based
            // calorie estimates do not apply to a treadmill.
            if (showInclineCard) {
                inclineCard()
            }
            if (showChart) chart()
            if (showSpeedCard) speedCard()
            if (showHeartRateCard) {
                heartRateCard()
            }
        } else {
            // Bike layout: unchanged.
            if (showPowerCard) {
                powerCard()
            }
            if (showCadenceCard) {
                cadenceCard()
            }
            if (showChart) chart()
            if (showResistanceCard) {
                resistanceCard()
            }
            if (showSpeedCard) speedCard()
            if (showHeartRateCard) {
                heartRateCard()
            }
            caloriesCard()
        }
    }
}
