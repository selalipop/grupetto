package com.spop.poverlay.sensor.interfaces

import android.content.Context
import android.database.ContentObserver
import android.os.SystemClock
import android.provider.Settings
import com.spop.poverlay.sensor.metrics.LiveTreadMetrics
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.produceIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeout
import org.afferfree.AuroraReader
import org.afferfree.AuroraUsb
import org.afferfree.EquipmentEvent
import org.afferfree.Machine
import org.afferfree.Reading
import org.afferfree.client.AfferFree

/** Keep one worker for the lifetime of the USB session, including cancellation during acquisition. */
internal interface DirectAurora {
    val readings: Flow<Reading>
    val result: String?
    val permissionMissing: Boolean get() = false
    fun occupied(): Boolean
    fun foreground(shown: Boolean): Boolean
    fun end() {}
}

private class G700Reader(context: Context) : DirectAurora {
    private val usb = AuroraUsb(context)
    override val result get() = usb.result()
    override val permissionMissing get() = usb.permissionMissing()
    override fun occupied() = AuroraUsb.occupied()
    override fun foreground(shown: Boolean) = usb.foreground(shown)
    override fun end() = usb.end()
    override val readings = flow {
        var session: AuroraUsb.Session? = null
        try {
            val link = runInterruptible { usb.open()?.also { session = it } } ?: return@flow
            while (currentCoroutineContext().isActive) {
                emit(runInterruptible { link.next() }.reading())
            }
        } finally {
            session?.close()
        }
    }
}

/** All routes depend on the same confirmed platform. A tablet model or USB ID is insufficient. */
internal class AuroraTelemetry(
    val preferInstalled: Boolean, confirmed: Flow<Boolean>, val stock: Flow<Reading>,
    val metrics: LiveTreadMetrics? = null,
    val usb: DirectAurora? = null,
) {
    private val launched = MutableStateFlow(0L)
    val confirmed = if (usb == null) confirmed else confirmed.combine(launched) { identified, _ -> identified }
    val canOpenUsb get() = launched.value != 0L

    fun foreground(shown: Boolean) {
        val reader = usb ?: return
        // A denial can leave a fallback subscribed indefinitely. Retry it on a new visit,
        // without restarting an already live stream on an ordinary resume.
        val retryPermission = shown && reader.permissionMissing
        if (reader.foreground(shown) && (!canOpenUsb || retryPermission)) launched.value++
    }
}

internal fun Context.auroraTelemetry(preferInstalled: Boolean): AuroraTelemetry {
    val changes = callbackFlow {
        val observer = object : ContentObserver(null) {
            override fun onChange(selfChange: Boolean) { trySend(Unit) }
        }
        try {
            for (key in listOf(Machine.PLATFORM, Machine.VARIANT)) {
                contentResolver.registerContentObserver(Settings.Global.getUriFor(key), false, observer)
            }
            trySend(Unit)
            awaitClose()
        } finally {
            contentResolver.unregisterContentObserver(observer)
        }
    }.conflate().map { AuroraReader.identified(this) }
    val readings = flow {
        AuroraReader.open(this@auroraTelemetry).use { reader ->
            while (currentCoroutineContext().isActive) {
                emit(runInterruptible { reader.next() }.reading())
            }
        }
    }
    return AuroraTelemetry(preferInstalled, changes, readings, LiveTreadMetrics(applicationContext), G700Reader(this))
}

// Allow cold startup, then expire against the original receipt time even when Binder was busy.
// A timeout or disconnect cancels the subscription before switching providers.
internal fun Flow<EquipmentEvent>.freshAurora(): Flow<Reading> = flow {
    coroutineScope {
        val packets = this@freshAurora.buffer(0).produceIn(this)
        var deadline = SystemClock.elapsedRealtime() + 6_000
        while (isActive) {
            val event = withTimeout(deadline - SystemClock.elapsedRealtime()) { packets.receive() }
            check(event is Reading && (event.aurora != null || event.treadMetrics != null)) { "Expected Tread+ readings" }
            deadline = checkNotNull(event.receivedMs) + AfferFree.maxAgeMs(event.source)
            check(SystemClock.elapsedRealtime() < deadline) { "Tread+ readings timed out" }
            emit(event)
        }
    }
}
