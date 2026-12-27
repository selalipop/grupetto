package com.spop.poverlay.sensor.interfaces

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.IBinder
import android.os.SystemClock
import androidx.core.content.ContextCompat
import com.spop.poverlay.control.BikeSample
import com.spop.poverlay.sensor.power.DisplayPowerSource
import com.spop.poverlay.sensor.power.PowerDisplay
import com.spop.poverlay.sensor.tread.inclinePercentFromRaw
import com.spop.poverlay.sensor.tread.mphFromRaw
import com.spop.poverlay.sensor.tread.treadPower
import java.io.IOException
import kotlin.math.roundToInt
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import org.afferfree.AuroraReader
import org.afferfree.protocol.AuroraStream
import org.afferfree.Machine
import org.afferfree.Reading
import org.afferfree.TreadMetrics
import org.afferfree.Waiting
import org.afferfree.client.AfferFree
import org.afferfree.client.IAfferFree
import org.afferfree.client.IMetricsListener

/** An unknown setting needs USB evidence. A plain Titan setting can also describe FlatIron. */
internal fun directMachine(platform: String?, attached: () -> Machine?): Machine? {
    val family = Machine.platform(platform)
    if (family != Machine.NONE && family != Machine.PLUS) return family
    val usb = attached() ?: return family.takeUnless { it == Machine.NONE }
    return Machine.controller(platform, usb)
}

internal const val AFFERFREE_BIKE_PERMISSION = "org.afferfree.permission.BIKE"

internal data class AfferFreeEndpoint(
    val intent: Intent,
    val managesAffernet: Boolean = false,
    // When Grupetto was installed first, the service can be running without a grant for this client.
    val permissionGranted: Boolean = true,
    val auroraTelemetry: Boolean = false,
)

internal data class ResolvedAfferFreeService(
    val exported: Boolean,
    val managesAffernet: Boolean,
    val permission: String?,
    val auroraTelemetry: Boolean = false,
)

/**
 * Newer standalone readers own the passive binding. A second owner would block their stop fallback.
 * Requires `<queries><package android:name="org.afferfree" /></queries>` in the manifest on API 30+.
 */
internal fun installedAfferFree(context: Context): AfferFreeEndpoint? =
    resolveInstalledAfferFree(
        candidates = listOf(AfferFree.intent(), AfferFree.usbIntent()),
        resolveService = { intent ->
            context.packageManager.resolveService(intent, PackageManager.GET_META_DATA)?.serviceInfo?.let { info ->
                ResolvedAfferFreeService(
                    exported = info.exported,
                    managesAffernet = info.metaData?.getBoolean("org.afferfree.MANAGES_AFFERNET") == true,
                    permission = info.permission,
                    auroraTelemetry = info.metaData?.getBoolean("org.afferfree.AURORA_TELEMETRY") == true,
                )
            }
        },
        isPermissionGranted = { permission ->
            ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
        },
    )

internal fun resolveInstalledAfferFree(
    candidates: List<Intent>,
    resolveService: (Intent) -> ResolvedAfferFreeService?,
    isPermissionGranted: (String) -> Boolean,
): AfferFreeEndpoint? =
    candidates.firstNotNullOfOrNull { intent ->
        val service = resolveService(intent)
        if (service?.exported != true) null else {
            val requiredPermission = service.permission?.takeIf { it.isNotBlank() }
            AfferFreeEndpoint(
                intent = intent,
                managesAffernet = service.managesAffernet,
                // If an older standalone build exports its service without a permission requirement,
                // do not falsely treat it as denied.
                permissionGranted = requiredPermission == null || isPermissionGranted(requiredPermission),
                auroraTelemetry = service.auroraTelemetry,
            )
        }
    }

/** Preserve absence and signed position counts. A missing or mistyped value is never position zero. */
@Suppress("DEPRECATION")
private fun Bundle.optionalInt(key: String) = get(key) as? Int

internal fun Reading.bikeSample() = BikeSample(watts, rpm, resistance,
    receivedMs ?: SystemClock.elapsedRealtime(), actualResistance, motorPosition, powerMode, targetWatts)

internal fun AuroraReader.Sample.reading() = Reading(
    speedTenths = frame().speed(), inclineTenths = frame().grade(), receivedMs = receivedMs(),
    source = source(), aurora = this,
)

internal fun TreadMetrics.reading() = Reading(
    receivedMs = receivedMs(), source = AfferFree.METRICS_SERVICE, treadMetrics = this,
)

internal fun equipmentReading(machine: Machine, sample: Bundle): Reading? {
    if (machine == Machine.AURORA) return when (sample.getString(AfferFree.SOURCE)) {
        AfferFree.METRICS_SERVICE -> TreadMetrics.fromBundle(sample)?.reading()
        else -> AuroraReader.Sample.fromBundle(sample)?.reading()
    }
    if (!AfferFree.isFresh(sample)) return null
    val source = sample.getString(AfferFree.SOURCE) ?: return null
    if (source != AfferFree.USB && (machine != Machine.BIKE ||
            (source != AfferFree.SENSOR_DATA && source != AfferFree.METRICS_SERVICE))) return null
    val reported = sample.getString(AfferFree.MACHINE)
    if (machine == Machine.TREAD && reported == AfferFree.TREAD) {
        val mph = sample.getDouble(AfferFree.SPEED_MPH, Double.NaN)
        val grade = sample.getDouble(AfferFree.GRADE_PERCENT, Double.NaN)
        if (mph !in 0.0..25.5 || grade !in 0.0..25.5) return null
        return Reading(speedTenths = (mph * 10).roundToInt(), inclineTenths = (grade * 10).roundToInt())
    }
    val plus = machine == Machine.PLUS && reported == AfferFree.BIKE_PLUS
    val flat = machine == Machine.FLATIRON && reported == AfferFree.FLATIRON
    if (!plus && !flat && !(machine == Machine.BIKE && reported == AfferFree.BIKE)) return null
    val watts = sample.getDouble(AfferFree.WATTS, Double.NaN)
    val rpm = sample.getInt(AfferFree.RPM, -1)
    val actual = sample.getInt(AfferFree.RESISTANCE, -1)
    val level = if (plus) sample.getInt(AfferFree.TARGET_RESISTANCE, -1) else actual
    if (actual !in 0..100 || level !in 0..100 || watts !in 0.0..2500.0 || rpm !in 0..250) return null
    if (flat) {
        val brake = sample.getInt(AfferFree.BRAKE_POSITION, -1)
        val state = sample.getInt(AfferFree.SYSTEM_STATE, -1)
        if (brake !in 0..640 || state !in 0..255) return null
        return Reading(watts.toFloat(), rpm.toFloat(), level, brakePosition = brake, systemState = state)
    }
    if (!plus && (watts > 2000.0 || rpm > 199)) return null
    if (plus) return Reading(watts.toFloat(), rpm.toFloat(), level,
        actualResistance = actual, motorPosition = sample.optionalInt(AfferFree.MOTOR_POSITION),
        receivedMs = sample.getLong(AfferFree.RECEIVED_MS),
        targetWatts = sample.optionalInt(AfferFree.TARGET_WATTS),
        powerMode = sample.optionalInt(AfferFree.POWER_MODE),
        powerTargetResistance = sample.getFloat(AfferFree.POWER_TARGET_RESISTANCE, Float.NaN).takeIf { it.isFinite() },
        motorDriverId = sample.optionalInt(AfferFree.MOTOR_DRIVER_ID),
        loadCellId = sample.optionalInt(AfferFree.LOAD_CELL_ID))
    // Keep the original sample time for pairing with pedals, including time spent in Binder's queue.
    return Reading(watts.toFloat(), rpm.toFloat(), level, source = source,
        adc = sample.getInt(AfferFree.ADC, -1).takeIf { source != AfferFree.METRICS_SERVICE && it in 1..9999 },
        receivedMs = sample.getLong(AfferFree.RECEIVED_MS))
}

/** One subscription. Drop stale, repeated or mismatched callbacks before they can keep a ride alive. */
internal class InstalledAfferFree(
    private val machine: Machine, private val binder: IBinder, private val managesAffernet: Boolean = false,
) {
    private val service = IAfferFree.Stub.asInterface(binder)
    @Volatile private var received = -1L
    @Volatile private var subscribed = false

    private val packets = callbackFlow<Bundle?> {
        val listener = object : IMetricsListener.Stub() {
            override fun onMetrics(sample: Bundle?) { if (sample != null) trySend(sample) }
            override fun onDisconnected() {
                if (machine == Machine.BIKE) trySend(null) else {
                    subscribed = false
                    close(IOException("AfferFree disconnected"))
                }
            }
        }
        val death = IBinder.DeathRecipient {
            subscribed = false
            close(IOException("AfferFree stopped"))
        }
        binder.linkToDeath(death, 0)
        try {
            subscribed = true
            service.subscribe(listener)
            awaitClose()
        } finally {
            subscribed = false
            received = -1L
            runCatching { service.unsubscribe(listener) }
            runCatching { binder.unlinkToDeath(death, 0) }
        }
    }.buffer(32, BufferOverflow.DROP_OLDEST)

    private var lastPacketTime = 0L
    private var direct: AuroraStream.Progress? = null
    private var lastMetrics: TreadMetrics? = null
    private var lastSequence = -1L
    private var lastWasInternal = false
    val events = packets.mapNotNull { sample ->
        if (sample == null) {
            // Standalone 0.3.0 retries SensorData on this subscription even without
            // MANAGES_AFFERNET. Starting another reader would race it for the same port.
            // Decide in callback order, after validating the preceding measurement.
            if (!managesAffernet && !lastWasInternal) throw IOException("AfferFree disconnected")
            // Repeated offline notices must not extend the no-reading deadline.
            if (received < 0) return@mapNotNull null
            received = -1L
            return@mapNotNull Waiting("Waiting for Bike readings")
        }
        val sequence = sample.getLong(AfferFree.SEQUENCE, -1)
        if (sequence <= lastSequence) return@mapNotNull null
        val reading = equipmentReading(machine, sample)
        if (machine == Machine.AURORA) {
            val update = reading?.treadMetrics
            val live = reading?.aurora
            if (live?.usb() != null) {
                if (lastPacketTime != 0L || lastMetrics != null) throw IOException("Tread+ provider changed")
                val progress = direct ?: AuroraStream.Progress().also { direct = it }
                if (!progress.accept(live.usb(), live.frame().packetTime(), live.receivedMs())) {
                    lastSequence = sequence
                    return@mapNotNull null
                }
            } else if (direct != null) {
                throw IOException("Tread+ USB source changed or expired")
            } else if (update != null) {
                val previous = lastMetrics
                if (previous != null && !update.sameUnits(previous)) throw IOException("MetricsService units changed")
                if (update.updates() <= (previous?.updates() ?: 0L) || update.receivedMs() <= received || lastPacketTime != 0L) {
                    throw IOException("Tread+ metrics stopped advancing")
                }
                lastMetrics = update
            } else {
                if (live == null) throw IOException("Invalid or stale Tread+ readings")
                if (live.frame().packetTime() <= lastPacketTime || live.receivedMs() < received || lastMetrics != null) {
                    throw IOException("Tread+ readings stopped advancing")
                }
                lastPacketTime = live.frame().packetTime()
            }
        }
        reading?.also {
            lastSequence = sequence
            lastWasInternal = it.source != AfferFree.USB
            received = if (it.targetWatts != null || (it.powerMode ?: 0) != 0) -1L
                else sample.getLong(AfferFree.RECEIVED_MS)
        }
    }

    fun setResistance(level: Int): Boolean {
        val latest = received
        if (!subscribed || machine != Machine.PLUS || level !in 0..100 || latest < 0 ||
            SystemClock.elapsedRealtime() - latest !in 0..AfferFree.MAX_AGE_MS) return false
        return runCatching { service.setResistance(level) }.isSuccess
    }
}

/** Both AfferFree implementations already supply complete, coherent measurements. */
internal class AfferFreeSensorInterface(private val machine: Machine, private val share: Boolean) : EquipmentReader() {
    override val deviceType = if (machine == Machine.TREAD || machine == Machine.AURORA) DeviceType.Tread else DeviceType.Bike
    private val readings = MutableSharedFlow<Reading>(replay = 1, extraBufferCapacity = 32,
        onBufferOverflow = BufferOverflow.DROP_OLDEST)
    private val originalBikePower = if (machine == Machine.BIKE) MutableSharedFlow<PowerDisplay>(
        replay = 1, extraBufferCapacity = 32, onBufferOverflow = BufferOverflow.DROP_OLDEST) else null

    fun publish(sample: Reading, corrected: Float? = null) {
        readings.tryEmit(sample)
        val watts = if (machine == Machine.BIKE && corrected != null) corrected else sample.watts
        originalBikePower?.tryEmit(PowerDisplay(watts,
            if (corrected != null) DisplayPowerSource.Corrected else DisplayPowerSource.Bike, sample.watts))
        // Never relay a standalone service back out to another client.
        if (!share) return
        publishFrame {
            val tread = sample.tread
            if (sample.treadMetrics != null) {
                Bundle().also(sample.treadMetrics::writeTo)
            } else if (sample.aurora != null) {
                Bundle().also(sample.aurora::writeTo)
            } else if (tread != null) {
                treadFrame(AfferFree.USB, tread.speed, tread.incline, tread.targetSpeed, tread.targetIncline,
                    tread.maxSpeed, tread.maxIncline, tread.rpm, tread.key, tread.person,
                    if (tread.sleepLock() < 0) null else tread.sleepLock() != 0).apply {
                    if (tread.hasHealth) putInt(AfferFree.TREAD_HEALTH, tread.health)
                    if (tread.eventCount >= 0) {
                        putInt(AfferFree.TREAD_EVENT_COUNT, tread.eventCount)
                        putInt(AfferFree.TREAD_LOG_FLAGS, tread.logFlags)
                        putBoolean(AfferFree.TREAD_LOG_AVAILABLE, tread.logAvailable())
                        putBoolean(AfferFree.TREAD_STOP_EVENT, tread.stopEvent())
                        putInt(AfferFree.WATCHDOG_MAX_IDLE, tread.watchdogMaxIdle)
                        putInt(AfferFree.WATCHDOG_RESETS, tread.watchdogResets)
                    }
                }
            } else if (machine == Machine.FLATIRON) {
                flatironFrame(sample.source, watts, sample.rpm.roundToInt(), sample.actualResistance,
                    sample.brakePosition, sample.systemState)
            } else {
                bikeFrame(sample.source,
                    watts, sample.rpm.roundToInt(), sample.actualResistance,
                    sample.resistance.takeIf { machine == Machine.PLUS }, sample.motorPosition,
                    sample.targetWatts, sample.adc, received = sample.receivedMs ?: SystemClock.elapsedRealtime()).apply {
                    sample.powerMode?.let { putInt(AfferFree.POWER_MODE, it) }
                    sample.powerTargetResistance?.let { putFloat(AfferFree.POWER_TARGET_RESISTANCE, it) }
                    sample.motorDriverId?.let { putInt(AfferFree.MOTOR_DRIVER_ID, it) }
                    sample.loadCellId?.let { putInt(AfferFree.LOAD_CELL_ID, it) }
                }
            }
        }
    }

    // Raw values with unknown units stay on the diagnostic screen. Never pass them to
    // a consumer that expects mph or percent, or use them to calculate power.
    override val nativePower = if (deviceType == DeviceType.Tread) readings.mapNotNull {
        val metrics = it.treadMetrics
        if (metrics == null) treadPower(mphFromRaw(it.speedTenths), inclinePercentFromRaw(it.inclineTenths))
        else if (metrics.hasUnits()) treadPower(metrics.mph().toFloat(), metrics.incline().toFloat()) else null
    } else readings.map { it.watts }
    override val power = originalBikePower?.map { it.watts } ?: nativePower
    override val displayPower = originalBikePower ?: super.displayPower
    override val cadence = readings.map { it.rpm }
    override val resistance = readings.map { it.resistance.toFloat() }
    override val speed = if (deviceType == DeviceType.Tread) readings.mapNotNull {
        val metrics = it.treadMetrics
        if (metrics == null) mphFromRaw(it.speedTenths) else metrics.mph().takeIf(Double::isFinite)?.toFloat()
    } else super.speed
    override val incline = if (deviceType == DeviceType.Tread) readings.mapNotNull {
        val metrics = it.treadMetrics
        if (metrics == null) inclinePercentFromRaw(it.inclineTenths)
        else metrics.incline().takeIf { metrics.inclineUnit().isNotEmpty() }?.toFloat()
    } else super.incline
}
