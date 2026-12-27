package com.spop.poverlay

import android.app.Application
import android.bluetooth.BluetoothManager
import android.content.Context
import android.os.Build
import com.spop.poverlay.antplus.AntPlusServer
import com.spop.poverlay.ble.BleServer
import com.spop.poverlay.sensor.SensorSelection
import com.spop.poverlay.sensor.interfaces.EquipmentSensorInterface
import com.spop.poverlay.sensor.interfaces.auroraTelemetry
import com.spop.poverlay.sensor.interfaces.LiveEquipment
import com.spop.poverlay.sensor.interfaces.directMachine
import com.spop.poverlay.sensor.interfaces.DummySensorInterface
import com.spop.poverlay.sensor.interfaces.SensorInterface
import com.spop.poverlay.sensor.selectSensorForCurrentDevice
import com.spop.poverlay.util.IsG700CrossTrainer
import com.spop.poverlay.util.readPelotonPlatform
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.afferfree.Machine
import org.afferfree.canProbeG700Bike
import timber.log.Timber

class GrupettoApplication : Application() {
    val emulatedModel by lazy {
        val name = getSharedPreferences("developer", MODE_PRIVATE).getString("emulatedModel", null)
        com.spop.poverlay.sensor.interfaces.EmulatedModel.values().firstOrNull { it.name == name }
    }
    val configurationPreferencesName get() =
        if (emulatedModel == null) ConfigurationRepository.SharedPrefsName else "developer-preview-configuration"

    fun setEmulatedModel(model: com.spop.poverlay.sensor.interfaces.EmulatedModel?) {
        bikeCalibration.setEnabled(false)
        // The activity restarts the process so services and overlay share one immutable device selection.
        sensorInterface.bikeControl?.stop()
        bleServer.stop()
        bleServer.stopDirConOnly()
        antPlusServer.stop()
        powerMeterManager.stop()
        getSharedPreferences("developer", MODE_PRIVATE).edit().putString("emulatedModel", model?.name).commit()
    }
    // Use one detection result for both Bluetooth and every overlay instance.
    internal val platform by lazy { readPelotonPlatform(this) }
    internal val directController by lazy {
        directMachine(platform) {
            val usb = org.afferfree.attachedMachine(this)
            if (usb == Machine.NONE && org.afferfree.isOriginalBike(Build.MODEL)) Machine.BIKE else usb
        }
    }
    val sensorSelection by lazy {
        selectSensorForCurrentDevice(platform, directController, bikeServiceDiscovery.useAfferFree)
    }
    val bikeServiceDiscovery by lazy {
        com.spop.poverlay.sensor.discovery.BikeServiceDiscovery(this, controller = directController)
    }
    internal var liveEquipment: LiveEquipment? = null
        private set
    internal val equipment get() = liveEquipment as? EquipmentSensorInterface

    internal fun requestUsbAccess(automatic: Boolean = false) {
        val sensor = equipment ?: return
        sensorScope.launch(Dispatchers.IO) {
            try { sensor.requestUsbAccess(automatic) }
            catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    android.widget.Toast.makeText(this@GrupettoApplication,
                        "Could not request USB access. ${e.message}", android.widget.Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    // Keep the public Binder's control policy independent of ANT+ trainer support.
    internal val afferFreeTrainer get() = equipment?.bikeControl?.takeUnless { IsG700CrossTrainer }
    lateinit var sensorInterface: SensorInterface
        private set

    lateinit var bleServer: BleServer
        private set

    lateinit var antPlusServer: AntPlusServer
        private set
    lateinit var powerMeterManager: com.spop.poverlay.sensor.power.PowerMeterManager
        private set
    lateinit var bikeCalibration: com.spop.poverlay.calibration.BikeCalibrationManager
        private set
    val boardCalibration by lazy { com.spop.poverlay.calibration.BoardWriteController(this, bikeCalibration) }
    val grupettoCalibration by lazy { com.spop.poverlay.calibration.GrupettoCalibrationManager(this) }
    private val sensorScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)

    val serialNameUpgradeNotice by lazy {
        SerialNameUpgradeNotice(getSharedPreferences("upgrade-notices", MODE_PRIVATE))
    }

    override fun onCreate() {
        super.onCreate()
        // Inspect the old preferences before the activity, overlay or BLE server can
        // generate a serial. This also keeps a boot-started upgrade notice pending.
        serialNameUpgradeNotice.initialize(
            !getSharedPreferences(ConfigurationRepository.SharedPrefsName, MODE_PRIVATE)
                .getString(ConfigurationRepository.Preferences.SerialNumber.key, null).isNullOrEmpty()
        )
        if (BuildConfig.DEBUG) {
            Timber.plant(Timber.DebugTree())
        }

        val bluetoothManager = getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        powerMeterManager = com.spop.poverlay.sensor.power.PowerMeterManager(this)
        // G700 tablets can report V1 telemetry, but their board calibration is unverified.
        bikeCalibration = com.spop.poverlay.calibration.BikeCalibrationManager(this, powerMeterManager.reading,
            emulatedModel == null && bikeServiceDiscovery.selectedProfile() == null &&
                !IsG700CrossTrainer && sensorSelection == SensorSelection.BikeV1 && platform == "v1", grupettoCalibration) {
            equipment
        }
        val bike = createSensorInterface()
        liveEquipment = bike as? LiveEquipment
        sensorInterface = if (emulatedModel == null && !bike.diagnosticsOnly) com.spop.poverlay.sensor.power.ExternalPowerSensorInterface(
            bike, powerMeterManager.reading, sensorScope, android.os.SystemClock::elapsedRealtime
        ) else bike
        bleServer = BleServer(this, bluetoothManager, sensorInterface)
        antPlusServer = AntPlusServer(this, sensorInterface, fitnessControl = equipment?.antPlusTrainer)
    }

    private fun createSensorInterface(): SensorInterface {
        emulatedModel?.let { return com.spop.poverlay.sensor.interfaces.EmulatedSensorInterface(it) }
        bikeServiceDiscovery.selectedProfile()?.takeIf { sensorSelection.acceptsBikeProfile }?.let { profile ->
            return com.spop.poverlay.sensor.discovery.DiscoveredBikeSensorInterface(this, profile,
                bikeServiceDiscovery::connectionStatus)
        }
        // Detection is synchronous and reads Settings.Global["peloton_platform"], the
        // value affernetservice writes from the mainboard USB VID/PID ("prism" = Tread, "aurora" = Tread+,
        // "titan" = Bike+, "caesar" = Row). The tablet model string is NOT usable: Bike+,
        // Tread and Row all ship the Topaz tablet and report PLTN-TTR01. deviceType — and
        // thus the FTMS characteristic BleServer builds at start() — is therefore correct
        // and race-free from the first launch, with zero delay in Application.onCreate.
        // A bind-probe was also unreliable: AffernetService returns a non-null
        // ITreadInterface binder on a bike too.
        val selection = sensorSelection
        // Logged so device routing can be confirmed on hardware without starting the
        // overlay, and so a bug report from an unknown machine identifies itself.
        Timber.i(
            "Device detection: model=%s platform=%s -> %s",
            Build.MODEL, platform, selection
        )
        val forced = bikeServiceDiscovery.useAfferFree
        if (!forced && selection == SensorSelection.Dummy) return DummySensorInterface()
        val machine = directController
        return EquipmentSensorInterface(this, sensorScope, machine ?: Machine.NONE,
            com.spop.poverlay.control.supportsBikeControl(Build.BRAND == "Peloton", platform, Build.MODEL, machine),
            native = selection.nativeReader(forced),
            aurora = if (selection == SensorSelection.TreadPlus && Machine.confirmedAurora(platform))
                auroraTelemetry(forced) else null,
            allowV1Fallback = selection == SensorSelection.BikePlus && canProbeG700Bike(Build.MODEL, platform, machine),
            powerCalibration = grupettoCalibration,
            pauseScans = bikeServiceDiscovery::pauseScans,
            onCalibrationLost = {
                // Finish an in-progress board operation before another reader touches SensorData.
                boardCalibration.state.first { !it.active && !it.busy }
                withContext(Dispatchers.Main.immediate) { bikeCalibration.stopIfCollecting() }
            }
        )
    }
}
