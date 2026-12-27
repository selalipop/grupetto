package org.afferfree

import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Binder
import android.os.Build
import android.os.SystemClock
import android.os.UserManager
import androidx.core.content.ContextCompat
import com.spop.poverlay.util.isG700CrossTrainerModel
import com.spop.poverlay.util.isG700OriginalBike
import com.spop.poverlay.util.readPelotonPlatform
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.shareIn

private val Context.usbResultAction get() = "${packageName}.USB_RESULT"
private fun Context.usb() = getSystemService(Context.USB_SERVICE) as? UsbManager
private fun UsbDevice.machine() = Machine.usb(vendorId, productId)
// Keep an ungranted FTDI device available for an explicit Diagnostics request only.
private fun UsbManager.controller() = UsbPort.find(this) ?:
    deviceList.values.singleOrNull { it.machine() == Machine.BIKE }

/** NONE means no recognized controller. A failed or ambiguous scan cannot rule out Titan. */
internal fun attachedMachine(context: Context): Machine? = try {
    context.usb()?.let { it.controller()?.machine() ?: Machine.NONE }
} catch (_: SecurityException) {
    null
} catch (_: IOException) {
    null
}

internal fun isOriginalBike(model: String, platform: String? = null) =
    Build.VERSION.SDK_INT >= 24 && (SensorDataLink.supports(model) || isG700OriginalBike(model, platform))

/** A permitted FTDI adapter takes priority over the internal port. */
internal fun usesInternalBikeSensor(context: Context): Boolean = try {
    val platform = readPelotonPlatform(context)
    (platform.isNullOrBlank() || Machine.platform(platform) == Machine.BIKE) &&
        isOriginalBike(Build.MODEL, platform) && context.usb()?.let { UsbPort.find(it) } == null
} catch (_: SecurityException) {
    false
} catch (_: IOException) {
    false
}

internal fun canProbeG700Bike(model: String, platform: String?, attached: Machine?) =
    platform.isNullOrBlank() && attached == Machine.NONE && isG700CrossTrainerModel(model)

/** Check again on reconnect, as a controller may have appeared since the initial scan. */
internal fun canProbeSensorData(context: Context) = try {
    Build.VERSION.SDK_INT >= 24 && SensorDataLink.available(context, true) &&
        canProbeG700Bike(Build.MODEL, readPelotonPlatform(context), attachedMachine(context))
} catch (_: SecurityException) {
    false
}

/** Use the reader's exact component and filter checks without binding or opening a port. */
internal fun sensorDataAvailable(context: Context, probe: Boolean): Boolean? =
    if (Build.VERSION.SDK_INT >= 24) SensorDataLink.available(context, probe) else null

private class EquipmentSource(private val context: Context, private val machine: Machine, private val probe: Boolean) {
    private val manager by lazy { context.usb() ?: throw IOException("USB host unavailable") }

    private fun controller(): UsbDevice {
        if (machine.diagnosticsOnly()) throw IOException("Diagnostics only")
        if (probe) throw IOException("Restart Grupetto to identify the USB controller.")
        val device = manager.controller() ?: throw IOException(when (machine) {
            Machine.BIKE -> "No Bike USB adapter or supported built-in Bike sensor found."
            else -> "No ${machine.label} USB controller found."
        })
        val usb = device.machine()
        if (usb != machine) throw IOException("Expected a ${machine.label} USB controller.")
        val platform = readPelotonPlatform(context)
        if (Machine.controller(platform, usb) != machine ||
            (usb == Machine.BIKE && AuroraUsb.reserved(context, device, platform))) {
            throw IOException("Equipment changed. Restart Grupetto.")
        }
        return device
    }

    fun sensorData(): SensorDataLink? {
        if (Build.VERSION.SDK_INT < 24) return null
        if (probe) {
            if (!canProbeSensorData(context)) throw IOException("Bike SensorData unavailable (probe)")
        } else if (!usesInternalBikeSensor(context)) return null
        if (!context.getSystemService(UserManager::class.java).isUserUnlocked) {
            throw IOException("Unlock the tablet to use Bike SensorData")
        }
        if (!probe && !SensorDataLink.available(context, false)) {
            if (context.usb()?.controller() != null) throw UsbPermissionRequired()
            throw IOException("Bike SensorData unavailable (component)")
        }
        return SensorDataLink(context.applicationContext)
    }

    fun open(): UsbPort {
        val device = controller()
        if (!manager.hasPermission(device)) throw UsbPermissionRequired()
        return UsbPort.open(manager, device)
    }

    fun requestAccess(): Boolean {
        val device = controller()
        if (manager.hasPermission(device)) return false
        val intent = Intent(context.usbResultAction).setPackage(context.packageName)
        val result = PendingIntent.getBroadcast(context, 0, intent, PendingIntent.FLAG_IMMUTABLE)
        manager.requestPermission(device, result)
        return true
    }
}

/** Bound only by Grupetto. All consumers share one worker and one physical controller. */
class AfferFreeService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var connection: LocalBinder? = null
    private val usbResult = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            connection?.onUsbPermissionResult()
        }
    }

    override fun onCreate() {
        super.onCreate()
        ContextCompat.registerReceiver(this, usbResult, IntentFilter(usbResultAction),
            ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    internal class LocalBinder(
        scope: CoroutineScope,
        private val reader: AfferFreeReader,
        private val requestPermission: () -> Boolean,
    ) : Binder() {
        val events = reader.events
            .catch { emit(Waiting(it.message ?: "Equipment unavailable")) }
            .buffer(0)
            .shareIn(scope, SharingStarted.WhileSubscribed(), replay = 0)

        private val pendingSince = AtomicLong(-1)

        fun requestAccess() {
            // Ignore double taps, but allow a deliberate retry if Android loses the result
            // (for example when the controller is unplugged with the dialog open).
            val now = SystemClock.elapsedRealtime()
            val previous = pendingSince.get()
            if (previous >= 0 && now - previous < 5_000) return
            if (!pendingSince.compareAndSet(previous, now)) return
            try {
                if (!requestPermission()) onUsbPermissionResult()
            } catch (e: Exception) {
                pendingSince.set(-1)
                throw e
            }
        }

        fun onUsbPermissionResult() {
            pendingSince.set(-1)
            reader.onUsbPermissionResult()
        }

        fun setResistance(level: Int) = reader.setResistance(level)
    }

    override fun onBind(intent: Intent): Binder? {
        val machine = Machine.entries.firstOrNull { it.name == intent.getStringExtra("machine") }
            ?: return null
        if (machine.diagnosticsOnly()) return null
        connection?.let { return it }
        val source = EquipmentSource(this, machine, intent.getBooleanExtra("probeSensorData", false))
        val reader = AfferFreeReader(machine, source::sensorData, open = source::open)
        return LocalBinder(scope, reader, source::requestAccess).also { connection = it }
    }

    override fun onDestroy() {
        unregisterReceiver(usbResult)
        scope.cancel()
        super.onDestroy()
    }
}
