package com.spop.poverlay

import android.app.Activity
import com.spop.poverlay.ui.components.GrupettoTabs
import com.spop.poverlay.ui.components.SavedSensorList
import com.spop.poverlay.ui.components.SensorPickerScanEffect
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll

import com.spop.poverlay.releases.AboutUpdates
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.foundation.layout.*
import androidx.compose.material.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AddCircle
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Info
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import android.view.ViewTreeObserver
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.spop.poverlay.sensor.heartrate.HeartRateDevice
import com.spop.poverlay.sensor.heartrate.HeartRateManager
import com.spop.poverlay.sensor.discovery.BikeDiscoveryPanel
import com.spop.poverlay.sensor.discovery.GenerateReportButton
import com.spop.poverlay.sensor.interfaces.EquipmentStatus
import com.spop.poverlay.sensor.interfaces.EquipmentProvider
import org.afferfree.AuroraAdjustments
import com.spop.poverlay.sensor.power.PowerDisplay
import com.spop.poverlay.sensor.power.DisplayPowerSource
import com.spop.poverlay.sensor.tread.treadPower
import com.spop.poverlay.ui.theme.LocalAppearance
import com.spop.poverlay.ui.theme.greyscale
import kotlinx.coroutines.flow.StateFlow
import org.afferfree.TreadMetrics
import kotlin.math.max
import kotlin.math.roundToInt

private data class UiScale(
                val value: Float
) {
        fun sp(base: Float) = max(base * value, 16f).sp
        fun dp(base: Float) = (base * value).dp
}

@Composable
fun ConfigurationPage(viewModel: ConfigurationViewModel) {
    val permission by viewModel.showPermissionInfo
    val release by viewModel.latestRelease
    val timer by viewModel.showTimerWhenMinimized.collectAsStateWithLifecycle()
    val overlayItems by viewModel.overlayItems.collectAsStateWithLifecycle()
    val ble by viewModel.bleTxEnabled.collectAsStateWithLifecycle()
    val dircon by viewModel.dirConEnabled.collectAsStateWithLifecycle()
    val dirconStatus by viewModel.dirConStatus.collectAsStateWithLifecycle()
    val appConnected by viewModel.appConnected.collectAsStateWithLifecycle(initialValue = false)
    val ant by viewModel.antPlusTxEnabled.collectAsStateWithLifecycle()
    val antLabel = if (viewModel.fitnessEquipmentSupported) "ANT+ sensors & trainer" else "ANT+ broadcast"
    val running by viewModel.isOverlayRunning.collectAsStateWithLifecycle()
    val background by viewModel.backgroundLocationGranted.collectAsStateWithLifecycle()
    val hr by viewModel.hrConnectedDevice.collectAsStateWithLifecycle()
    val discovered by viewModel.hrDiscoveredDevices.collectAsStateWithLifecycle()
    val saved by viewModel.hrSavedDevices.collectAsStateWithLifecycle()
    val scanning by viewModel.hrIsScanning.collectAsStateWithLifecycle()
    val match by viewModel.hrMatchByName.collectAsStateWithLifecycle()
    val bike by viewModel.bikeControlState.collectAsStateWithLifecycle()
    val showShifters by viewModel.showShifters.collectAsStateWithLifecycle()
    val shifterInset by viewModel.shifterInset.collectAsStateWithLifecycle()
    val displayedPower by viewModel.livePowerDisplay.collectAsStateWithLifecycle(initialValue = PowerDisplay(Float.NaN))
    val watts = displayedPower.watts
    val cadence by viewModel.liveCadence.collectAsStateWithLifecycle(initialValue = Float.NaN)
    val resistance by viewModel.liveResistance.collectAsStateWithLifecycle(initialValue = Float.NaN)
    val speed by viewModel.liveSpeed.collectAsStateWithLifecycle(initialValue = Float.NaN)
    val incline by viewModel.liveIncline.collectAsStateWithLifecycle(initialValue = Float.NaN)
    val bpm by HeartRateManager.heartRate.collectAsStateWithLifecycle()
    val heartStatus by HeartRateManager.status.collectAsStateWithLifecycle()
    val powerStatus by viewModel.powerMeterStatus.collectAsStateWithLifecycle()
    val equipmentState = viewModel.equipmentStatus.collectAsStateWithLifecycle()
    val equipment by equipmentState
    val diagnosticsOnly = viewModel.diagnosticsOnly
    val meter by viewModel.powerMeterDevice.collectAsStateWithLifecycle()
    val externalWatts by viewModel.powerMeterReading.collectAsStateWithLifecycle()
    val grupettoTable by viewModel.grupettoCalibrationState.collectAsStateWithLifecycle()
    var dialog by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf<String?>(null) }
    // Basic settings by default; Advanced holds the rest, one section per page.
    var advanced by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(diagnosticsOnly) }
    // The bike's Back gesture or button leaves Advanced for Basic, rather than leaving settings altogether.
    androidx.activity.compose.BackHandler(enabled = advanced) { advanced = false }
    var section by androidx.compose.runtime.saveable.rememberSaveable {
        mutableStateOf(if (diagnosticsOnly) "diagnostics" else "trainer")
    }
    androidx.compose.runtime.LaunchedEffect(dialog) {
        if (dialog == "grupetto-calibration") viewModel.showCalibrationTable()
    }
    androidx.compose.runtime.LaunchedEffect(viewModel.showCalibration.value) {
        if (viewModel.showCalibration.value) { viewModel.showCalibrationTable(); dialog = "grupetto-calibration"; viewModel.showCalibration.value = false }
    }
    androidx.compose.runtime.LaunchedEffect(viewModel.showGuidedCalibration.value) {
        if (viewModel.showGuidedCalibration.value) { dialog = "calibration"; viewModel.showGuidedCalibration.value = false }
    }
    var previewShifters by remember { mutableStateOf(false) }
    var developerTaps by remember { mutableStateOf(0) }
    var lastDeveloperTap by remember { mutableStateOf(0L) }
    Box(Modifier.fillMaxSize().padding(16.dp)) {
        if (permission) {
            Column(Modifier.align(Alignment.Center)) {
                PermissionPage(viewModel::onGrantPermissionClicked, UiScale(.7f))
            }
        } else {
            BikePlusUsbPrompt(equipment) { viewModel.requestUsbAccess(automatic = true) }
            Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("Grupetto", fontSize = 30.sp, fontWeight = FontWeight.Bold)
                            Text("  /  RIDE CONSOLE", color = Color(0xFF34D399), fontSize = 11.sp, letterSpacing = 1.sp)
                            bike.externalControl?.let {
                                Spacer(Modifier.width(12.dp))
                                ExternalControlFlag(it)
                            }
                        }
                        Text(viewModel.emulatedModel?.let { "${it.label} emulation · Simulated data · Radios off" }
                            ?: equipment?.let {
                                if (it.usbPermissionFor != null && !it.needsBikePlusUsb) "Grant USB access in Diagnostics" else it.message
                            }
                            ?: "Your ride, connected", color = Color(0xFF9EAEC0), fontSize = 14.sp,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    // Show/hide the metrics overlay while staying on settings; Close/Ride hides settings.
                    if (!running) {
                        if (!diagnosticsOnly) Button(viewModel::startOverlay, Modifier.heightIn(min = 48.dp)) { Text("Show metrics") }
                        // Out of settings without quitting anything.
                        OutlinedButton(viewModel::onRideClicked, Modifier.heightIn(min = 48.dp).padding(start = 12.dp)) { Text("Close") }
                    } else {
                        OutlinedButton(viewModel::stopOverlay, Modifier.heightIn(min = 48.dp).padding(end = 12.dp)) {
                            Text("Hide metrics")
                        }
                        if (advanced) OutlinedButton(viewModel::onStartServiceClicked, Modifier.heightIn(min = 48.dp).padding(end = 12.dp)) {
                            Text("Restart overlay")
                        }
                        Button(viewModel::onRideClicked, Modifier.heightIn(min = 48.dp)) { Text("Ride (hide settings)") }
                    }
                    // Quitting drops the overlay, ERG and every app's connection: name it fully and ask first.
                    TextButton({ dialog = "quit" }, Modifier.padding(start = 12.dp)) { Text("Quit Grupetto") }
                }
                if (viewModel.liveAurora) {
                    if (equipment?.treadMetrics == true) {
                        WorkoutTreadMetrics(checkNotNull(viewModel.treadMetrics))
                    } else AuroraMetrics(equipment?.connected == true, speed, incline, watts,
                        equipment.takeUnless { viewModel.changingService.value })
                } else if (!diagnosticsOnly) Row(Modifier.fillMaxWidth().height(58.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (viewModel.isTread) {
                        LiveMetric("SPEED", displayMetric(speed, 1), "mph", Color(0xFF60A5FA), Modifier.weight(1f))
                        LiveMetric("INCLINE", displayMetric(incline, 1), "%", Color(0xFF34D399), Modifier.weight(1f))
                    } else {
                        LiveMetric(if (displayedPower.source == DisplayPowerSource.Corrected) "CORRECTED" else "POWER",
                            displayMetric(watts), "W", Color(0xFFFBBF24), Modifier.weight(1f))
                        LiveMetric("CADENCE", displayMetric(cadence), "rpm", Color(0xFF34D399), Modifier.weight(1f))
                        LiveMetric("RESISTANCE", displayMetric(resistance), "%", Color(0xFF60A5FA), Modifier.weight(1f))
                    }
                    LiveMetric("HEART RATE", bpm?.toString() ?: "—", "bpm", Color(0xFFFB7185), Modifier.weight(1f))
                }
                if (advanced) {
                    // One page per section, chosen on the left; everything Basic already has stays on Basic.
                    val sections = listOfNotNull(
                        ("trainer" to "Trainer tuning").takeIf { bike.connected },
                        ("power" to "Power & calibration").takeUnless { diagnosticsOnly },
                        ("heart" to "Heart rate").takeUnless { diagnosticsOnly },
                        ("connections" to "Connections").takeUnless { diagnosticsOnly },
                        ("overlay" to "Overlay & startup").takeUnless { diagnosticsOnly },
                        "appearance" to "Appearance",
                        ("shifters" to "Shift buttons").takeIf { bike.connected },
                        "diagnostics" to "Diagnostics",
                        "about" to "About & updates",
                    )
                    val current = sections.firstOrNull { it.first == section } ?: sections.first()
                    Row(Modifier.weight(2f), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Column(Modifier.width(220.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            // The way back, where the eye goes first: above the sections (the header's small
                            // "Basic settings" was easy to miss, and with the overlay running it could be crowded out).
                            OutlinedButton({ advanced = false }, Modifier.fillMaxWidth().heightIn(min = 48.dp),
                                shape = androidx.compose.foundation.shape.RoundedCornerShape(10.dp)) {
                                Text("‹  Back to basic settings", Modifier.fillMaxWidth(), fontSize = 15.sp)
                            }
                            sections.forEach { (key, label) ->
                                val selected = key == current.first
                                TextButton({ section = key }, Modifier.fillMaxWidth().heightIn(min = 48.dp),
                                    shape = androidx.compose.foundation.shape.RoundedCornerShape(10.dp),
                                    colors = ButtonDefaults.textButtonColors(
                                        backgroundColor = if (selected) Color(0xFF223142) else Color.Transparent,
                                        contentColor = if (selected) Color(0xFFE6EDF5) else Color(0xFFB4C2D1))) {
                                    Text(label, Modifier.fillMaxWidth(), fontSize = 15.sp,
                                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal)
                                }
                            }
                        }
                        SettingsTile(current.second, Modifier.weight(1f).fillMaxHeight(), Color(0xFFFBBF24),
                            action = {
                                if (current.first == "diagnostics") GenerateReportButton {
                                    val readings = if (viewModel.liveAurora)
                                        "${displayMetric(speed, 1)} mph (provisional) · ${displayMetric(incline, 1)}% · ${displayMetric(watts)} W (estimated)"
                                    else if (viewModel.isTread)
                                        "${displayMetric(speed, 1)} mph · ${displayMetric(incline, 1)}% incline"
                                    else "${displayMetric(displayedPower.nativeWatts)} W · ${displayMetric(cadence)} rpm · ${displayMetric(resistance)}%"
                                    viewModel.generateBikeReport(readings)
                                }
                            }) {
                            val scroll = key(current.first) { rememberScrollState() }
                            Column(Modifier.verticalScroll(scroll), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                when (current.first) {
                                    "trainer" -> {
                                        Text("A connected training app sets the mode by itself. Pick one here only to ride without an app; the sliders change how it feels.",
                                            fontSize = 13.sp, color = Color(0xFF9EAEC0))
                                        TrainerControls(bike, viewModel::startErg, viewModel::startSimulation,
                                            viewModel::stopBikeControl, viewModel::setBikeResistance, viewModel::setBikeTuning)
                                    }
                                    "power" -> {
                                        CalibrationSensorSummary(
                                            displayedPower.source == DisplayPowerSource.Corrected, grupettoTable.recording, meter?.let { it.name ?: it.address },
                                            externalWatts?.let { "${it.watts.coerceAtLeast(0)} W" } ?: "—", powerStatus)
                                        Text(when (displayedPower.source) {
                                            DisplayPowerSource.Corrected -> "Displayed power: Grupetto calibration"
                                            DisplayPowerSource.Pedals -> "Displayed power: external meter"
                                            DisplayPowerSource.Bike -> "Displayed power: built-in sensors"
                                            DisplayPowerSource.Unavailable -> "Waiting for power readings"
                                        }, fontSize = 13.sp, color = Color(0xFF9EAEC0))
                                        if (!viewModel.isTread) PowerZoneSettings(viewModel)
                                        TileActionButton("Pair & manage power meters", { dialog = "power" })
                                        if (viewModel.calibrationSupported) {
                                            TileActionButton("Calibrate using power pedals", { viewModel.showCalibrationTable(); dialog = "grupetto-calibration" })
                                        }
                                        Text("Broadcast power matches the large overlay number. Pedals supply ERG feedback. Changing or losing the ERG power source stops ERG until restarted.",
                                            fontSize = 13.sp, color = Color(0xFF9EAEC0))
                                    }
                                    "heart" -> {
                                        SensorSummary("Heart rate", hr?.let { it.name ?: it.address } ?: "Not connected",
                                            bpm?.let { "$it bpm" } ?: "—", Color(0xFFFB7185), heartStatus)
                                        TileActionButton("Heart-rate monitors & zones", { dialog = "heart" })
                                    }
                                    "connections" -> {
                                        SettingSwitch("Bluetooth FTMS", ble, viewModel::onBleTxEnabledClicked)
                                        ConnectionSummary("Bluetooth", if (viewModel.isPreview) "Preview" else if (ble) "On · Grupetto" else "Off", ble)
                                        SettingSwitch("Network / DirCon", dircon, viewModel::onDirConEnabledClicked)
                                        ConnectionSummary("Network", when {
                                            viewModel.isPreview -> "Preview"
                                            !dircon -> "Off"
                                            dirconStatus == com.spop.poverlay.dircon.DirConStatus.Listening -> "On · DirCon"
                                            dirconStatus == com.spop.poverlay.dircon.DirConStatus.Starting -> "Starting…"
                                            dirconStatus == com.spop.poverlay.dircon.DirConStatus.Failed -> "Unavailable · check connection"
                                            else -> "Not running"
                                        }, dircon && dirconStatus == com.spop.poverlay.dircon.DirConStatus.Listening)
                                        Text("Bluetooth name: Grupetto", fontSize = 14.sp, color = Color(0xFF9EAEC0))
                                        if (viewModel.antPlusSupported) {
                                            Divider(Modifier.padding(vertical = 8.dp))
                                            SettingSwitch(antLabel, ant, viewModel::onAntPlusTxEnabledClicked)
                                            Text("ANT+ sensor IDs: power 1 · speed/cadence 2 · HR 3", fontSize = 14.sp)
                                            if (viewModel.fitnessEquipmentSupported) {
                                                Text("Pair indoor trainer 4 on your head unit to control the Bike+.", fontSize = 14.sp)
                                            }
                                        }
                                    }
                                    "overlay" -> {
                                        val boot by viewModel.autoStartOnBoot.collectAsStateWithLifecycle()
                                        val autoPause by viewModel.autoPauseTimer.collectAsStateWithLifecycle()
                                        val chipItems by viewModel.statusChipItems.collectAsStateWithLifecycle()
                                        // Keep the switches within reach even when the overlay is docked on the right.
                                        Row(Modifier.widthIn(max = 700.dp), horizontalArrangement = Arrangement.spacedBy(32.dp)) {
                                            SettingSwitch("Auto-pause timer", autoPause, viewModel::onAutoPauseTimerClicked,
                                                modifier = Modifier.weight(1f))
                                            SettingSwitch("Start with the tablet", boot, viewModel::onAutoStartOnBootClicked,
                                                modifier = Modifier.weight(1f))
                                        }
                                        if (boot && !background) Text("Allow location all the time in Android settings for sensor reconnection after boot.",
                                            fontSize = 12.sp, color = Color(0xFFFBBF24))
                                        Divider(Modifier.padding(vertical = 8.dp))
                                        StatusChipSettings(OverlayItem.StatusChip in overlayItems, chipItems,
                                            viewModel.antPlusSupported, viewModel::setStatusChipItem)
                                    }
                                    "appearance" -> AppearanceSettings(viewModel::setGreyscale, viewModel::setOverlayTransparency)
                                    "shifters" -> ShifterSettings(showShifters, shifterInset, viewModel::setShowShifters, viewModel::setShifterInset,
                                        onPreview = { previewShifters = it })
                                    "diagnostics" -> {
                                        val discovery = viewModel.discoveryState.collectAsStateWithLifecycle()
                                        BikeDiscoveryPanel(discovery, equipmentState, viewModel.isPreview, viewModel.isTread,
                                            viewModel.changingService.value, viewModel::changeBikeService, viewModel::requestUsbAccess,
                                            viewModel::discoverBikeServices, viewModel::cancelBikeDiscovery, viewModel::requestBikeDiscoveryReport)
                                    }
                                    else -> AboutUpdates(viewModel)
                                }
                            }
                        }
                    }
                } else {
                    BasicSettings(Modifier.weight(2f), viewModel.isTread, bike, appConnected, running, ble, dircon, ant,
                        viewModel.antPlusSupported, antLabel, timer, showShifters,
                        background,
                        overlayItems, OverlayItem.forDevice(viewModel.isTread, viewModel.calibrationSupported),
                        hr?.let { it.name ?: it.address }, bpm, meter?.let { it.name ?: it.address }, externalWatts?.watts,
                        equipment, watts.isFinite() || cadence.isFinite(), onRequestUsb = viewModel::requestUsbAccess,
                        onOverlayItem = viewModel::setOverlayItem, onTimer = viewModel::onShowTimerWhenMinimizedClicked,
                        onBackgroundLocation = viewModel::onAllowLocationAllTheTimeClicked,
                        onBle = viewModel::onBleTxEnabledClicked,
                        onDirCon = viewModel::onDirConEnabledClicked, onAnt = viewModel::onAntPlusTxEnabledClicked,
                        onShifters = viewModel::setShowShifters, onDialog = { dialog = it }, onAdvanced = { advanced = true }, onToggleOverlay = viewModel::toggleOverlay)
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("Grupetto ${BuildConfig.VERSION_NAME}", fontSize = 12.sp, color = Color(0xFF9EAEC0),
                        modifier = Modifier.weight(1f).clickable {
                            val now = android.os.SystemClock.elapsedRealtime()
                            developerTaps = if (now - lastDeveloperTap > 2000) 1 else developerTaps + 1
                            lastDeveloperTap = now
                            if (developerTaps >= 5) { developerTaps = 0; dialog = "developer" }
                        }.padding(vertical = 8.dp))
                    val updateAvailable = release?.isUpdateAvailable == true
                    TextButton(
                        onClick = { dialog = "about" },
                        modifier = Modifier.height(32.dp),
                        colors = if (updateAvailable) ButtonDefaults.textButtonColors(
                            backgroundColor = Color(0xFFFBBF24),
                            contentColor = Color.Black
                        ) else ButtonDefaults.textButtonColors(),
                        contentPadding = PaddingValues(horizontal = if (updateAvailable) 8.dp else 0.dp)
                    ) {
                        Text(if (updateAvailable) "New Version Available" else "About & updates", fontSize = 12.sp)
                    }
                    CoffeeLink(Modifier.padding(start = 8.dp))
                }
            }
        }
    }
    when (dialog) {
        "power" -> PowerMeterDialog(viewModel) { dialog = null }
        "grupetto-calibration" -> SettingsDialog("Calibrate using power pedals", { dialog = null }, compact = true) {
            val calibration by viewModel.calibrationState.collectAsStateWithLifecycle()
            val captureSettings by viewModel.calibrationCaptureSettings.collectAsStateWithLifecycle()
            val flywheelTemperature by viewModel.flywheelTemperature.collectAsStateWithLifecycle()
            val calibrationMeterReady by viewModel.calibrationMeterReady.collectAsStateWithLifecycle(initialValue = false)
            val livePosition by viewModel.liveCalibrationPosition.collectAsStateWithLifecycle(initialValue = null)
            Column {
                com.spop.poverlay.calibration.GrupettoCalibrationPanel(grupettoTable,
                    viewModel::recordGrupettoCalibration, viewModel::activateGrupettoCalibration, viewModel::clearGrupettoCalibration,
                    viewModel::startGuidedCalibration,
                    meterReady = calibrationMeterReady, capture = calibration,
                    metrics = com.spop.poverlay.calibration.CalibrationLiveMetrics(
                        displayedPower.nativeWatts.toDouble(), externalWatts?.watts?.toDouble(), cadence.toDouble(), resistance.toDouble(),
                        displayedPower.watts.toDouble().takeIf { displayedPower.source == DisplayPowerSource.Corrected }),
                    fileControls = {
                        com.spop.poverlay.calibration.CalibrationFileControls(
                            hasData = grupettoTable.count > 0 || grupettoTable.savedCount > 0,
                            canLoad = !grupettoTable.recording && !calibration.enabled,
                            export = viewModel::exportCalibrationBackup, load = viewModel::loadCalibrationBackup)
                    }, onManualEdit = { dialog = "manual-calibration" }, livePosition = livePosition,
                    captureSettings = captureSettings, onCaptureSettings = viewModel::setCalibrationCaptureSettings,
                    temperature = flywheelTemperature, onRoomTemperature = viewModel::setRoomTemperature,
                    onTemperatureUnit = viewModel::setTemperatureUnit,
                    onRefit = { dialog = "refit-calibration" })
            }
        }
        "refit-calibration" -> com.spop.poverlay.calibration.CalibrationRefitDialog(
            recording = grupettoTable.recording || viewModel.calibrationState.collectAsStateWithLifecycle().value.enabled,
            onPreview = viewModel::previewCalibrationRefit,
            onApply = viewModel::applyCalibrationRefit,
            onUndo = viewModel::undoCalibrationRefit,
            onClose = { dialog = "grupetto-calibration" })
        "manual-calibration" -> {
            val session = viewModel.manualCalibrationSession ?: (grupettoTable.displayTable ?: grupettoTable.table)?.let {
                com.spop.poverlay.calibration.CalibrationEditHistory(it).also { session -> viewModel.manualCalibrationSession = session }
            }
            if (session != null) com.spop.poverlay.calibration.CalibrationManualEditor(session.initial, grupettoTable.active,
                viewModel::saveManualCalibration, {
                    viewModel.manualCalibrationSession = null
                    dialog = "grupetto-calibration"
                }, session)
            else SettingsDialog("Manual editor", { dialog = "grupetto-calibration" }) {
                Text("Record at least one usable calibration effort to create an editable table.")
            }
        }
        "calibration" -> SettingsDialog("Calibrate using power pedals", { dialog = null }, compact = true) {
            val calibration by viewModel.calibrationState.collectAsStateWithLifecycle()
            val calibrationMeterReady by viewModel.calibrationMeterReady.collectAsStateWithLifecycle(initialValue = false)
            com.spop.poverlay.calibration.CalibrationPanel(calibration,
                { if (it) viewModel.startGuidedCalibration() else viewModel.recordGrupettoCalibration(false) }, viewModel::clearCalibrationCapture,
                viewModel::restCalibration, viewModel::easierCalibration,
                viewModel::skipCalibrationTarget, viewModel::selectCalibrationTarget,
                viewModel::harderCalibration, { viewModel.showCalibrationTable(); dialog = "grupetto-calibration" },
                localCalibration = grupettoTable, onLocalReview = { dialog = "grupetto-calibration" }, meterReady = calibrationMeterReady,
                liveMetrics = com.spop.poverlay.calibration.CalibrationLiveMetrics(
                    displayedPower.nativeWatts.toDouble(), externalWatts?.watts?.toDouble(), cadence.toDouble(), resistance.toDouble(),
                    displayedPower.watts.toDouble().takeIf { displayedPower.source == DisplayPowerSource.Corrected }))
        }
        "developer" -> SettingsDialog("Developer · Model emulation", { dialog = null }) {
            Text("Emulation uses simulated sensors and motor control. Broadcasts are disabled. Selecting a model restarts Grupetto.",
                fontSize = 14.sp, color = Color(0xFF9EAEC0))
            TextButton({ viewModel.emulateModel(null) }, Modifier.fillMaxWidth()) {
                Text(if (viewModel.emulatedModel == null) "✓ Detected hardware" else "Use detected hardware")
            }
            com.spop.poverlay.sensor.interfaces.EmulatedModel.values().forEach { model ->
                TextButton({ viewModel.emulateModel(model) }, Modifier.fillMaxWidth()) {
                    Text((if (viewModel.emulatedModel == model) "✓ " else "") + model.label)
                }
            }
        }
        "quit" -> AlertDialog(
            onDismissRequest = { dialog = null },
            // A short question: it stretched across the whole 24" screen. The platform's default dialog width (from the
            // app theme) is the full screen here, so turn it off and cap the width, as SettingsDialog does.
            modifier = Modifier.widthIn(max = 520.dp).greyscale(),
            properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false),
            title = { Text("Quit Grupetto?") },
            text = {
                Text("The overlay closes, ERG stops, and " +
                    (bike.externalControl?.let { "the app connected over $it loses the bike." } ?: "training apps lose the bike."))
            },
            confirmButton = { TextButton({ dialog = null; viewModel.onQuitClicked() }) { Text("Quit") } },
            dismissButton = { TextButton({ dialog = null }) { Text("Cancel") } }
        )
        "shifters" -> SettingsDialog("Shift buttons", { dialog = null }) {
            ShifterSettings(showShifters, shifterInset, viewModel::setShowShifters, viewModel::setShifterInset,
                onPreview = { previewShifters = it })
        }
        "heart" -> HeartRateManagerDialog(hr, discovered, saved, scanning, match,
            viewModel::startHeartRateDiscovery, viewModel::stopHeartRateDiscovery,
            viewModel::connectHeartRateDevice, viewModel::disconnectHeartRateDevice,
            viewModel::forgetHeartRateDevice, viewModel::setHrMatchByName) { dialog = null }
        "about" -> SettingsDialog("About Grupetto", { dialog = null }, scrollable = true) { AboutUpdates(viewModel) }
    }
    ShifterPositionPreview(bike.connected && previewShifters &&
        (dialog == "shifters" || (advanced && section == "shifters" && dialog == null)), shifterInset)
}

@Composable
private fun SettingsTile(title: String, modifier: Modifier, accent: Color = Color(0xFF34D399),
    action: @Composable () -> Unit = {}, content: @Composable ColumnScope.() -> Unit) {
    Card(modifier, shape = androidx.compose.foundation.shape.RoundedCornerShape(16.dp),
        backgroundColor = Color(0xFF19232F), border = androidx.compose.foundation.BorderStroke(1.dp, accent.copy(alpha = .25f)), elevation = 0.dp) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(title, Modifier.weight(1f), fontSize = 17.sp, lineHeight = 22.sp, color = accent, fontWeight = FontWeight.SemiBold)
                action()
            }
            Spacer(Modifier.height(6.dp))
            content()
        }
    }
}

@Composable
private fun TileActionButton(label: String, onClick: () -> Unit, modifier: Modifier = Modifier.fillMaxWidth()) {
    Button(onClick, modifier.height(48.dp),
        shape = androidx.compose.foundation.shape.RoundedCornerShape(10.dp),
        border = androidx.compose.foundation.BorderStroke(1.dp, Color(0xFF52728F)),
        colors = ButtonDefaults.buttonColors(backgroundColor = Color(0xFF2A4056), contentColor = Color(0xFFE6F3FF)),
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)) {
        Text(label, fontSize = 14.sp, lineHeight = 18.sp, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun SettingSwitch(label: String, checked: Boolean, onChange: (Boolean) -> Unit, enabled: Boolean = true,
    modifier: Modifier = Modifier) {
    Row(modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f), fontSize = 16.sp, color = if (enabled) Color.Unspecified else Color(0xFF6B7A8C))
        Switch(checked, onChange, Modifier.semantics { contentDescription = label }, enabled = enabled)
    }
}

@Composable
internal fun AppearanceSettings(onGreyscale: (Boolean) -> Unit, onTransparency: (Int) -> Unit) {
    val appearance = LocalAppearance.current
    SettingSwitch("Greyscale", appearance.greyscale, onGreyscale)
    Text("Show settings, ride metrics and shift buttons in shades of grey.",
        fontSize = 13.sp, color = Color(0xFF9EAEC0))
    Divider(Modifier.padding(vertical = 8.dp))
    val percent = appearance.overlayTransparency
    val step = 5
    // Feeding rounded values back to Slider mid-drag makes the thumb drift away
    // from the finger. Track the gesture continuously and only publish whole steps.
    var dragPosition by remember { mutableStateOf<Float?>(null) }
    SettingSlider("Overlay transparency", "$percent%", dragPosition ?: percent.toFloat(),
        0f..MaxOverlayTransparency.toFloat(), steps = MaxOverlayTransparency / step - 1,
        onFinished = { dragPosition = null }) {
        dragPosition = it
        onTransparency((it / step).roundToInt() * step)
    }
    Text("Increase transparency to see more of the app behind the overlay. This also affects shift buttons.",
        fontSize = 13.sp, lineHeight = 18.sp, color = Color(0xFF9EAEC0))
}

/** One line of text that shrinks (down to 10 sp) until it fits the width it is given. */
@Composable
private fun OneLineText(text: String, modifier: Modifier = Modifier, color: Color = Color.Unspecified, weight: FontWeight? = null) {
    var fontSize by remember(text) { mutableStateOf(14f) }
    Text(text, modifier, color = color, fontSize = fontSize.sp, fontWeight = weight, maxLines = 1, softWrap = false,
        onTextLayout = { if (it.didOverflowWidth && fontSize > 10f) fontSize -= 0.5f })
}

@Composable
private fun LocationPermissionButton(onAllow: () -> Unit) {
    Spacer(Modifier.height(8.dp))
    OutlinedButton(onAllow, Modifier.heightIn(min = 40.dp),
        shape = androidx.compose.foundation.shape.RoundedCornerShape(20.dp),
        border = androidx.compose.foundation.BorderStroke(1.dp, Color(0xFFFBBF24)),
        colors = ButtonDefaults.outlinedButtonColors(backgroundColor = Color.Transparent, contentColor = Color(0xFFFBBF24)),
        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp)) {
        Icon(Icons.Filled.Info, contentDescription = null, Modifier.size(18.dp))
        Spacer(Modifier.width(8.dp))
        OneLineText("Allow all the time location for reconnecting devices", weight = FontWeight.SemiBold)
    }
}

private fun displayMetric(value: Float, decimals: Int = 0): String =
    if (value.isFinite()) String.format(java.util.Locale.US, "%.$decimals" + "f", value) else "—"

@Composable
private fun LiveMetric(label: String, value: String, unit: String, accent: Color, modifier: Modifier) {
    Surface(modifier.fillMaxHeight(), color = Color(0xFF111C27),
        shape = androidx.compose.foundation.shape.RoundedCornerShape(12.dp)) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 5.dp)) {
            Text(label, fontSize = 10.sp, lineHeight = 14.sp, letterSpacing = 1.sp, color = Color(0xFF9EAEC0))
            Row {
                Text(value, fontSize = 25.sp, lineHeight = 30.sp, fontWeight = FontWeight.Bold,
                    color = accent, modifier = Modifier.alignByBaseline())
                Text(" $unit", fontSize = 12.sp, lineHeight = 16.sp, color = Color(0xFF9EAEC0),
                    modifier = Modifier.alignByBaseline())
            }
        }
    }
}

@Composable
private fun ConnectionSummary(name: String, detail: String, enabled: Boolean) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(name, fontSize = 13.sp, lineHeight = 18.sp, color = Color(0xFFBAC6D3))
        Text(detail, fontSize = 13.sp, lineHeight = 18.sp, color = if (enabled) Color(0xFF6EE7B7) else Color(0xFF718096))
    }
}

@Composable
internal fun CalibrationSensorSummary(active: Boolean, recording: Boolean, meterName: String?,
    value: String, status: String? = null) {
    SensorSummary("Power meter",
        com.spop.poverlay.sensor.power.calibrationSensorLabel(active, recording, meterName),
        value, Color(0xFFFBBF24), status,
        nameColor = if (active || (recording && meterName != null)) Color(0xFF6EE7B7) else Color(0xFF8796A8))
}

@Composable
private fun SensorSummary(label: String, name: String, value: String, accent: Color, status: String? = null,
    nameColor: Color = Color(0xFF8796A8)) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(label, fontSize = 13.sp, lineHeight = 16.sp, color = Color(0xFFBAC6D3))
            Text(name, fontSize = 12.sp, lineHeight = 15.sp, color = nameColor, maxLines = 3, overflow = TextOverflow.Ellipsis)
            status?.let { Text(it, fontSize = 11.sp, lineHeight = 14.sp, color = accent, maxLines = 2, overflow = TextOverflow.Ellipsis) }
        }
        Text(value, color = accent, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun PowerZoneSettings(viewModel: ConfigurationViewModel) {
    val ftpWatts by viewModel.ftpWatts.collectAsStateWithLifecycle()
    val showPowerZonesWhenExpanded by viewModel.showPowerZonesWhenExpanded.collectAsStateWithLifecycle()
    var input by rememberSaveable(ftpWatts) { mutableStateOf(ftpWatts?.toString().orEmpty()) }
    val watts = input.toIntOrNull()?.takeIf { it > 0 }
    val invalid = input.isNotEmpty() && watts == null

    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        OutlinedTextField(
            value = input,
            onValueChange = { input = it },
            label = { Text("FTP (watts)") },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            singleLine = true,
            isError = invalid,
            modifier = Modifier.width(180.dp),
        )
        Button(onClick = { viewModel.setFtpWatts(watts) }, enabled = !invalid && watts != ftpWatts) {
            Text("Save FTP")
        }
    }
    Text(
        if (invalid) "Enter a positive whole number."
        else "Functional threshold power sets your seven cycling power zones. Clear and save to turn off power zones.",
        fontSize = 13.sp,
        color = if (invalid) MaterialTheme.colors.error else Color(0xFF9EAEC0),
    )
    SettingSwitch("Power zones on expanded overlay", showPowerZonesWhenExpanded, viewModel::setShowPowerZonesWhenExpanded)
}

@Composable
private fun PowerMeterDialog(viewModel: ConfigurationViewModel, onDismiss: () -> Unit) {
    val connected by viewModel.powerMeterDevice.collectAsStateWithLifecycle()
    val reading by viewModel.powerMeterReading.collectAsStateWithLifecycle()
    val status by viewModel.powerMeterStatus.collectAsStateWithLifecycle()
    val discovered by viewModel.powerMeterDiscovered.collectAsStateWithLifecycle()
    val saved by viewModel.powerMeterSaved.collectAsStateWithLifecycle()
    val scanning by viewModel.powerMeterScanning.collectAsStateWithLifecycle()
    val connecting by viewModel.powerMeterConnecting.collectAsStateWithLifecycle()
    var page by remember { mutableStateOf(0) }
    SensorPickerScanEffect(true, viewModel::managePowerMeters)
    SettingsDialog("External Sensors · Power", onDismiss, scrollable = true) {
        SensorSummary("Power meter",
            connected?.let { it.name ?: it.address } ?: status,
            "${reading?.watts?.coerceAtLeast(0) ?: "—"} W", Color(0xFFFBBF24))
        SavedSensorList(saved, connected?.address, connecting?.address,
            viewModel::connectPowerMeter, viewModel::disconnectPowerMeter, viewModel::forgetPowerMeter)
        Text(if (viewModel.isPreview) "Model emulation: pairing is disabled" else status,
            fontSize = 12.sp, color = Color(0xFF9EAEC0))
        Text("Discover power meters", fontWeight = FontWeight.SemiBold)
        val devices = discovered.filter { candidate -> saved.none { it.address == candidate.address } && candidate.address != connected?.address }
        val pages = maxOf(1, (devices.size + 1) / 2)
        val current = page.coerceAtMost(pages - 1)
        Column(Modifier.height(128.dp).padding(top = 8.dp)) {
            if (devices.isEmpty()) Text(if (scanning) "Scanning… Wake your power meter by pedaling." else if (connected != null) "Disconnect the current meter to discover another." else "No new power meters found")
            devices.drop(current * 2).take(2).forEach { device ->
                Row(Modifier.fillMaxWidth().height(56.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(device.name ?: "Power meter", maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(device.address, fontSize = 12.sp, color = Color(0xFF9EAEC0))
                    }
                    TextButton({ viewModel.connectPowerMeter(device) }, enabled = connected == null && connecting == null) { Text("Connect") }
                }
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            TextButton({ page = current - 1 }, enabled = current > 0) { Text("Previous") }
            Text("${current + 1} / $pages", Modifier.padding(top = 12.dp), fontSize = 13.sp)
            TextButton({ page = current + 1 }, enabled = current + 1 < pages) { Text("Next") }
        }
        Text("A connected meter supplies watts to the overlay, all broadcasts, and ERG. Cadence and resistance still come from the bike.",
            fontSize = 12.sp, color = Color(0xFF9EAEC0))
    }
}

@Composable
internal fun SettingsDialog(title: String, onDismiss: () -> Unit, compact: Boolean = false, scrollable: Boolean = false, content: @Composable ColumnScope.() -> Unit) {
    androidx.compose.ui.window.Dialog(onDismiss, properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.widthIn(max = if (compact) 1000.dp else 760.dp).fillMaxWidth(.94f).greyscale(),
            shape = androidx.compose.foundation.shape.RoundedCornerShape(20.dp), color = Color(0xFF1B2430), contentColor = Color(0xFFE8EEF5)) {
            Column(Modifier.padding(if (compact) 16.dp else 24.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(title, Modifier.weight(1f), fontSize = if (compact) 20.sp else 22.sp, fontWeight = FontWeight.Bold)
                    TextButton(onDismiss) { Text("Done") }
                }
                Spacer(Modifier.height(8.dp))
                if (scrollable) Column(Modifier.heightIn(max = 520.dp).verticalScroll(rememberScrollState())) { content() }
                else content()
            }
        }
    }
}

@Composable
private fun PermissionPage(onClickedGrantPermission: () -> Unit, uiScale: UiScale) {
    Text(
            text = "Grupetto Needs Permission To Draw Over Other Apps",
            fontSize = uiScale.sp(40f),
            fontStyle = FontStyle.Italic,
            fontWeight = FontWeight.Bold
    )
    Text(
            text = "It uses this permission to draw an overlay with your bike's sensor data",
            fontSize = uiScale.sp(20f),
            fontWeight = FontWeight.Normal
    )
    Spacer(modifier = Modifier.height(uiScale.dp(10f)))
    Button(onClick = onClickedGrantPermission) { Text(text = "Grant Permission") }
}

@Composable
private fun HeartRateManagerDialog(
    connectedDevice: HeartRateDevice?,
    discoveredDevices: List<HeartRateDevice>,
    savedDevices: List<HeartRateDevice>,
    isScanning: Boolean,
    matchByName: Boolean,
    onStartDiscovery: () -> Unit,
    onStopDiscovery: () -> Unit,
    onConnectDevice: (HeartRateDevice) -> Unit,
    onDisconnectConnectedDevice: () -> Unit,
    onForgetDevice: (String) -> Unit,
    onSetMatchByName: (Boolean) -> Unit,
    onDismiss: () -> Unit
) {
    var tab by remember { mutableStateOf(0) }
    var page by remember { mutableStateOf(0) }
    val bpm by HeartRateManager.heartRate.collectAsStateWithLifecycle()
    val zone12 by HeartRateManager.zone12.collectAsStateWithLifecycle()
    val zone23 by HeartRateManager.zone23.collectAsStateWithLifecycle()
    val zone34 by HeartRateManager.zone34.collectAsStateWithLifecycle()
    val zone45 by HeartRateManager.zone45.collectAsStateWithLifecycle()
    val connecting by HeartRateManager.connectingDevice.collectAsStateWithLifecycle()
    SensorPickerScanEffect(tab == 0, HeartRateManager::setManaging)
    SettingsDialog("Heart rate", onDismiss, scrollable = true) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(connectedDevice?.name ?: connectedDevice?.address ?: "No monitor connected",
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text("${bpm ?: "—"} bpm", color = Color(0xFFFB7185))
            }
        }
        Spacer(Modifier.height(8.dp))
        SavedSensorList(savedDevices, connectedDevice?.address, connecting?.address,
            onConnectDevice, onDisconnectConnectedDevice, onForgetDevice)
        Spacer(Modifier.height(8.dp))
        GrupettoTabs(tab, listOf("Discover", "Zones"), { tab = it; page = 0 })
        Spacer(Modifier.height(12.dp))
        if (tab == 1) {
            val owner by HeartRateManager.zoneOwner.collectAsStateWithLifecycle()
            val ownerName = savedDevices.firstOrNull { it.address == owner }?.let { it.name ?: it.address }
            Text(if (ownerName != null) "Heart rate zones for $ownerName" else "Heart rate zones (default)",
                fontWeight = FontWeight.SemiBold, color = Color(0xFF7DD3FC))
            Spacer(Modifier.height(8.dp))
            // A different monitor gets a fresh editor: an edit in progress is dropped rather than
            // saved to the newly selected monitor's zones.
            key(owner) {
                val editOwner = owner
                HeartRateZoneSettings(listOf(zone12, zone23, zone34, zone45)) { values ->
                    HeartRateManager.setHeartRateZonesFor(editOwner, values[0], values[1], values[2], values[3])
                }
            }
        } else {
            val devices = discoveredDevices.filter { candidate ->
                candidate.address != connectedDevice?.address && savedDevices.none { it.address == candidate.address }
            }
            val pages = maxOf(1, (devices.size + 2) / 3)
            val current = page.coerceAtMost(pages - 1)
            Column(Modifier.height(180.dp)) {
                if (devices.isEmpty()) Text(if (isScanning) "Scanning for monitors…" else if (connectedDevice != null) "Disconnect the current monitor to discover another." else "No new monitors found")
                devices.drop(current * 3).take(3).forEach { device ->
                    Row(Modifier.fillMaxWidth().height(60.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(device.name ?: "Unknown monitor", maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(device.address, fontSize = 12.sp, color = Color(0xFF9EAEC0))
                        }
                        TextButton({ onConnectDevice(device) }, enabled = connectedDevice == null && connecting == null) { Text("Connect") }
                    }
                }
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween) {
                TextButton({ page = current - 1 }, enabled = current > 0) { Text("Previous") }
                Text("${current + 1} / $pages", fontSize = 13.sp)
                TextButton({ page = current + 1 }, enabled = current + 1 < pages) { Text("Next") }
            }
        }
        Divider()
        SettingSwitch("Reconnect by name", matchByName, onSetMatchByName)
    }
}

// Only the foreground console can initiate setup. Wait for Android's other permission
// dialogs and Grupetto's upgrade notice to give the window focus back.
@Composable
internal fun BikePlusUsbPrompt(status: EquipmentStatus?, onRequest: () -> Unit) {
    if (status?.needsBikePlusUsb != true) return
    ForegroundConsolePrompt(onRequest)
}

@Composable
private fun ForegroundConsolePrompt(onRequest: () -> Unit) {
    val view = LocalView.current
    LifecycleResumeEffect(view) {
        val listener = ViewTreeObserver.OnWindowFocusChangeListener { focused -> if (focused) onRequest() }
        view.viewTreeObserver.addOnWindowFocusChangeListener(listener)
        if (view.hasWindowFocus()) onRequest()
        onPauseOrDispose { view.viewTreeObserver.removeOnWindowFocusChangeListener(listener) }
    }
}

/**
 * The everyday settings: is everything working, what the overlay shows, how apps connect, and the
 * sensors. Everything else (tuning, calibration, ANT+, zones, diagnostics) is one tap away in Advanced.
 */
@Composable
private fun BasicSettings(
    modifier: Modifier, isTread: Boolean, bike: com.spop.poverlay.control.ControlState, appConnected: Boolean, overlayRunning: Boolean,
    ble: Boolean, dircon: Boolean, ant: Boolean, antSupported: Boolean, antLabel: String, timer: Boolean, shifters: Boolean,
    backgroundLocation: Boolean,
    overlayItems: Set<OverlayItem>, itemsForDevice: List<OverlayItem>,
    heartRateMonitor: String?, bpm: Int?, powerMeter: String?, meterWatts: Int?,
    equipment: EquipmentStatus?, hasReadings: Boolean, onRequestUsb: () -> Unit,
    onOverlayItem: (OverlayItem, Boolean) -> Unit, onTimer: (Boolean) -> Unit,
    onBackgroundLocation: () -> Unit,
    onBle: (Boolean) -> Unit, onDirCon: (Boolean) -> Unit, onAnt: (Boolean) -> Unit, onShifters: (Boolean) -> Unit,
    onDialog: (String) -> Unit, onAdvanced: () -> Unit, onToggleOverlay: () -> Unit,
) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (equipment?.controller?.diagnosticsOnly() == true) {
            EquipmentCheck(Modifier.fillMaxWidth(), equipment, isTread, false, false, onRequestUsb)
            Text(if (equipment.controller == org.afferfree.Machine.AURORA)
                "Read only. Check the speed units against the console. Equipment control and broadcasting are unavailable."
                else "Live readings, equipment control and broadcasting are unavailable on this controller.")
            Button(onAdvanced) { Text("Advanced settings") }
            return@Column
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            EquipmentCheck(Modifier.weight(1f), equipment, isTread, hasReadings, bike.connected, onRequestUsb)
            // Tap the card to show or hide the full metrics overlay.
            StatusCheck(Modifier.weight(1f), overlayRunning,
                if (overlayRunning) "Metrics overlay on" else "Metrics overlay off",
                if (overlayRunning) "Tap here to hide it" else "Tap here to show it",
                onClick = onToggleOverlay)
            // Connected = an app is linked over Bluetooth or DirCon; in control = it has sent ERG or resistance.
            val app = bike.externalControl
            val connected = appConnected || app != null
            StatusCheck(Modifier.weight(1f), connected,
                if (connected) "App connected" else "No app connected",
                when {
                    app != null -> "Over $app, in control"
                    connected -> "Receiving the ${if (isTread) "Tread" else "bike"}'s numbers"
                    else -> "In your app, pick the trainer called Grupetto"
                })
        }
        Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            SettingsTile("Show on the overlay", Modifier.weight(1f).fillMaxHeight(), Color(0xFF34D399)) {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(if (OverlayItem.StatusChip in overlayItems) "Customize the status chip in Advanced → Overlay & startup."
                        else "Tap to show or hide.", fontSize = 13.sp, color = Color(0xFF9EAEC0))
                    OverlayToggles(
                        itemsForDevice.map { item -> Triple(item.label, item in overlayItems, { on: Boolean -> onOverlayItem(item, on) }) } +
                            Triple("Timer when minimized", timer, onTimer)
                    )
                }
            }
            SettingsTile("Connectivity", Modifier.weight(1f).fillMaxHeight(), Color(0xFF60A5FA)) {
                SettingSwitch("Bluetooth", ble, onBle)
                SettingSwitch("Network (DirCon)", dircon, onDirCon)
                // Always shown, so nobody hunts for it: greyed out where the tablet has no ANT+ radio.
                SettingSwitch(antLabel, ant && antSupported, onAnt, enabled = antSupported)
                if (!antSupported) Text("Not available on this ${if (isTread) "Tread" else "bike"} (no ANT+ radio)",
                    fontSize = 12.sp, color = Color(0xFF9EAEC0))
                if (bike.connected) {
                    Spacer(Modifier.weight(1f))
                    SettingSwitch("Shift buttons on screen", shifters, onShifters)
                    if (shifters) TileActionButton("Shift button position", { onDialog("shifters") })
                }
            }
            SettingsTile("Sensors", Modifier.weight(1f).fillMaxHeight(), Color(0xFFFB7185)) {
                SensorSummary("Heart rate", heartRateMonitor ?: "Not paired", bpm?.let { "$it bpm" } ?: "—", Color(0xFFFB7185))
                TileActionButton(if (heartRateMonitor == null) "Pair a heart-rate monitor" else "Heart-rate monitors", { onDialog("heart") })
                Spacer(Modifier.height(4.dp))
                SensorSummary("Power meter (optional)", powerMeter ?: "None · using the bike's power",
                    meterWatts?.let { "${it.coerceAtLeast(0)} W" } ?: "—", Color(0xFFFBBF24))
                TileActionButton(if (powerMeter == null) "Pair a power meter" else "Power meters", { onDialog("power") })
                // Without it Android hides Bluetooth sensors from Grupetto while it is in the background,
                // so saved sensors only reconnect with the settings screen open.
                if (!backgroundLocation) LocationPermissionButton(onBackgroundLocation)
                Spacer(Modifier.weight(1f))
                TileActionButton("Advanced settings", onAdvanced)
            }
        }
    }
}

// Collect the coherent pair here so raw callbacks only invalidate these tiles.
@Composable
internal fun WorkoutTreadMetrics(updates: StateFlow<TreadMetrics?>) {
    val current by updates.collectAsStateWithLifecycle()
    val pair = current
    val speed = pair?.let { if (it.speedUnit().isEmpty()) it.speed() else it.mph() }
    val watts = pair?.takeIf { it.hasUnits() }?.let {
        treadPower(it.mph().toFloat(), it.incline().toFloat())
    }
    Row(Modifier.fillMaxWidth().height(58.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        LiveMetric("SPEED", speed?.let { displayMetric(it.toFloat(), 2) } ?: "—",
            if (pair?.speedUnit().isNullOrEmpty()) "raw" else "mph", Color(0xFF60A5FA), Modifier.weight(1f))
        LiveMetric("INCLINE", pair?.let { displayMetric(it.incline().toFloat(), 2) } ?: "—",
            if (pair?.inclineUnit().isNullOrEmpty()) "raw" else "%", Color(0xFF34D399), Modifier.weight(1f))
        if (watts != null) LiveMetric("EST. POWER", displayMetric(watts), "W", Color(0xFFFBBF24), Modifier.weight(1f))
        else LiveMetric("UPDATES", pair?.updates()?.toString() ?: "—", "", Color(0xFFFBBF24), Modifier.weight(1f))
    }
}

@Composable
internal fun AuroraMetrics(connected: Boolean, speed: Float, incline: Float, watts: Float,
    status: EquipmentStatus? = null) {
    Row(Modifier.fillMaxWidth().height(58.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        LiveMetric("SPEED", if (connected) displayMetric(speed, 1) else "—", "mph*", Color(0xFF60A5FA), Modifier.weight(1f))
        LiveMetric("INCLINE", if (connected) displayMetric(incline, 1) else "—", "%", Color(0xFF34D399), Modifier.weight(1f))
        LiveMetric("EST. POWER", if (connected) displayMetric(watts) else "—", "W", Color(0xFFFBBF24), Modifier.weight(1f))
    }
    if (connected && status?.localAuroraSteps == true) {
        val screen = LocalContext.current as? Activity ?: return
        val controls = status.auroraControls ?: return
        val usb = status.provider == EquipmentProvider.BuiltIn
        LifecycleResumeEffect(screen, usb, controls.pinReady()) {
            onPauseOrDispose { AuroraAdjustments.dismiss(screen) }
        }
        if (usb && controls.pinReady()) {
            ForegroundConsolePrompt { AuroraAdjustments.promptIfReady(screen) }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically) {
            AuroraStepPair("0.1", "Decrease speed by 0.1 mph", "Increase speed by 0.1 mph",
                controls.slower(), controls.faster()) { AuroraAdjustments.speed(screen, usb, it) }
            AuroraStepPair("0.5", "Lower incline by 0.5 percentage points", "Raise incline by 0.5 percentage points",
                controls.lower(), controls.higher()) { AuroraAdjustments.incline(screen, usb, it) }
            if (usb) OutlinedButton({ AuroraAdjustments.showUsb(screen) },
                Modifier.weight(1f).heightIn(min = 48.dp)) { Text("Tread+ PIN and controls") }
            else OutlinedButton({ AuroraAdjustments.show(screen) },
                Modifier.weight(1f).heightIn(min = 48.dp)) { Text("Adjust speed or incline") }
        }
    }
}

@Composable
private fun RowScope.AuroraStepPair(step: String, decrease: String, increase: String,
    canDecrease: Boolean, canIncrease: Boolean, onStep: (Boolean) -> Unit) {
    Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton({ onStep(false) }, Modifier.weight(1f).heightIn(min = 48.dp)
            .semantics { contentDescription = decrease }, enabled = canDecrease, contentPadding = PaddingValues(4.dp)) {
            Text("−$step", fontSize = 18.sp)
        }
        OutlinedButton({ onStep(true) }, Modifier.weight(1f).heightIn(min = 48.dp)
            .semantics { contentDescription = increase }, enabled = canIncrease, contentPadding = PaddingValues(4.dp)) {
            Text("+$step", fontSize = 18.sp)
        }
    }
}

@Composable
internal fun EquipmentCheck(modifier: Modifier, status: EquipmentStatus?, isTread: Boolean, hasReadings: Boolean,
    ergReady: Boolean, onRequestUsb: () -> Unit) {
    val controller = status?.controller
    if (controller == org.afferfree.Machine.AURORA && status.connected) {
        StatusCheck(modifier, true, "Tread+ connected", status.message)
        return
    }
    if (controller?.diagnosticsOnly() == true) {
        StatusCheck(modifier, false, "${controller.label} detected", "Waiting for verified readings · See Diagnostics")
        return
    }
    if (status?.needsBikePlusUsb == true) {
        StatusCheck(modifier, false, "Request USB access",
            "Tap to let Grupetto read your Bike+ sensors", onRequestUsb)
        return
    }
    if (status?.standalonePermissionDenied == true) {
        StatusCheck(modifier, false, "AfferFree permission missing",
            "Update or reinstall Grupetto, or uninstall standalone AfferFree")
        return
    }
    val machine = controller?.label ?: if (isTread) "Tread" else "Bike"
    val reporting = status?.connected ?: hasReadings
    StatusCheck(modifier, reporting,
        if (reporting) "$machine found" else "Looking for the ${machine.lowercase()}",
        when {
            !reporting -> "Pedal or walk a few seconds"
            ergReady -> "ERG ready"
            isTread -> "Reading speed and incline"
            else -> "Reading power and cadence"
        })
}

@Composable
private fun StatusCheck(modifier: Modifier, ok: Boolean, title: String, detail: String, onClick: (() -> Unit)? = null) {
    val accent = if (ok) Color(0xFF34D399) else Color(0xFFFBBF24)
    Surface(if (onClick != null) modifier.clickable(onClick = onClick) else modifier, color = if (ok) Color(0xFF12301F) else Color(0xFF2A2412),
        shape = androidx.compose.foundation.shape.RoundedCornerShape(12.dp),
        border = androidx.compose.foundation.BorderStroke(1.dp, accent.copy(alpha = .4f))) {
        Row(Modifier.padding(horizontal = 14.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(if (ok) Icons.Filled.CheckCircle else Icons.Filled.Info,
                contentDescription = null, tint = accent)
            Spacer(Modifier.width(10.dp))
            Column {
                Text(title, fontSize = 15.sp, lineHeight = 19.sp, fontWeight = FontWeight.SemiBold)
                Text(detail, fontSize = 13.sp, lineHeight = 17.sp, color = Color(0xFFB4C2D1), maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
internal fun StatusChipSettings(
    shown: Boolean, items: Set<StatusChipItem>, antSupported: Boolean,
    onItem: (StatusChipItem, Boolean) -> Unit,
) {
    Text("Status chip", fontWeight = FontWeight.SemiBold)
    val hint = when {
        !items.hasStatusIndicator(antSupported) -> "Choose at least one indicator to display the chip."
        !shown -> "Turn on Status chip under Show on the overlay in basic settings to see your choices."
        else -> "Hiding an indicator keeps the connection active. Counts appear beside Bluetooth and Wi-Fi when linked."
    }
    Text(hint, fontSize = 13.sp, color = Color(0xFF9EAEC0))
    OverlayToggles(StatusChipItem.entries.filter { it.isAvailable(antSupported) }.map { item ->
        Triple(item.label, item in items, { on: Boolean -> onItem(item, on) })
    }, columns = 3)
}

@Composable
private fun OverlayToggles(toggles: List<Triple<String, Boolean, (Boolean) -> Unit>>, columns: Int = 2) {
    toggles.chunked(columns).forEach { row ->
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            row.forEach { (label, on, change) -> OverlayToggle(label, on, Modifier.weight(1f), change) }
            repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
        }
    }
}

/** One tap-to-toggle tile: shown (green, ticked) or hidden. */
@Composable
private fun OverlayToggle(label: String, on: Boolean, modifier: Modifier, onChange: (Boolean) -> Unit) {
    // One fixed height for every tile, so a label that needs two lines ("Flywheel temperature")
    // doesn't make its tile bigger than the rest.
    Surface(modifier.height(48.dp).toggleable(on, role = Role.Checkbox, onValueChange = onChange),
        color = if (on) Color(0xFF12301F) else Color(0xFF111A23),
        shape = androidx.compose.foundation.shape.RoundedCornerShape(10.dp),
        border = androidx.compose.foundation.BorderStroke(1.dp, if (on) Color(0xFF2F7A55) else Color(0xFF2A3A4B))) {
        Row(Modifier.padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(if (on) Icons.Filled.CheckCircle else Icons.Filled.AddCircle,
                contentDescription = null, tint = if (on) Color(0xFF34D399) else Color(0xFF52728F))
            Spacer(Modifier.width(8.dp))
            Text(label, fontSize = 13.sp, lineHeight = 15.sp, maxLines = 2, overflow = TextOverflow.Ellipsis,
                color = if (on) Color(0xFFE6EDF5) else Color(0xFF9EAEC0))
        }
    }
}
