package com.spop.poverlay

import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.compose.runtime.mutableStateOf
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.viewModelScope
import com.spop.poverlay.overlay.OverlayService
import com.spop.poverlay.releases.Release
import com.spop.poverlay.releases.ReleaseChecker
import com.spop.poverlay.sensor.averageCadenceBuckets
import com.spop.poverlay.sensor.discovery.BikeServiceChoice
import com.spop.poverlay.sensor.discovery.generateBikeReport
import com.spop.poverlay.sensor.heartrate.HeartRateDevice
import com.spop.poverlay.sensor.heartrate.HeartRateManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import timber.log.Timber

class ConfigurationViewModel(
    application: Application,
    private val configurationRepository: ConfigurationRepository,
    private val releaseChecker: ReleaseChecker,
) : AndroidViewModel(application) {
    val emulatedModel get() = (getApplication<Application>() as GrupettoApplication).emulatedModel
    val isPreview get() = emulatedModel != null
    // A diagnostic report needs neither a floating window nor a broadcast session.
    val diagnosticsOnly = (application as GrupettoApplication).sensorInterface.diagnosticsOnly
    val liveAurora = (application as GrupettoApplication).equipment?.liveAurora == true
    internal val treadMetrics = (application as GrupettoApplication).equipment?.liveTreadMetrics
    fun emulateModel(model: com.spop.poverlay.sensor.interfaces.EmulatedModel?) {
        val app = getApplication<Application>() as GrupettoApplication
        app.stopService(Intent(app, OverlayService::class.java))
        HeartRateManager.stop()
        app.setEmulatedModel(model)
        requestRestart.value = Unit
    }
    val finishActivity = MutableLiveData<Unit>()
    val requestOverlayPermission = MutableLiveData<Unit>()
    val requestRestart = MutableLiveData<Unit>()
    val requestQuit = MutableLiveData<Unit>()
    val requestBluetoothPermissions = MutableLiveData<Array<String>>()
    val requestIgnoreBatteryOptimizations = MutableLiveData<Unit>()
    val requestBackgroundLocationPermission = MutableLiveData<Unit>()
    /** Opens Android's location permission page for this app. */
    val openLocationPermission = MutableLiveData<Unit>()

    private val _backgroundLocationGranted = MutableStateFlow(hasBackgroundLocationPermission())
    val backgroundLocationGranted: StateFlow<Boolean> = _backgroundLocationGranted
    val showPermissionInfo = mutableStateOf(false)
    val infoPopup = MutableLiveData<String>()
    val requestDiscoveryReportExport = MutableLiveData<Unit>()
    private val serviceDiscovery = (application as GrupettoApplication).bikeServiceDiscovery
    val discoveryState = serviceDiscovery.state
    internal val equipmentStatus = (application as GrupettoApplication).equipment?.status ?: serviceDiscovery.manualStatus
    val changingService = mutableStateOf(false)

    internal fun changeBikeService(choice: BikeServiceChoice) {
        if (isPreview || changingService.value || discoveryState.value.scanning) return
        if (boardSetupRunning()) {
            infoPopup.value = "Finish board setup before changing sensor services."
            return
        }
        changingService.value = true
        viewModelScope.launch(Dispatchers.IO) {
            val saved = when (choice) {
                BikeServiceChoice.Automatic -> serviceDiscovery.useAutomatic()
                BikeServiceChoice.AfferFree -> serviceDiscovery.setAfferFree(true)
                BikeServiceChoice.RestoreSaved -> serviceDiscovery.setAfferFree(false)
                is BikeServiceChoice.Verified -> serviceDiscovery.select(choice.result)
            }
            if (saved) restartForBikeService()
            else {
                changingService.value = false
                infoPopup.postValue(if (choice is BikeServiceChoice.Verified) "Could not use this service. Reopen Diagnostics to scan again."
                    else "Could not save the sensor service.")
            }
        }
    }

    fun requestUsbAccess(automatic: Boolean = false) {
        if (!changingService.value) getApplication<GrupettoApplication>().requestUsbAccess(automatic)
    }
    fun discoverBikeServices() {
        if (!isPreview && !changingService.value) {
            serviceDiscovery.scan(getApplication<GrupettoApplication>().sensorInterface, equipmentStatus)
        }
    }
    fun cancelBikeDiscovery() = serviceDiscovery.cancel()
    internal suspend fun generateBikeReport(readings: String) =
        getApplication<GrupettoApplication>().generateBikeReport(equipmentStatus.value, readings)
    fun requestBikeDiscoveryReport() { requestDiscoveryReportExport.value = Unit }
    fun exportBikeDiscoveryReport(uri: android.net.Uri) {
        viewModelScope.launch {
            try { serviceDiscovery.exportReport(uri); infoPopup.value = "Diagnostic report exported." }
            catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                infoPopup.value = "Could not export report: ${e.message}"
            }
        }
    }
    private suspend fun restartForBikeService() {
        val app = getApplication<Application>() as GrupettoApplication
        kotlinx.coroutines.withContext(Dispatchers.Main.immediate) { app.bikeCalibration.stopIfCollecting() }
        app.grupettoCalibration.flywheelTemperature.saveBeforeRestart()
        app.sensorInterface.bikeControl?.stop()
        app.stopService(Intent(app, OverlayService::class.java))
        app.bleServer.stop()
        app.bleServer.stopDirConOnly()
        app.antPlusServer.stop()
        app.powerMeterManager.stop()
        requestRestart.postValue(Unit)
    }

    val hrConnectedDevice = HeartRateManager.connectedDevice
    val hrDiscoveredDevices = HeartRateManager.discoveredDevices
    val hrSavedDevices = HeartRateManager.savedDevices
    val hrIsScanning = HeartRateManager.isScanning
    val hrMatchByName = HeartRateManager.matchByName
    val isOverlayRunning: StateFlow<Boolean> = OverlayService.isRunning

    var latestRelease = mutableStateOf<Release?>(null)
    val checkingRelease = mutableStateOf(false)

    suspend fun downloadUpdate(release: Release) = releaseChecker.downloadUpdate(getApplication(), release)

    val autoStartOnBoot
        get() = configurationRepository.autoStartOnBoot

    val showTimerWhenMinimized
        get() = configurationRepository.showTimerWhenMinimized
    val autoPauseTimer
        get() = configurationRepository.autoPauseTimer
    val overlayItems get() = configurationRepository.overlayItems
    fun setOverlayItem(item: OverlayItem, shown: Boolean) = configurationRepository.setOverlayItem(item, shown)
    val statusChipItems get() = configurationRepository.statusChipItems
    fun setStatusChipItem(item: StatusChipItem, shown: Boolean) = configurationRepository.setStatusChipItem(item, shown)

    internal val appearance get() = configurationRepository.appearance
    fun setGreyscale(enabled: Boolean) = configurationRepository.setGreyscale(enabled)
    fun setOverlayTransparency(percent: Int) = configurationRepository.setOverlayTransparency(percent)

    val ftpWatts get() = configurationRepository.ftpWatts
    fun setFtpWatts(watts: Int?) = configurationRepository.setFtpWatts(watts)
    val showPowerZonesWhenExpanded get() = configurationRepository.showPowerZonesWhenExpanded
    fun setShowPowerZonesWhenExpanded(shown: Boolean) = configurationRepository.setShowPowerZonesWhenExpanded(shown)

    val showShifters get() = configurationRepository.showShifters
    val shifterInset get() = configurationRepository.shifterInset
    fun setShowShifters(shown: Boolean) = configurationRepository.setShowShifters(shown)
    fun setShifterInset(inset: Float) = configurationRepository.setShifterInset(inset)

    val bleTxEnabled
        get() = configurationRepository.bleTxEnabled

    val dirConEnabled
        get() = configurationRepository.dirConEnabled

    val bleFtmsDeviceName
        get() = configurationRepository.bleFtmsDeviceName

    val antPlusTxEnabled
        get() = configurationRepository.antPlusTxEnabled
    val fitnessEquipmentSupported get() = antPlusServer.supportsFitnessEquipment


    private val bleServer = (application as GrupettoApplication).bleServer
    val dirConStatus get() = bleServer.dirConStatus
    /** Some training app is connected (Bluetooth or DirCon), in control of the bike or not. */
    val appConnected = bleServer.connectedAppCount.map { it > 0 }
    private val antPlusServer = (application as GrupettoApplication).antPlusServer
    private val bikeControl = (application as GrupettoApplication).sensorInterface.bikeControl
    private val powerMeters = (application as GrupettoApplication).powerMeterManager
    private val calibration = (application as GrupettoApplication).bikeCalibration
    val calibrationSupported get() = calibration.supported
    val calibrationState = calibration.state
    private val boardCalibration = (application as GrupettoApplication).boardCalibration
    val boardCalibrationState = boardCalibration.state
    private val grupettoCalibration = (application as GrupettoApplication).grupettoCalibration
    val grupettoCalibrationState = grupettoCalibration.state
    val flywheelTemperature = grupettoCalibration.flywheelTemperature.state
    fun setRoomTemperature(fahrenheit: Double) = grupettoCalibration.flywheelTemperature.setRoomTemperature(fahrenheit)
    fun setTemperatureUnit(unit: com.spop.poverlay.calibration.TemperatureUnit) = grupettoCalibration.flywheelTemperature.setDisplayUnit(unit)
    val calibrationCaptureSettings = calibration.streamSettings
    fun setCalibrationCaptureSettings(settings: com.spop.poverlay.calibration.CalibrationStreamSettings) = calibration.updateStreamSettings(settings)
    val liveCalibrationPosition = grupettoCalibration.livePosition.flatMapLatest { position ->
        kotlinx.coroutines.flow.flow {
            val age = position?.let { android.os.SystemClock.elapsedRealtime() - it.frame.timestamp }
            emit(position.takeIf { age != null && age in 0..2000 })
            if (age != null && age in 0..2000) { kotlinx.coroutines.delay(2001 - age); emit(null) }
        }
    }
    // Keep an unsaved editing session and its undo stack across Activity recreation.
    internal var manualCalibrationSession: com.spop.poverlay.calibration.CalibrationEditHistory? = null
    private fun boardSetupRunning() = boardCalibration.state.value.active || boardCalibration.state.value.busy
    val calibrationMeterReady = kotlinx.coroutines.flow.combine(powerMeters.connectedDevice, powerMeters.reading) { device, reading ->
        device != null && device.address == reading?.address &&
            com.spop.poverlay.sensor.power.freshExternalPower(reading, android.os.SystemClock.elapsedRealtime()) != null
    }
    private fun hasCalibrationMeter() = powerMeters.connectedDevice.value?.let { device ->
        val reading = powerMeters.reading.value
        device.address == reading?.address &&
            com.spop.poverlay.sensor.power.freshExternalPower(reading, android.os.SystemClock.elapsedRealtime()) != null
    } == true
    private fun requireCalibrationMeter() = com.spop.poverlay.calibration.requireCalibrationMeter(
        hasCalibrationMeter(), { infoPopup.value = it })
    fun recordGrupettoCalibration(enabled: Boolean) {
        if (!enabled) {
            viewModelScope.launch { calibration.stop() }
            return
        }
        if (!calibration.supported || boardSetupRunning() || !requireCalibrationMeter()) return
        calibration.setMode(com.spop.poverlay.calibration.CalibrationMode.FreeRide)
        startCalibrationCapture()
    }
    fun activateGrupettoCalibration(enabled: Boolean) { if (!enabled || !boardSetupRunning()) grupettoCalibration.activate(enabled) }
    fun clearGrupettoCalibration() { if (!boardSetupRunning()) grupettoCalibration.clear() }
    suspend fun exportCalibrationBackup() = grupettoCalibration.exportBackup()
    suspend fun saveManualCalibration(expected: com.spop.poverlay.calibration.GrupettoCalibrationTable,
        edited: com.spop.poverlay.calibration.GrupettoCalibrationTable) = grupettoCalibration.saveManualEdit(expected, edited)
    suspend fun previewCalibrationRefit(): com.spop.poverlay.calibration.CalibrationRefitPreview {
        check(!calibration.state.value.enabled && !boardSetupRunning()) { "Pause calibration capture before refitting." }
        return grupettoCalibration.prepareRefit()
    }
    suspend fun applyCalibrationRefit(preview: com.spop.poverlay.calibration.CalibrationRefitPreview) {
        check(!calibration.state.value.enabled && !boardSetupRunning()) { "Pause calibration capture before applying a refit." }
        grupettoCalibration.applyRefit(preview)
    }
    suspend fun undoCalibrationRefit(preview: com.spop.poverlay.calibration.CalibrationRefitPreview) {
        check(!calibration.state.value.enabled && !boardSetupRunning()) { "Pause calibration capture before undoing a refit." }
        grupettoCalibration.undoRefit(preview)
    }
    internal suspend fun loadCalibrationBackup(backup: com.spop.poverlay.calibration.CalibrationBackup): com.spop.poverlay.calibration.CalibrationLoadResult {
        check(!calibration.state.value.enabled && !boardSetupRunning()) {
            "Pause calibration capture before loading a table."
        }
        return grupettoCalibration.importBackup(backup)
    }
    fun startGuidedCalibration() {
        if (!calibration.supported || boardSetupRunning()) return
        calibration.setMode(com.spop.poverlay.calibration.CalibrationMode.Guided)
        showGuidedCalibration.value = true
        startCalibrationCapture()
    }
    private fun startCalibrationCapture() {
        if (!hasBluetoothPermissions()) { requestBluetoothPermissions.value = getRequiredBluetoothPermissions(); return }
        viewModelScope.launch {
            val saved = calibration.savedCapture()
            if (!calibration.supported || boardSetupRunning() || !requireCalibrationMeter()) return@launch
            grupettoCalibration.record(true, saved)
            if (!grupettoCalibration.state.value.recording || calibration.state.value.enabled) return@launch
            // Loading a large saved fit can outlast a provider handoff.
            if (!calibration.supported || boardSetupRunning() || !requireCalibrationMeter()) {
                grupettoCalibration.record(false, null)
                return@launch
            }
            powerMeters.start()
            ContextCompat.startForegroundService(getApplication(), Intent(getApplication(),
                com.spop.poverlay.calibration.CalibrationCaptureService::class.java))
        }
    }
    fun prepareBoardCalibration() {
        if (!calibration.boardSetupSupported) return
        grupettoCalibration.deactivate("Board setup · Grupetto correction off")
        boardCalibration.begin()
    }
    fun restoreBoardCalibration() {
        if (!calibration.boardSetupSupported) return
        grupettoCalibration.deactivate("Board restore · Grupetto correction off")
        boardCalibration.begin(restore = true)
    }
    fun writeBoardCalibrationPoint() = boardCalibration.writePoint()
    fun closeBoardCalibration() = boardCalibration.close()
    val showCalibration = mutableStateOf(false)
    val showGuidedCalibration = mutableStateOf(false)
    fun showCalibrationTable() { calibration.setMode(com.spop.poverlay.calibration.CalibrationMode.FreeRide) }
    fun setCalibrationMode(mode: com.spop.poverlay.calibration.CalibrationMode) = calibration.setMode(mode)
    fun restCalibration(resting: Boolean) = calibration.rest(resting)
    fun easierCalibration() = calibration.easier()
    fun harderCalibration() = calibration.harder()
    fun skipCalibrationTarget() = calibration.skip()
    fun selectCalibrationTarget(target: com.spop.poverlay.calibration.CalibrationTarget) = calibration.selectTarget(target)
    fun clearCalibrationCapture() = calibration.clear()
    val powerMeterConnecting = powerMeters.connectingDevice
    val powerMeterDevice = powerMeters.connectedDevice
    val powerMeterReading = powerMeters.reading
    val powerMeterStatus = powerMeters.status
    val powerMeterDiscovered = powerMeters.discoveredDevices
    val powerMeterSaved = powerMeters.savedDevices
    val powerMeterScanning = powerMeters.scanning
    val livePowerDisplay = (application as GrupettoApplication).sensorInterface.displayPower
    val liveCadence = (application as GrupettoApplication).sensorInterface.cadence.averageCadenceBuckets()
    val liveResistance = (application as GrupettoApplication).sensorInterface.resistance
    val liveSpeed = (application as GrupettoApplication).sensorInterface.speed
    val liveIncline = (application as GrupettoApplication).sensorInterface.incline
    val isTread = (application as GrupettoApplication).sensorInterface.deviceType == com.spop.poverlay.sensor.interfaces.DeviceType.Tread
    private var managingPowerMeters = false
    fun managePowerMeters(active: Boolean) {
        if (isPreview) return
        managingPowerMeters = active
        if (active && !hasBluetoothPermissions()) {
            requestBluetoothPermissions.value = getRequiredBluetoothPermissions()
            return
        }
        powerMeters.manage(active)
    }
    fun connectPowerMeter(device: HeartRateDevice) { if (!isPreview) powerMeters.connect(device) }
    fun disconnectPowerMeter() { powerMeters.disconnect() }
    fun forgetPowerMeter(address: String) { powerMeters.forget(address) }
    val bikeControlState = bikeControl?.state ?: MutableStateFlow(com.spop.poverlay.control.ControlState())

    fun setBikeTuning(shiftSize: Int, gain: Float, wattsPerShift: Int, inclineSensitivity: Float, rampRate: Int) {
        bikeControl?.tune(shiftSize, gain, wattsPerShift, inclineSensitivity, rampRate)
        if (isPreview) return
        bikeControl?.state?.value?.let { state ->
            getApplication<Application>().getSharedPreferences(ConfigurationRepository.SharedPrefsName, Context.MODE_PRIVATE)
                .edit().putInt("bikeShiftSize", state.shiftSize).putFloat("bikeProportionalGain", state.gain)
                .putInt("bikeWattsPerShift", state.wattsPerShift).putFloat("bikeInclineSensitivity", state.inclineSensitivity)
                .putInt("bikeRampRate", state.rampRate).apply()
        }
    }
    fun startErg(watts: Int) {
        if (bikeControl?.localErg(watts) != true) infoPopup.value = "Waiting for fresh Bike+ / CrossTrainer data."
    }
    fun startSimulation(incline: Float) {
        if (bikeControl?.localSimulation(incline) != true) infoPopup.value = "Waiting for fresh Bike+ / CrossTrainer data."
    }
    fun setBikeResistance(resistance: Int) { bikeControl?.localResistance(resistance) }
    fun stopBikeControl() { bikeControl?.localManual() }
    private var batteryOptimizationPromptShownThisSession = false
    private var isQuitting = false

    init {
        updatePermissionState()
        if (!isPreview && !diagnosticsOnly) {
            HeartRateManager.start(getApplication())
            powerMeters.start()
            syncOutboundTransports()
            syncAntPlusTransport()
        }
    }

    private fun updatePermissionState() {
        if (!diagnosticsOnly && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            showPermissionInfo.value = !Settings.canDrawOverlays(getApplication())
        } else {
            showPermissionInfo.value = false
        }
        _backgroundLocationGranted.value = hasBackgroundLocationPermission()
    }

    private fun hasBackgroundLocationPermission(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return true
        return ContextCompat.checkSelfPermission(
            getApplication(),
            android.Manifest.permission.ACCESS_BACKGROUND_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
    }

    /**
     * The "Allow all the time location" button, shown while that permission is missing: goes to
     * Android's location page, where "Allow all the time" is chosen.
     */
    fun onAllowLocationAllTheTimeClicked() {
        if (isPreview) return
        openLocationPermission.value = Unit
    }

    fun onBackgroundLocationPermissionResult(granted: Boolean) {
        _backgroundLocationGranted.value = hasBackgroundLocationPermission()
        val msg = if (granted) {
            "Background location granted. HRM will auto-connect at boot."
        } else {
            "Background location not granted. Open the app once after boot for HRM to connect."
        }
        infoPopup.postValue(msg)
    }

    fun onAutoStartOnBootClicked(isChecked: Boolean) {
        configurationRepository.setAutoStartOnBoot(isChecked)
        if (!isPreview && isChecked && !hasBackgroundLocationPermission()) {
            requestBackgroundLocationPermission.value = Unit
        }
    }

    fun onShowTimerWhenMinimizedClicked(isChecked: Boolean) {
        configurationRepository.setShowTimerWhenMinimized(isChecked)
    }

    fun onAutoPauseTimerClicked(isChecked: Boolean) {
        configurationRepository.setAutoPauseTimer(isChecked)
    }

    fun onBleTxEnabledClicked(isChecked: Boolean) {
        configurationRepository.setBleTxEnabled(isChecked)
        if (isPreview) return
        if (isChecked) {
            if (hasBluetoothPermissions()) {
                syncOutboundTransports()
                requestBatteryOptimizationExemptionIfNeeded()
            } else {
                syncOutboundTransports()
                requestBluetoothPermissions.value = getRequiredBluetoothPermissions()
            }
        } else {
            syncOutboundTransports()
            batteryOptimizationPromptShownThisSession = false
        }
    }

    val antPlusSupported: Boolean get() = (isPreview && emulatedModel != com.spop.poverlay.sensor.interfaces.EmulatedModel.Tread) || antPlusServer.isSupported

    fun onAntPlusTxEnabledClicked(isChecked: Boolean) {
        if (!isPreview && isChecked && (!antPlusSupported || !antPlusServer.isAntPlusAvailable())) {
            infoPopup.postValue("ANT+ requires a supported bike and ANT Radio Service.")
            return
        }
        configurationRepository.setAntPlusTxEnabled(isChecked)
        syncAntPlusTransport()
        requestBatteryOptimizationExemptionIfNeeded()
    }

    private fun syncAntPlusTransport() {
        if (isPreview) return
        if (antPlusTxEnabled.value && antPlusSupported) antPlusServer.start()
        else antPlusServer.stop()
        syncHeadlessTransportService()
    }
    fun onDirConEnabledClicked(isChecked: Boolean) {
        configurationRepository.setDirConEnabled(isChecked)
        syncOutboundTransports()
        requestBatteryOptimizationExemptionIfNeeded()
    }

    fun onBluetoothPermissionsResult(granted: Boolean) {
        if (granted) {
            if (!isPreview) {
                powerMeters.start()
                if (managingPowerMeters) powerMeters.manage(true)
            }
            syncOutboundTransports()
            requestBatteryOptimizationExemptionIfNeeded()
            infoPopup.postValue("Bluetooth permissions granted. BLE service started.")
        } else {
            configurationRepository.setBleTxEnabled(false)
            syncOutboundTransports()
            infoPopup.postValue("Bluetooth permissions are required for BLE functionality.")
        }

        syncAntPlusTransport()
    }

    private fun hasOutboundBlePermissions(): Boolean =
        OutboundTransportService.hasOutboundBlePermissions(getApplication())

    private fun syncOutboundTransports() {
        if (isPreview) return
        val shouldRunBle = bleTxEnabled.value && hasOutboundBlePermissions()
        bleServer.syncTransports(bleEnabled = shouldRunBle, dirConEnabled = dirConEnabled.value)
        syncHeadlessTransportService()
    }

    private fun syncHeadlessTransportService() {
        if (isPreview || isQuitting || diagnosticsOnly) return
        OutboundTransportService.sync(
            context = getApplication(),
            bleActive = bleTxEnabled.value && hasOutboundBlePermissions(),
            dirConEnabled = dirConEnabled.value,
            antActive = antPlusTxEnabled.value && antPlusSupported,
            overlayRunning = isOverlayRunning.value,
            isEmulated = emulatedModel != null,
            isQuitting = isQuitting,
        )
    }

    private fun getRequiredBluetoothPermissions(): Array<String> {
        val permissions = mutableListOf<String>()
        permissions.add(android.Manifest.permission.BLUETOOTH)
        permissions.add(android.Manifest.permission.BLUETOOTH_ADMIN)
        permissions.add(android.Manifest.permission.ACCESS_FINE_LOCATION)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            permissions.add(android.Manifest.permission.BLUETOOTH_ADVERTISE)
            permissions.add(android.Manifest.permission.BLUETOOTH_CONNECT)
            permissions.add(android.Manifest.permission.BLUETOOTH_SCAN)
        }
        return permissions.toTypedArray()
    }

    private fun hasBluetoothPermissions(): Boolean {
        val context = getApplication<Application>()
        val bluetoothPermission = ContextCompat.checkSelfPermission(
            context, android.Manifest.permission.BLUETOOTH
        ) == PackageManager.PERMISSION_GRANTED
        val bluetoothAdminPermission = ContextCompat.checkSelfPermission(
            context, android.Manifest.permission.BLUETOOTH_ADMIN
        ) == PackageManager.PERMISSION_GRANTED
        val locationPermission = ContextCompat.checkSelfPermission(
            context, android.Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        var bluetoothAdvertisePermission = true
        var bluetoothConnectPermission = true
        var bluetoothScanPermission = true


        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            bluetoothAdvertisePermission = ContextCompat.checkSelfPermission(
                context, android.Manifest.permission.BLUETOOTH_ADVERTISE
            ) == PackageManager.PERMISSION_GRANTED
            bluetoothConnectPermission = ContextCompat.checkSelfPermission(
                context, android.Manifest.permission.BLUETOOTH_CONNECT
            ) == PackageManager.PERMISSION_GRANTED

            bluetoothScanPermission = ContextCompat.checkSelfPermission(
                context, android.Manifest.permission.BLUETOOTH_SCAN
            ) == PackageManager.PERMISSION_GRANTED
        }
        return bluetoothPermission && bluetoothAdminPermission && locationPermission &&
                bluetoothAdvertisePermission && bluetoothConnectPermission && bluetoothScanPermission
    }

    fun onStartServiceClicked() {
        Timber.i("Starting service")
        ContextCompat.startForegroundService(
            getApplication(),
            Intent(getApplication(), OverlayService::class.java)
        )
        finishActivity.value = Unit
    }

    /** Show the overlay and stay on settings. */
    fun startOverlay() {
        Timber.i("Starting service")
        ContextCompat.startForegroundService(getApplication(), Intent(getApplication(), OverlayService::class.java))
    }

    /** Hide the overlay while keeping headless transports running. */
    fun stopOverlay() {
        Timber.i("Stopping overlay service")
        OverlayService.markStopping()
        val app = getApplication<GrupettoApplication>()
        app.stopService(Intent(app, OverlayService::class.java))
        OutboundTransportService.sync(
            context = app,
            bleActive = bleTxEnabled.value && OutboundTransportService.hasOutboundBlePermissions(app),
            dirConEnabled = dirConEnabled.value,
            antActive = antPlusTxEnabled.value && antPlusSupported,
            overlayRunning = false,
            isQuitting = isQuitting,
        )
    }

    fun toggleOverlay() {
        if (isOverlayRunning.value) stopOverlay() else startOverlay()
    }

    /** Hide settings and ride: the overlay keeps running. */
    fun onRideClicked() {
        finishActivity.value = Unit
    }

    fun onGrantPermissionClicked() {
        requestOverlayPermission.value = Unit
    }

    fun onRestartClicked() {
        requestRestart.value = Unit
    }

    fun onQuitClicked() {
        isQuitting = true
        calibration.setEnabled(false)
        bikeControl?.stop()
        powerMeters.stop()
        requestQuit.value = Unit
    }

    fun startHeartRateDiscovery() {
        if (isPreview) return
        HeartRateManager.startDiscovery()
    }

    fun stopHeartRateDiscovery() {
        HeartRateManager.stopDiscovery()
    }

    fun connectHeartRateDevice(device: HeartRateDevice) {
        HeartRateManager.connectTo(device)
    }

    fun forgetHeartRateDevice(address: String) {
        HeartRateManager.forgetDevice(address)
    }

    fun disconnectHeartRateDevice() {
        HeartRateManager.disconnectCurrent()
    }

    fun setHrMatchByName(enabled: Boolean) {
        HeartRateManager.setMatchByName(enabled)
    }

    fun onResume() {
        updatePermissionState()
        checkForUpdates()
    }

    fun checkForUpdates() {
        if (checkingRelease.value) return
        checkingRelease.value = true
        viewModelScope.launch {
            try {
                kotlinx.coroutines.withContext(Dispatchers.IO) { releaseChecker.getLatestRelease() }
                    .onSuccess { latestRelease.value = it }
                    .onFailure { Timber.e(it, "failed to fetch release info") }
            } finally {
                checkingRelease.value = false
            }
        }
    }

    fun onAppResumed() {
        isQuitting = false
        OverlayService.configurationVisible.value = true
        if (diagnosticsOnly) return
        if (isOverlayRunning.value) {
            ContextCompat.startForegroundService(
                getApplication(),
                Intent(getApplication(), OverlayService::class.java)
            )
        }
        if (isPreview) return
        syncOutboundTransports()
        if (bleTxEnabled.value && !hasBluetoothPermissions()) {
            val permissions = getRequiredBluetoothPermissions()
            requestBluetoothPermissions.value = permissions
        } else if ((bleTxEnabled.value || dirConEnabled.value) &&
            (!bleTxEnabled.value || hasBluetoothPermissions())
        ) {
            requestBatteryOptimizationExemptionIfNeeded()
        }
        syncAntPlusTransport()
    }

    fun onAppStopped() {
        boardCalibration.close()
        OverlayService.configurationVisible.value = false
        if (isQuitting || diagnosticsOnly) return
        if (isOverlayRunning.value) {
            ContextCompat.startForegroundService(
                getApplication(),
                Intent(getApplication(), OverlayService::class.java)
            )
        } else {
            syncHeadlessTransportService()
        }
    }

    private fun isIgnoringBatteryOptimizations(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            return true
        }
        val context = getApplication<Application>()
        val powerManager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        return powerManager?.isIgnoringBatteryOptimizations(context.packageName) == true
    }

    private fun requestBatteryOptimizationExemptionIfNeeded() {
        if (isPreview) return
        if ((!bleTxEnabled.value && !dirConEnabled.value && !antPlusTxEnabled.value) || batteryOptimizationPromptShownThisSession) {
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !isIgnoringBatteryOptimizations()) {
            batteryOptimizationPromptShownThisSession = true
            requestIgnoreBatteryOptimizations.postValue(Unit)
        }
    }

    fun onBatteryOptimizationRequestCompleted() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            return
        }
        val prompt = if (isIgnoringBatteryOptimizations()) {
            "Battery optimization disabled for Grupetto. BLE reliability should improve while idle."
        } else {
            "Battery optimization is still enabled. If BLE drops after idle, set Grupetto battery to Unrestricted."
        }
        infoPopup.postValue(prompt)
    }

    fun onOverlayPermissionRequestCompleted(wasGranted: Boolean) {
        updatePermissionState()
        if (wasGranted) {
            syncHeadlessTransportService()
        }
        val prompt = if (wasGranted) {
            "Permission granted, click 'Start Overlay' to get started"
        } else {
            "Without this permission the app cannot function"
        }
        infoPopup.postValue(prompt)
    }

}
