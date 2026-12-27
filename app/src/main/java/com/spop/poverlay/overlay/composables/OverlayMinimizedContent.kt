package com.spop.poverlay.overlay.composables

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.Image
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.Icon
import androidx.compose.material.Text
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Settings
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Color.Companion.White
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.spop.poverlay.R
import com.spop.poverlay.overlay.BackgroundColorDefault
import com.spop.poverlay.overlay.OverlayLocation


@Composable
fun OverlayMinimizedContent(
    isMinimized: Boolean,
    showTimerWhenMinimized: Boolean,
    location: OverlayLocation,
    isTread: Boolean,
    powerLabel: String,
    cadenceLabel: String,
    speedLabel: String,
    resistanceLabel: String,
    inclineLabel: String,
    heartRateLabel: String,
    caloriesLabel: State<String>?,
    showPowerField: Boolean,
    showCadenceField: Boolean,
    showResistanceField: Boolean,
    showInclineField: Boolean,
    showSpeedField: Boolean = true,
    showHeartRateField: Boolean = true,
    /** The flywheel temperature chip's text, when switched on in settings (null text: the bike isn't reporting power). */
    flywheelLabel: kotlinx.coroutines.flow.Flow<String?>? = null,
    rampLabel: String? = null,
    onRampTap: () -> Unit = {},
    heartRateColor: Color,
    contentAlpha: Float,
    timerLabel: String,
    timerPaused: Boolean,
    onTap: () -> Unit,
    onLongPress: () -> Unit,
    onOpenSettings: () -> Unit,
    onMinimizeToggle: () -> Unit,
    onLayout: (IntSize) -> Unit,
    emulationLabel: String? = null,
    powerComparison: String? = null,
    powerSourceLabel: String? = null,
    powerZone: Int? = null,
    statusChip: @Composable () -> Unit = {},
) {
    val backgroundShape = if (isMinimized) {
        RoundedCornerShape(8.dp)
    } else {
        when (location) {
            OverlayLocation.Top -> RoundedCornerShape(bottomStart = 8.dp, bottomEnd = 8.dp)
            OverlayLocation.Bottom -> RoundedCornerShape(topStart = 8.dp, topEnd = 8.dp)
            // A docked column draws OverlaySideContent instead of this bar.
            OverlayLocation.Left, OverlayLocation.Right -> RoundedCornerShape(8.dp)
        }
    }
    val expandedVerticalPadding = if (isMinimized) {
        1.dp
    } else {
        0.dp
    }
    val size = remember { mutableStateOf(IntSize.Zero) }

    Row(
        modifier = Modifier
            .alpha(contentAlpha)
            .wrapContentSize().onSizeChanged {
                if (it.width != size.value.width || it.height != size.value.height) {
                    size.value = it
                    onLayout(size.value)
                }
            }
            .padding(vertical = expandedVerticalPadding)
            .background(
                color = BackgroundColorDefault,
                shape = backgroundShape,
            )
            .padding(horizontal = 2.dp)
            .padding(top = 1.dp)
            .animateContentSize()
            .pointerInput(isMinimized) {
                detectTapGestures(
                    onTap = {
                        if (isMinimized) onMinimizeToggle() else onTap()
                    },
                    onLongPress = if (isMinimized) null else { _ -> onLongPress() }
                )
            },
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        BarButton(Icons.Filled.Settings, "Open settings", onOpenSettings)
        if (emulationLabel != null) Text("DEMO", color = Color(0xFFFFCC44), fontSize = 11.sp,
            modifier = Modifier.padding(end = 6.dp))
        // "Timer when minimized" off means off: the timer used to come back whenever the rider stopped pedaling
        // (and before the first pedal stroke), because a paused timer was always shown.
        if (!isMinimized || showTimerWhenMinimized) {
            OverlayClock(timerLabel, timerPaused, onTap, onLongPress, Modifier.widthIn(min = 80.dp))
        }

        if (rampLabel != null) {
            // Tap to step the ERG ramp speed mid-ride (opening settings would leave the ride).
            Spacer(modifier = Modifier.width(6.dp))
            val rampTap by androidx.compose.runtime.rememberUpdatedState(onRampTap)
            Text(
                rampLabel,
                color = Color(0xFF6EE7B7),
                fontSize = 13.sp,
                modifier = Modifier
                    .background(Color(0x5552728F), RoundedCornerShape(6.dp))
                    .pointerInput(Unit) { detectTapGestures(onTap = { rampTap() }) }
                    .padding(horizontal = 10.dp, vertical = 4.dp)
            )
        }
        if (flywheelLabel != null) FlywheelChip(flywheelLabel)
        statusChip()
        if (isMinimized) {
            if (showPowerField) {
                Spacer(modifier = Modifier.width(4.dp))
                OverlayTimerField(
                    modifier = Modifier.width(
                        (if (powerComparison == null) 58.dp else 90.dp) +
                            (if (powerZone == null) 0.dp else 24.dp)
                    ),
                    timerLabel = powerLabel,
                    secondaryLabel = powerComparison,
                    headerLabel = powerSourceLabel,
                    powerZone = powerZone,
                    iconDrawable = R.drawable.ic_power
                )
            }
            if (showCadenceField) {
                Spacer(modifier = Modifier.width(4.dp))
                OverlayTimerField(
                    modifier = Modifier.width(58.dp),
                    timerLabel = cadenceLabel,
                    iconDrawable = R.drawable.ic_cadence
                )
            }
            if (showResistanceField) {
                Spacer(modifier = Modifier.width(4.dp))
                OverlayTimerField(
                    modifier = Modifier.width(58.dp),
                    timerLabel = resistanceLabel,
                    iconDrawable = R.drawable.ic_resistance
                )
            }
            // Reuses ic_speed for incline until a dedicated incline drawable is
            // added, matching the main content's incline card.
            val speedField = @Composable {
                Spacer(modifier = Modifier.width(4.dp))
                OverlayTimerField(
                    modifier = Modifier.width(58.dp),
                    timerLabel = speedLabel,
                    iconDrawable = R.drawable.ic_speed
                )
            }
            val inclineField = @Composable {
                Spacer(modifier = Modifier.width(4.dp))
                OverlayTimerField(
                    modifier = Modifier.width(58.dp),
                    timerLabel = inclineLabel,
                    iconDrawable = R.drawable.ic_speed
                )
            }
            if (isTread) {
                // Mirror the expanded HUD's left-to-right sense: incline before speed.
                if (showInclineField) {
                    inclineField()
                }
                if (showSpeedField) speedField()
            } else {
                if (showSpeedField) speedField()
            }
            if (showHeartRateField) {
                Spacer(modifier = Modifier.width(4.dp))
                OverlayTimerField(
                    modifier = Modifier.width(58.dp),
                    timerLabel = heartRateLabel,
                    iconDrawable = R.drawable.ic_hrm,
                    textColor = heartRateColor
                )
            }
            if (caloriesLabel != null) {
                Spacer(modifier = Modifier.width(4.dp))
                OverlayTimerField(
                    modifier = Modifier.width(68.dp), // Leave room for four digits beside the icon.
                    timerLabel = caloriesLabel.value,
                    iconDrawable = R.drawable.ic_calories
                )
            }
        }
        BarButton(
            icon = if (isMinimized) {
                when (location) {
                    OverlayLocation.Bottom -> Icons.Filled.KeyboardArrowUp
                    else -> Icons.Filled.KeyboardArrowDown
                }
            } else {
                when (location) {
                    OverlayLocation.Bottom -> Icons.Filled.KeyboardArrowDown
                    else -> Icons.Filled.KeyboardArrowUp
                }
            },
            contentDescription = if (isMinimized) "Expand" else "Minimize",
            onClick = onMinimizeToggle,
        )
    }
}

@Composable
private fun BarButton(icon: ImageVector, contentDescription: String, onClick: () -> Unit) {
    Box(
        Modifier.size(width = 48.dp, height = 32.dp).clickable(role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, contentDescription, Modifier.size(24.dp), tint = White)
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun OverlayClock(
    label: String, paused: Boolean, onTap: () -> Unit, onLongPress: () -> Unit, modifier: Modifier = Modifier,
) {
    Row(
        modifier.heightIn(min = 32.dp)
            .semantics { stateDescription = if (paused) "Paused" else "Running" }
            .combinedClickable(role = Role.Button, onClickLabel = if (paused) "Resume timer" else "Pause timer",
                onLongClickLabel = "Reset timer", onLongClick = onLongPress, onClick = onTap),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally),
    ) {
        Text(label, color = White, fontSize = 18.sp, maxLines = 1)
        Image(painterResource(if (paused) R.drawable.ic_timer_paused else R.drawable.ic_timer),
            contentDescription = null, modifier = Modifier.size(16.dp))
    }
}

@Composable
private fun OverlayTimerField(
    modifier: Modifier,
    timerLabel: String,
    iconDrawable: Int,
    textColor: Color = White,
    secondaryLabel: String? = null,
    headerLabel: String? = null,
    powerZone: Int? = null,
) {
    Column(modifier = modifier, horizontalAlignment = Alignment.CenterHorizontally) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .wrapContentHeight(),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Image(
            modifier = Modifier
                .requiredHeight(20.dp)
                .requiredWidth(16.dp)
                .align(Alignment.CenterVertically)
                .padding(vertical = 4.dp),
            painter = painterResource(id = iconDrawable),
            contentDescription = null,
        )
        Text(
            timerLabel,
            color = textColor,
            fontSize = 19.sp,
            textAlign = TextAlign.Center,
            modifier = Modifier
                .weight(1f)
        )
        if (powerZone != null) {
            CollapsedPowerZoneLabel(powerZone, Modifier.align(Alignment.CenterVertically))
        }
    }
    if (headerLabel != null) Text(headerLabel, color = Color.White, fontSize = 11.sp, maxLines = 1)
    if (secondaryLabel != null) Text(secondaryLabel, color = Color.LightGray, fontSize = 11.sp, maxLines = 1)
    }
}

/** Estimate, read-only. Collects its own flow so a temperature change redraws the chip alone. */
@Composable
internal fun FlywheelChip(label: kotlinx.coroutines.flow.Flow<String?>, leadingSpace: Boolean = true) {
    val text = label.collectAsState(initial = null).value ?: return
    if (leadingSpace) Spacer(modifier = Modifier.width(6.dp))
    Text(
        text,
        color = Color(0xFFFFC078),
        fontSize = 13.sp,
        modifier = Modifier
            .background(Color(0x40845A2B), RoundedCornerShape(6.dp))
            .padding(horizontal = 10.dp, vertical = 4.dp)
    )
}
