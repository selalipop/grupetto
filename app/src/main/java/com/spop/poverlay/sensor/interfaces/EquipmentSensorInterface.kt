package com.spop.poverlay.sensor.interfaces

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import com.spop.poverlay.calibration.GrupettoCalibrationManager
import com.spop.poverlay.control.BikeSample
import com.spop.poverlay.sensor.BikeServiceDiagnostics
import com.spop.poverlay.sensor.BoundBikeService
import com.spop.poverlay.sensor.SensorSelection
import com.spop.poverlay.sensor.bikeConnectionHistory
import com.spop.poverlay.sensor.bindBikeService
import com.spop.poverlay.sensor.discovery.BikeProtocol
import com.spop.poverlay.sensor.discovery.BikeServiceEndpoint
import com.spop.poverlay.sensor.discovery.BikeServiceProfile
import com.spop.poverlay.sensor.discovery.firstBikeSample
import com.spop.poverlay.sensor.discovery.monitorBikeFrames
import com.spop.poverlay.sensor.discovery.readBikeDescriptor
import com.spop.poverlay.sensor.metrics.MetricsSensor
import com.spop.poverlay.sensor.metrics.TreadFields
import com.spop.poverlay.sensor.metrics.TreadMetricsResult
import com.spop.poverlay.sensor.metrics.WorkoutMetrics
import com.spop.poverlay.sensor.power.DisplayPowerSource
import com.spop.poverlay.sensor.power.PowerDisplay
import com.spop.poverlay.sensor.v1new.V1BikeService
import com.spop.poverlay.sensor.v1new.V1ServiceCandidate
import com.spop.poverlay.sensor.v1new.discoverV1BikeServices
import com.spop.poverlay.sensor.v1new.selectV1BikeServices
import com.spop.poverlay.sensor.withBikeService
import com.spop.poverlay.util.IsG700CrossTrainer
import com.spop.poverlay.util.windowed
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.ProducerScope
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.afferfree.AfferFreeService
import org.afferfree.AuroraAdjustments
import org.afferfree.AuroraReader
import org.afferfree.EquipmentEvent
import org.afferfree.Machine
import org.afferfree.Reading
import org.afferfree.TreadMetrics
import org.afferfree.Waiting
import org.afferfree.canProbeSensorData
import org.afferfree.client.AfferFree
import org.afferfree.client.IAfferFree
import org.afferfree.usesInternalBikeSensor

private const val AFFERNET = "com.onepeloton.affernetservice"
private const val SENSOR_DATA_HOLD_MS = 3_000L
private fun stockAffernet() = Intent().setClassName(AFFERNET, "$AFFERNET.AffernetService")

private class MissingBikeReadings(cause: TimeoutCancellationException) : Exception("telemetry timed out", cause)

private suspend fun expectReadings(read: suspend () -> Unit) {
    try {
        read()
    } catch (e: TimeoutCancellationException) {
        currentCoroutineContext().ensureActive()
        throw MissingBikeReadings(e)
    }
}

internal enum class EquipmentProvider(val label: String) {
    Affernet("Affernet"), SensorData("SensorData"), Metrics("MetricsService"),
    Installed("Installed AfferFree"), BuiltIn("Built-in AfferFree");
    val afferFree get() = this == Installed || this == BuiltIn
}

internal const val STANDALONE_AFFERFREE_PERMISSION_REASON = "Standalone AfferFree permission not granted"
internal const val STANDALONE_AFFERFREE_PERMISSION_MESSAGE =
    "Standalone AfferFree permission not granted. Update or reinstall Grupetto, or uninstall standalone AfferFree."

/** One observation taken before report generation starts doing package I/O. */
internal data class AuroraSnapshot(val callback: String?, val metrics: TreadMetricsResult, val affernet: String,
    val usb: String? = null)

internal data class EquipmentStatus(
    val message: String, val usbPermissionFor: Machine? = null, val connected: Boolean = false,
    val provider: EquipmentProvider? = null, val calibrationAvailable: Boolean = false,
    val profile: BikeServiceProfile? = null,
    val standalonePermissionDenied: Boolean = false,
    val terminalError: Boolean = false,
    val controller: Machine? = null,
    val treadMetrics: Boolean = false,
    val auroraUsbStatus: String? = null,
    val auroraControls: AuroraAdjustments.Controls? = null,
) {
    val needsBikePlusUsb get() = provider == EquipmentProvider.BuiltIn && usbPermissionFor == Machine.PLUS
    val localAuroraSteps get() = connected && controller == Machine.AURORA && !treadMetrics &&
        auroraControls != null && when (provider) {
            EquipmentProvider.BuiltIn -> auroraUsbStatus != null
            EquipmentProvider.Affernet -> auroraUsbStatus == null
            else -> false
        }

    companion object {
        fun diagnostics(machine: Machine) = EquipmentStatus(
            "${machine.label} detected · Waiting for verified readings", controller = machine)
        val TreadPlus = diagnostics(Machine.AURORA)
    }
}

/** One serial owner across settings, the overlay, recording and transmitters. Each attempt owns
 * its callbacks and binding until it returns. Losing the last subscriber cancels the whole chain. */
internal class EquipmentSensorInterface(
    private val context: Context,
    scope: CoroutineScope,
    private val machine: Machine,
    controlSupported: Boolean,
    private val native: SensorSelection? = null, // null when AfferFree is preferred
    allowV1Fallback: Boolean = false,
    private val discover: () -> List<V1ServiceCandidate> = {
        discoverV1BikeServices(context).filterNot { it.packageName == "${context.packageName}.test" }
    },
    private val installed: () -> AfferFreeEndpoint? = { installedAfferFree(context) },
    private val internalBike: () -> Boolean = {
        if (machine == Machine.NONE && allowV1Fallback) canProbeSensorData(context) else usesInternalBikeSensor(context)
    },
    private val powerCalibration: GrupettoCalibrationManager? = null,
    private val pauseScans: suspend (Boolean) -> Unit = {},
    private val onCalibrationLost: suspend () -> Unit = {},
    private val metricsAvailable: () -> Boolean = { WorkoutMetrics.available(context) },
    private val aurora: AuroraTelemetry? = null,
) : LiveEquipment {
    internal val probeV1 = allowV1Fallback && machine == Machine.NONE &&
        (native == SensorSelection.BikePlus || native == null)
    private val readerMachine = if (probeV1) Machine.BIKE else machine
    private val nativeCalibration = native == SensorSelection.BikeV1 && !IsG700CrossTrainer
    private val diagnostic = native?.diagnostic ?: machine.takeIf { it.diagnosticsOnly() }
    private val flatiron = machine.takeIf { it == Machine.FLATIRON }
    internal val liveAurora = machine == Machine.AURORA && diagnostic == Machine.AURORA && aurora != null
    private val controller = diagnostic ?: flatiron
    // Provisional Tread+ units are displayed locally. Keep the existing restrictions on
    // automatic startup, overlay permissions and broadcasts that cannot carry unit confidence.
    override val diagnosticsOnly = diagnostic != null
    @Volatile private var latestAurora: AuroraReader.Sample? = null

    private val currentTreadMetrics = MutableStateFlow<TreadMetrics?>(null)
    val liveTreadMetrics = currentTreadMetrics.asStateFlow()
    @Volatile private var auroraStockResult = "Not tried"

    internal fun auroraForeground(shown: Boolean) { aurora?.foreground(shown) }

    /** Reuse the active reader. Never combine a new update with an older report's readings. */
    internal fun auroraSnapshot(): AuroraSnapshot? {
        if (!liveAurora) return null
        val current = status.value
        val stock = auroraStockResult
        val usb = aurora?.usb?.result
        val update = currentTreadMetrics.value
        val reading = latestAurora
        val now = SystemClock.elapsedRealtime()
        if (current.connected && current.treadMetrics) {
            val age = update?.let { now - it.receivedMs() }
            if (update == null || age == null || age !in 0 until AfferFree.METRICS_MAX_AGE_MS) {
                return AuroraSnapshot("Tread+ readings expired", TreadMetricsResult("Expired"), stock, usb)
            }
            val fields = TreadFields(update.speedUnit().ifEmpty { "raw" }, update.inclineUnit().ifEmpty { "raw" }, 2)
            return AuroraSnapshot(update.summary(),
                TreadMetricsResult("${update.updates()} updates · ${age} ms ago", fields), stock, usb)
        }
        val callback = when {
            current.connected && reading != null && now - reading.receivedMs() in 0 until AfferFree.maxAgeMs(reading.source()) ->
                reading.summary()
            current.connected -> "Tread+ readings expired"
            current.provider != null -> current.message
            else -> null
        }
        return AuroraSnapshot(callback, aurora?.metrics?.report() ?: TreadMetricsResult(metricsResult), stock,
            if (reading?.usb() != null && current.provider == EquipmentProvider.Installed) "Via installed AfferFree" else usb)
    }

    override val deviceType = when {
        diagnostic == Machine.AURORA -> DeviceType.Tread
        diagnosticsOnly -> DeviceType.Diagnostics
        machine == Machine.TREAD || native == SensorSelection.Tread -> DeviceType.Tread
        else -> DeviceType.Bike
    }
    private val diagnostics = BikeServiceDiagnostics(context)
    private val idle = diagnostic?.let { EquipmentStatus.diagnostics(it) }
        ?: EquipmentStatus("Waiting for equipment", controller = controller)
    private val mutableStatus = MutableStateFlow(idle)
    val status = mutableStatus.asStateFlow()
    @Volatile internal var metricsResult = "Not tried"
        private set
    @Volatile override var holdReadingsUntilMs: Long = 0L
        private set
    @Volatile private var local: AfferFreeService.LocalBinder? = null
    @Volatile private var writer: ((Int) -> Boolean)? = null
    override val bikeControl = if (diagnostic == null && flatiron == null && controlSupported &&
        (machine == Machine.PLUS || native == SensorSelection.BikePlus))
        configuredBikeControl(context) { writer?.invoke(it) == true } else null

    // An unidentified G700 may select read-only V1 or MetricsService after probing Bike+.
    // A confirmed Titan can advertise before the first reading. Control still requires fresh data.
    override val supportsTrainerTargets: Boolean
        get() = bikeControl?.supported == true && (!probeV1 || writer != null)

    // A G700 can try the native Bike+ interface on an unidentified board. Only the
    // Titan platform or its USB controller qualifies that shared trainer for FE-C.
    internal val antPlusTrainer get() = bikeControl?.takeIf { machine == Machine.PLUS }

    // Shared by the console and overlay. A denial must survive activity recreation, service
    // rebinds and reader retries. Only a rider action may ask again in this app process.
    private val usbRequested = AtomicBoolean()

    fun requestUsbAccess(automatic: Boolean = false) {
        val service = local ?: return
        val current = status.value
        if (current.usbPermissionFor == null || (automatic && !current.needsBikePlusUsb)) return
        if (usbRequested.getAndSet(true) && automatic) return
        service.requestAccess()
    }

    private val active = channelFlow<SensorInterface?> {
        val session = Session(this)
        try {
            try { session.connect() } finally { session.releasePassive() }
            // Keep a terminal error visible until the last subscriber leaves.
            awaitCancellation()
        } finally {
            session.clear()
            mutableStatus.value = idle
            if (session.scansPaused) withContext(NonCancellable) { pauseScans(false) }
        }
    }.flowOn(Dispatchers.IO).shareIn(scope,
        SharingStarted.WhileSubscribed(stopTimeoutMillis = 1_000, replayExpirationMillis = 0), replay = 1)

    // Capture can outlive settings and the overlay. Retain the shared reader without
    // collecting a second copy of its per-packet streams or opening another serial port.
    internal fun retainForCapture(scope: CoroutineScope) = active.launchIn(scope)

    private enum class BikeMetrics { Untried, Attempted, Verified }

    private inner class Session(val output: ProducerScope<SensorInterface?>) {
        var scansPaused = false
        private var ticks: Job? = null
        private var capturedDiagnostics = false
        private var passive: BoundBikeService? = null
        private var passiveUnavailable = false
        private var requestedStop = false
        private var bikeMetrics = BikeMetrics.Untried
        private var verifiedBikePlus = false
        private var standaloneAccessDenied = false

        private suspend fun pauseDiscovery() {
            if (scansPaused) return
            scansPaused = true
            pauseScans(true)
        }

        fun releasePassive() {
            passive?.close()
            passive = null
        }

        // Peloton Home can recreate Affernet every 30 s. Its startup probe competes with
        // SensorData. Hold the stock V1 service without registering a callback or reading it.
        private suspend fun prepareSerial() {
            pauseDiscovery()
            if (passive != null || passiveUnavailable || requestedStop) return
            try {
                withTimeout(4_000) {
                    passive = bindBikeService(context) { stockAffernet().setAction(V1BikeService.Affernet.action) }
                }
            } catch (e: Exception) {
                releasePassive()
                currentCoroutineContext().ensureActive()
                if (e is CancellationException && e !is TimeoutCancellationException) throw e
                passiveUnavailable = true
                bikeConnectionHistory.passive(held = false)
                diagnostics.record("Passive Affernet binding unavailable: ${e.message}")
                return
            }
            bikeConnectionHistory.passive(held = true)
            diagnostics.record("Holding Affernet without a callback for Bike SensorData")
            delay(2_000) // Let the initial probe finish before issuing the first serial request.
        }

        private suspend fun stopForSerial() {
            currentCoroutineContext().ensureActive()
            if (requestedStop) return
            requestedStop = true
            releasePassive()
            stopAffernet()
        }

        // Only a telemetry timeout warrants a stop. A failed bind or descriptor check
        // should just advance to the next provider. The reader has unbound before retry.
        private suspend fun readSerial(provider: EquipmentProvider, read: suspend () -> Unit) {
            prepareSerial()
            try {
                read()
            } catch (e: MissingBikeReadings) {
                currentCoroutineContext().ensureActive()
                if (requestedStop) throw e
                clear()
                if (provider == EquipmentProvider.SensorData) {
                    // Stopping Affernet can freeze Peloton's own workout. Listen to that
                    // workout first, after the timed-out SensorData reader has unbound.
                    bikeConnectionHistory.problem(provider, "telemetry timed out", BikeProtocol.SensorData)
                    tryMetrics()
                    // A later loss of a verified workout stream is a separate failure.
                    if (bikeMetrics == BikeMetrics.Verified) return
                }
                bikeConnectionHistory.retrying()
                mutableStatus.value = EquipmentStatus("Retrying without Affernet…", provider = provider)
                stopForSerial()
                read()
            }
        }

        private fun reportFailure(reason: String) {
            if (native != SensorSelection.BikeV1 || capturedDiagnostics || mutableStatus.value.provider?.afferFree == true) {
                diagnostics.record(reason)
                return
            }
            // Capture at most one optional system snapshot per connection, off the handoff path.
            capturedDiagnostics = true
            output.launch { diagnostics.capture(reason) }
        }

        private suspend fun tryOriginal(candidate: V1ServiceCandidate, managed: Boolean = false) {
            val isSensorData = candidate.protocol == V1BikeService.SensorData
            val provider = if (isSensorData) EquipmentProvider.SensorData else EquipmentProvider.Affernet
            val protocol = if (isSensorData) BikeProtocol.SensorData else BikeProtocol.AffernetV1
            val endpoint = BikeServiceEndpoint(candidate.packageName, candidate.className, candidate.protocol.action)
            attempt(provider, candidate.component, protocol) {
                val read = suspend {
                    withOriginalBike(context, candidate, nativeCalibration) { sensor ->
                        expectReadings { monitor(provider, sensor, BikeServiceProfile(endpoint, protocol)) }
                    }
                }
                when {
                    !isSensorData -> read()
                    probeV1 || managed -> {
                        pauseDiscovery()
                        read()
                    }
                    machine == Machine.BIKE -> readSerial(provider, read)
                    else -> read()
                }
            }
        }

        private suspend fun tryMetrics() {
            // The timeout path and the normal fallback share one attempt per session.
            if (bikeMetrics != BikeMetrics.Untried) return
            bikeMetrics = BikeMetrics.Attempted
            val provider = EquipmentProvider.Metrics
            attempt(provider) {
                var failure = "Unavailable"
                metricsResult = "Connecting"
                try {
                    if (!metricsAvailable()) {
                        metricsResult = failure
                        return@attempt
                    }
                    pauseDiscovery()
                    failure = "Bind failed"
                    withBikeService(context, WorkoutMetrics::intent) { binder ->
                        if (readBikeDescriptor(binder) != WorkoutMetrics.ACTION) {
                            failure = "Wrong interface"
                            error(failure)
                        }
                        failure = "Registration failed"
                        WorkoutMetrics.listen(binder) { sensor ->
                            metricsResult = "Waiting for data"
                            try {
                                monitor(provider, sensor)
                            } catch (e: TimeoutCancellationException) {
                                failure = if (mutableStatus.value.connected) "Stream stalled" else sensor.waitingReason
                                throw e
                            }
                        }
                    }
                } catch (e: Exception) {
                    currentCoroutineContext().ensureActive()
                    if (e is CancellationException && e !is TimeoutCancellationException) throw e
                    metricsResult = if (e is SecurityException) "Access denied" else failure
                    throw IllegalStateException(metricsResult, e)
                } finally {
                    if (!currentCoroutineContext().isActive) metricsResult = "Session ended"
                }
            }
        }

        private suspend fun tryInstalled(endpoint: AfferFreeEndpoint, managed: Boolean) {
            pauseDiscovery()
            attempt(EquipmentProvider.Installed) {
                val read = suspend {
                    try {
                        withBikeService(context, { endpoint.intent }) { binder ->
                            check(readBikeDescriptor(binder) == IAfferFree.DESCRIPTOR) { "Unexpected AfferFree interface" }
                            val client = InstalledAfferFree(readerMachine, binder, managed)
                            // Standalone may be in its 8 s backoff or trying its own stop fallback.
                            val timeout = if (managed) 15.seconds else 10.seconds
                            expectReadings {
                                if (liveAurora) readDirect(EquipmentProvider.Installed, client.events.freshAurora())
                                else readDirect(EquipmentProvider.Installed, client.events.timeout(timeout), client::setResistance)
                            }
                        }
                    } catch (e: SecurityException) {
                        standaloneAccessDenied = true
                        throw e
                    }
                }
                when {
                    managed || probeV1 || liveAurora -> read()
                    machine == Machine.BIKE && endpoint.intent.action == AfferFree.ACTION_EQUIPMENT && internalBike() ->
                        readSerial(EquipmentProvider.Installed, read)
                    else -> {
                        releasePassive()
                        stopAffernet()
                        read()
                    }
                }
            }
        }

        private suspend fun standalonePermissionBlocked() {
            releasePassive()
            if (scansPaused) {
                pauseScans(false)
                scansPaused = false
            }
            if (!standaloneAccessDenied) {
                bikeConnectionHistory.problem(EquipmentProvider.Installed, STANDALONE_AFFERFREE_PERMISSION_REASON)
            }
            diagnostics.record("Standalone AfferFree detected without $AFFERFREE_BIKE_PERMISSION grant; skipping built-in reader")
            mutableStatus.value = EquipmentStatus(
                message = STANDALONE_AFFERFREE_PERMISSION_MESSAGE,
                provider = EquipmentProvider.Installed,
                standalonePermissionDenied = true,
                terminalError = true,
                controller = controller,
            )
        }

        private suspend fun noController() {
            if (scansPaused) {
                pauseScans(false)
                scansPaused = false
            }
            bikeConnectionHistory.noController()
            mutableStatus.value = EquipmentStatus(
                "Native service unavailable. No supported AfferFree controller detected.",
                terminalError = true,
            )
        }

        // Never send an Aurora adapter into the Bike or Prism readers. Respect an existing USB owner
        // before doing anything that could auto-create the stock service.
        // Cancelling collectLatest releases the entire current session on a platform change.
        private suspend fun connectAurora(route: AuroraTelemetry) {
            suspend fun standalone() {
                val endpoint = try {
                    installed()?.takeIf { it.permissionGranted }
                } catch (denied: SecurityException) {
                    null
                }
                if (endpoint?.auroraTelemetry == true && endpoint.intent.action == AfferFree.ACTION_EQUIPMENT) {
                    tryInstalled(endpoint, managed = false)
                }
            }
            try {
                route.confirmed.collectLatest { confirmed ->
                    route.usb?.end()
                    auroraStockResult = "Not tried"
                    metricsResult = "Not tried"
                    route.metrics?.clear()
                    if (!confirmed) {
                        mutableStatus.value = idle
                        return@collectLatest
                    }
                    var retry = 1_000L
                    while (currentCoroutineContext().isActive) {
                        val started = SystemClock.elapsedRealtime()
                        val owned = route.usb?.occupied() == true
                        if (route.preferInstalled || owned) standalone()
                        if (owned || (route.preferInstalled && route.usb?.occupied() == true)) {
                            mutableStatus.value = EquipmentStatus("Tread+ USB in use · waiting for AfferFree",
                                provider = EquipmentProvider.Installed, controller = machine)
                            delay(2_000)
                            continue
                        }
                        if (route.canOpenUsb) route.usb?.let { usb ->
                            attempt(EquipmentProvider.BuiltIn) {
                                readDirect(EquipmentProvider.BuiltIn, usb.readings)
                            }
                        }
                        auroraStockResult = "Connecting"
                        attempt(EquipmentProvider.Affernet) {
                            readDirect(EquipmentProvider.Affernet, route.stock)
                        }
                        // The stock descriptor can be inaccessible to both apps. Try the
                        // independent workout stream before repeating that path in standalone.
                        route.metrics?.let { reader ->
                            metricsResult = "Connecting"
                            attempt(EquipmentProvider.Metrics) {
                                readDirect(EquipmentProvider.Metrics, reader.readings.map { it.reading() }.freshAurora())
                            }
                        }
                        if (!route.preferInstalled) standalone()
                        if (SystemClock.elapsedRealtime() - started >= 30_000) retry = 1_000L
                        delay(retry)
                        retry = (retry * 2).coerceAtMost(30_000)
                    }
                }
            } catch (blocked: SecurityException) {
                mutableStatus.value = EquipmentStatus("Tread+ platform check blocked", controller = machine)
            } finally {
                route.usb?.end()
            }
        }

        suspend fun connect() {
            if (liveAurora) return connectAurora(checkNotNull(aurora))
            if (diagnosticsOnly) return
            metricsResult = "Not tried"
            when (native) {
                SensorSelection.BikePlus -> attempt(EquipmentProvider.Affernet, protocol = BikeProtocol.AffernetBikePlus) {
                    withBikePlus(context, { bikeControl?.acceptSample(it) }) { sensor, endpoint ->
                        monitor(EquipmentProvider.Affernet, sensor,
                            endpoint?.let { BikeServiceProfile(it, BikeProtocol.AffernetBikePlus) }, sensor::setResistance)
                    }
                }
                SensorSelection.FlatIron -> attempt(EquipmentProvider.Affernet) {
                    withBikePlus(context, {}, flatiron = true) { sensor, _ ->
                        monitor(EquipmentProvider.Affernet, sensor)
                    }
                }
                SensorSelection.Tread -> attempt(EquipmentProvider.Affernet) {
                    withTread(context) { monitor(EquipmentProvider.Affernet, it) }
                }
                else -> Unit
            }
            // A dropout on an established Bike+ is not evidence of a different machine.
            if (probeV1 && verifiedBikePlus) return noController()
            var sensorData = emptyList<V1ServiceCandidate>()
            val tryV1 = native == SensorSelection.BikeV1 || (probeV1 && native == SensorSelection.BikePlus)
            if (tryV1) {
                val candidates = try {
                    val discovered = discover()
                    discovered.forEach {
                        diagnostics.record("Discovered ${it.protocol}: ${it.component} process=${it.processName} " +
                            "uid=${it.uid} permission=${it.permission ?: "none"} accessible=${it.accessible} system=${it.systemApp}")
                    }
                    selectV1BikeServices(discovered)
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    reportFailure("Bike service discovery failed: ${e.message}")
                    emptyList()
                }
                if (candidates.isEmpty()) {
                    bikeConnectionHistory.noServices()
                    reportFailure("No accessible original Bike services")
                }
                val (affernet, serial) = candidates.partition { it.protocol == V1BikeService.Affernet }
                for (candidate in affernet) tryOriginal(candidate)
                sensorData = serial
            }
            // Check metadata only. A standalone reader started at boot may already
            // manage Affernet, so give SensorData one bounded attempt without a hold or stop.
            val standalone = if (readerMachine == Machine.NONE) null else try {
                installed()?.takeIf { !probeV1 || it.intent.action == AfferFree.ACTION_EQUIPMENT }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                diagnostics.record("AfferFree discovery failed: ${e.message}")
                null
            }
            val standaloneManagesAffernet = readerMachine == Machine.BIKE && standalone?.managesAffernet == true
            val standalonePermitted = standalone?.permissionGranted == true
            val standaloneDenied = standalone != null && !standalonePermitted
            val managed = standaloneManagesAffernet && standalonePermitted
            // Never open SensorData while standalone AfferFree is installed without permission:
            // that would race standalone for the serial port or block its stop fallback.
            // Read-only MetricsService remains safe to try.
            if (!standaloneDenied) {
                for (candidate in sensorData) {
                    tryOriginal(candidate, managed)
                    if (managed || bikeMetrics == BikeMetrics.Verified) break
                }
            }
            if (tryV1 && (readerMachine == Machine.BIKE || readerMachine == Machine.NONE)) tryMetrics()
            if (standalone != null && standalonePermitted) tryInstalled(standalone, managed)
            if (standaloneDenied || standaloneAccessDenied) {
                return standalonePermissionBlocked()
            }
            if (readerMachine == Machine.NONE && native != null) return noController()
            if (probeV1 && !internalBike()) return noController()
            if (readerMachine != Machine.NONE) pauseDiscovery()
            attempt(EquipmentProvider.BuiltIn) {
                if (machine == Machine.BIKE && internalBike()) prepareSerial()
                else if (machine != Machine.NONE) {
                    releasePassive()
                    stopAffernet()
                }
                withBikeService(context, {
                    Intent(context, AfferFreeService::class.java).putExtra("machine", readerMachine.name)
                        .putExtra("probeSensorData", probeV1)
                }) { binder ->
                    val service = binder as AfferFreeService.LocalBinder
                    local = service
                    try {
                        readDirect(EquipmentProvider.BuiltIn, service.events, service::setResistance)
                    } finally {
                        local = null
                    }
                }
            }
            if (probeV1) noController()
        }

        private suspend fun attempt(provider: EquipmentProvider, name: String = provider.label,
            protocol: BikeProtocol? = null, run: suspend () -> Unit) {
            currentCoroutineContext().ensureActive()
            mutableStatus.value = EquipmentStatus("Connecting to ${provider.label}…", provider = provider, controller = controller)
            var failure: EquipmentStatus? = null
            try {
                run()
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                if (e is CancellationException && e !is TimeoutCancellationException) throw e
                val reason = if (e is TimeoutCancellationException) "telemetry timed out" else e.message ?: e.javaClass.simpleName
                bikeConnectionHistory.problem(provider, if (e is SecurityException) "access denied" else reason, protocol)
                if (liveAurora) {
                    if (provider == EquipmentProvider.Affernet) auroraStockResult = reason
                    if (provider == EquipmentProvider.Metrics) metricsResult = reason
                }
                reportFailure("$name unavailable: $reason")
                failure = EquipmentStatus("${provider.label} unavailable · $reason", provider = provider, controller = controller)
            } finally {
                clear()
            }
            failure?.let { mutableStatus.value = it }
        }

        private suspend fun monitor(provider: EquipmentProvider, sensor: SensorInterface,
            profile: BikeServiceProfile? = null, write: ((Int) -> Boolean)? = null) {
            firstBikeSample(sensor)
            if (provider == EquipmentProvider.Metrics) {
                bikeMetrics = BikeMetrics.Verified
                releasePassive()
            }
            if (native == SensorSelection.BikePlus && write != null) verifiedBikePlus = true
            val endpoint = profile?.endpoint
            val name = endpoint?.component ?: provider.label
            diagnostics.record("Telemetry verified from $name")
            select(provider, sensor, write, profile = profile, calibration = nativeCalibration &&
                endpoint?.packageName == AFFERNET && provider == EquipmentProvider.Affernet)
            monitorBikeFrames(sensor)
        }

        private suspend fun readDirect(provider: EquipmentProvider, events: Flow<EquipmentEvent>,
            write: ((Int) -> Boolean)? = null) = coroutineScope {
            val sensor = AfferFreeSensorInterface(readerMachine, share = provider == EquipmentProvider.BuiltIn ||
                (liveAurora && (provider == EquipmentProvider.Affernet || provider == EquipmentProvider.Metrics)))
            val originalBike = readerMachine == Machine.BIKE
            val calibrationSupported = originalBike && !probeV1 && !IsG700CrossTrainer
            var lastSource: String? = null
            var verified = false
            var failedRounds = 0
            val lock = Mutex()
            var expiry: Job? = null
            var pending: Waiting?

            suspend fun showWaiting(event: Waiting) {
                clear()
                bikeConnectionHistory.problem(provider, event.reason, waiting = true)
                mutableStatus.value = EquipmentStatus("${provider.label} · ${event.reason}",
                    usbPermissionFor = machine.takeIf { event.needsPermission }, provider = provider, controller = controller)
            }

            fun releaseHold() {
                expiry?.cancel()
                expiry = null
                holdReadingsUntilMs = 0L
            }

            // Keep the existing shared values across a short SensorData gap. Never republish a
            // packet or move its timestamp forward. One sleeper follows the last valid frame.
            fun holdSensorData(received: Long) {
                pending = null
                holdReadingsUntilMs = received + SENSOR_DATA_HOLD_MS
                if (expiry != null) return
                expiry = launch {
                    var remaining = received + SENSOR_DATA_HOLD_MS - SystemClock.elapsedRealtime()
                    while (isActive) {
                        delay(remaining)
                        lock.withLock {
                            remaining = holdReadingsUntilMs - SystemClock.elapsedRealtime()
                            if (remaining <= 0) {
                                expiry = null
                                showWaiting(pending ?: Waiting("Waiting for Bike readings"))
                                return@launch
                            }
                        }
                    }
                }
            }

            suspend fun handle(event: EquipmentEvent) {
                when (event) {
                    is Waiting -> {
                        // Do not strand diagnostics in an unverified reader's retry loop.
                        if (probeV1 && !verified) error(event.reason)
                        val lostConnection = mutableStatus.value.connected
                        if (expiry != null && !event.needsPermission) pending = event
                        else {
                            releaseHold()
                            showWaiting(event)
                        }
                        // The built-in reader can retry a live SensorData round before rebinding.
                        if (originalBike && !probeV1 && event.failedSensorRounds > 0) {
                            failedRounds += event.failedSensorRounds
                            if (failedRounds == 2) stopForSerial()
                        } else if (lostConnection && !originalBike) stopAffernet()
                    }
                    is Reading -> {
                        val sensorData = event.source == AfferFree.SENSOR_DATA
                        val metrics = event.source == AfferFree.METRICS_SERVICE
                        check(!probeV1 || sensorData || metrics) { "Expected internal Bike readings during G700 detection" }
                        // A standalone service may switch readers on the same subscription,
                        // even while we are holding the last SensorData reading across a gap.
                        if (lastSource != null && lastSource != event.source) clear()
                        lastSource = event.source
                        val canCalibrate = calibrationSupported && !metrics
                        verified = true
                        failedRounds = 0
                        if (passive != null && !sensorData) releasePassive()
                        val corrected = if (originalBike) {
                            val received = event.receivedMs ?: SystemClock.elapsedRealtime()
                            if (sensorData) holdSensorData(received) else releaseHold()
                            powerCalibration?.takeIf { canCalibrate }?.afferFreePower(received, event.watts.toDouble(),
                                event.rpm.toDouble(), event.resistance, event.adc)
                        } else null
                        if (liveAurora) {
                            check(event.aurora != null || event.treadMetrics != null)
                            latestAurora = event.aurora
                            currentTreadMetrics.value = event.treadMetrics
                            if (provider == EquipmentProvider.Affernet) auroraStockResult = "Live"
                        }
                        sensor.publish(event, corrected)
                        if (!mutableStatus.value.connected) {
                            val source = when {
                                event.aurora?.usb() != null -> "Tread+ USB · estimated power"
                                liveAurora && metrics -> if (provider == EquipmentProvider.Installed)
                                    "Tread+ via MetricsService · read only" else "Tread+ read only"
                                liveAurora && provider == EquipmentProvider.Affernet && AuroraAdjustments.supported() ->
                                    "Tread+ · provisional mph · estimated power"
                                liveAurora -> "Tread+ read only · provisional mph · estimated power"
                                sensorData -> "SensorData"
                                metrics -> "MetricsService"
                                else -> "USB"
                            }
                            select(provider, sensor, write.takeIf { readerMachine == Machine.PLUS }, " · $source",
                                calibration = canCalibrate)
                        }
                        event.aurora?.let { sample ->
                            val usb = sample.usb()
                            val result = when {
                                usb == null -> null
                                provider == EquipmentProvider.Installed -> when (usb.watchdog()) {
                                    255 -> "Hardware locked · AfferFree owns USB"
                                    1 -> "Hardware unlocked · AfferFree owns USB"
                                    else -> "Hardware lock unknown · AfferFree owns USB"
                                }
                                else -> aurora?.usb?.result
                            }
                            val controls = when {
                                provider == EquipmentProvider.BuiltIn && usb != null -> AuroraAdjustments.controls(true)
                                provider == EquipmentProvider.Affernet && usb == null -> AuroraAdjustments.controls(false)
                                else -> null
                            }
                            val current = mutableStatus.value
                            if (result != current.auroraUsbStatus || controls != current.auroraControls) {
                                mutableStatus.value = current.copy(auroraUsbStatus = result, auroraControls = controls)
                            }
                        }
                        if (readerMachine == Machine.PLUS) {
                            bikeControl?.acceptSample(event.bikeSample())
                        }
                    }
                }
            }
            try {
                events.collect { event ->
                    if (originalBike) lock.withLock { handle(event) } else handle(event)
                }
            } finally {
                releaseHold()
                if (liveAurora) clear()
            }
        }

        private suspend fun select(provider: EquipmentProvider, sensor: SensorInterface,
            write: ((Int) -> Boolean)?, detail: String = "", calibration: Boolean = false, profile: BikeServiceProfile? = null) {
            writer = write
            if (bikeControl != null && write != null) ticks = output.launch { bikeControl.runTicks() }
            bikeConnectionHistory.connected(provider, profile?.protocol, detail)
            if (provider == EquipmentProvider.Metrics) metricsResult = "Live"
            mutableStatus.value = EquipmentStatus("${provider.label} connected$detail", connected = true,
                provider = provider, calibrationAvailable = calibration, profile = profile, controller = controller,
                treadMetrics = currentTreadMetrics.value != null)
            output.send(sensor)
        }

        suspend fun clear() {
            latestAurora = null
            currentTreadMetrics.value = null
            holdReadingsUntilMs = 0L
            writer = null
            ticks?.cancel()
            ticks = null
            bikeControl?.acceptSample(null)
            val previous = mutableStatus.value
            if (previous.connected) {
                mutableStatus.value = idle
                output.trySend(null)
                if (previous.calibrationAvailable && previous.provider?.afferFree == true) {
                    powerCalibration?.clearVerification()
                }
                if (previous.calibrationAvailable && output.isActive) onCalibrationLost()
            }
        }
    }

    /** Explicit stop is idempotent and never starts an absent service. Android can retain a
     * service bound by another client, so successful telemetry is still required after the stop. */
    private suspend fun stopAffernet() {
        if (diagnostic != null || flatiron != null) return
        try {
            if (!context.stopService(stockAffernet())) return
            bikeConnectionHistory.stopRequested(denied = false)
            diagnostics.record("Requested Affernet stop for equipment readings")
            if (Build.VERSION.SDK_INT < 34) {
                // Allow onDestroy to return the UART before clearing the cached process.
                delay(300)
                val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
                manager.killBackgroundProcesses(AFFERNET)
            }
        } catch (e: SecurityException) {
            bikeConnectionHistory.stopRequested(denied = true)
            diagnostics.record("Android denied stopping Affernet: ${e.message}")
        }
    }

    // Clear stale output once on a disconnect. Reset the spike filter at every provider change.
    override val frames = active.equipmentFrames()
    override val power = active.flatMapLatest { it?.power ?: flowOf(0f) }
    override val nativePower = active.flatMapLatest { it?.nativePower ?: flowOf(0f) }
    override val displayPower = active.flatMapLatest {
        it?.displayPower ?: flowOf(PowerDisplay(0f, DisplayPowerSource.Unavailable))
    }
    override val cadence = active.flatMapLatest { it?.cadence ?: flowOf(0f) }
    override val resistance = active.flatMapLatest {
        when {
            it == null -> flowOf(0f)
            flatiron != null || it is AfferFreeSensorInterface || it is MetricsSensor || deviceType == DeviceType.Tread -> it.resistance
            else -> it.resistance.windowed(3, 1, true) { readings -> readings.min() }
        }
    }
    override val speed = if (deviceType == DeviceType.Tread)
        active.flatMapLatest { it?.speed ?: flowOf(0f) } else super.speed
    override val incline = if (deviceType == DeviceType.Tread)
        active.flatMapLatest { it?.incline ?: flowOf(0f) } else super.incline
}
