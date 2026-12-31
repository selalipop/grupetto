package com.spop.poverlay.sensor.interfaces

import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.os.Binder
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Messenger
import android.os.Parcel
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import com.spop.poverlay.antplus.AntPlusServer
import com.spop.poverlay.antplus.FitnessEquipment
import com.spop.poverlay.calibration.*
import com.spop.poverlay.control.BikeSample
import com.spop.poverlay.control.ControlMode
import com.spop.poverlay.control.supportsBikeControl
import com.spop.poverlay.sensor.SensorSelection
import com.spop.poverlay.sensor.afferfree.AfferFreeApi
import com.spop.poverlay.sensor.metrics.LiveTreadMetrics
import com.spop.poverlay.sensor.discovery.BikeProtocol
import com.spop.poverlay.sensor.power.DisplayPowerSource
import com.spop.poverlay.sensor.power.ExternalPowerReading
import com.spop.poverlay.sensor.power.ExternalPowerSensorInterface
import com.spop.poverlay.sensor.power.PowerDisplay
import com.spop.poverlay.sensor.selectSensorForDevice
import com.spop.poverlay.sensor.v1new.V1BikeService
import com.spop.poverlay.sensor.v1new.V1ServiceCandidate
import com.spop.poverlay.sensor.v2.BikePlusCombinedSensor
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import org.afferfree.AfferFreeReader
import org.afferfree.AfferFreeService
import org.afferfree.AuroraReader
import org.afferfree.ControllerCallback
import org.afferfree.protocol.AuroraStream
import org.afferfree.Machine
import org.afferfree.Reading
import org.afferfree.SensorDataTest
import org.afferfree.TreadMetrics
import org.afferfree.UsbPermissionRequired
import org.afferfree.client.AfferFree
import org.afferfree.client.IAfferFree
import org.afferfree.client.IMetricsListener
import org.junit.Assert.*
import org.junit.Test

private const val METRICS_PACKAGE = "com.onepeloton.workoutservices.app"
private const val METRICS_ACTION = "com.onepeloton.workoutservices.metrics.IMetricsServiceInterface"
private const val METRICS_CALLBACK = "com.onepeloton.workoutservices.metrics.IMetricsServiceCallback"

class EquipmentFallbackTest {
    private abstract class FixtureApi : IAfferFree.Stub() {
        override fun getConnectionError(): String? = null
        override fun setTargetPower(watts: Int) = fail()
        override fun stopTargetPower() = fail()
        override fun setMotorPosition(position: Int) = fail()
        override fun homeMotor() = fail()
        override fun calibrateBike() = fail()
        override fun setSpeed(tenthsMph: Int) = fail()
        override fun setIncline(tenthsPercent: Int) = fail()
        override fun stopBelt() = fail()
    }

    private fun sample() = Bundle().apply {
        putString(AfferFree.MACHINE, AfferFree.BIKE)
        putString(AfferFree.SOURCE, AfferFree.SENSOR_DATA)
        putLong(AfferFree.RECEIVED_MS, SystemClock.elapsedRealtime())
        putLong(AfferFree.SEQUENCE, 1L)
        putDouble(AfferFree.WATTS, 197.5)
        putInt(AfferFree.RPM, 70)
        putInt(AfferFree.RESISTANCE, 41)
    }

    private enum class Passive { Available, Denied, Missing }
    private enum class Metrics { Missing, OneSample, Silent, Denied, Mismatch }

    private fun sendMetrics(callback: IBinder, watts: Double) {
        val event = Parcel.obtain()
        try {
            event.writeInterfaceToken(METRICS_CALLBACK)
            event.writeInt(1)
            Bundle().apply {
                putString("metrics_callback_type_name", "METRICS")
                putSerializable("metrics_bike_map", hashMapOf(
                    "power" to hashMapOf("current" to watts),
                    "cadence" to hashMapOf("current" to 87.0),
                    "resistance" to hashMapOf("current" to 45.0),
                ))
            }.writeToParcel(event, 0)
            callback.transact(1, event, null, IBinder.FLAG_ONEWAY)
        } finally {
            event.recycle()
        }
    }

    /** Only the test APK can receive real binds. Intercept the stock component even on a real Bike. */
    private inner class Fixture(val v1: String? = null, val legacy: Boolean = false, val plus: Boolean = false) :
        ContextWrapper(InstrumentationRegistry.getInstrumentation().targetContext) {
        val calls = CopyOnWriteArrayList<String>()
        private val bound = ConcurrentHashMap<ServiceConnection, String>()
        @Volatile var listener: IMetricsListener? = null
        @Volatile var installedDeath: IBinder.DeathRecipient? = null
        var builtIn: AfferFreeService.LocalBinder? = null
        var passive = Passive.Available
        val passiveConnected = CompletableDeferred<Unit>()
        var managesAffernet = false
        var installedPermissionGranted = true
        var installedBindFails = false
        var installedBindThrowsSecurity = false
        var anotherSensorData = false
        var installedSample = { sample() }
        var silentUntilStop = false
        var singleSensorSample = false
        var singlePlusSample = false
        var stopDenied = false
        var metrics = Metrics.Missing
        var metricsLookups = 0
        @Volatile var metricsCallback: IBinder? = null
        fun metricsAvailable(): Boolean {
            metricsLookups++
            return metrics != Metrics.Missing
        }
        private val metricsBinder = object : Binder() {
            init { attachInterface(null, METRICS_ACTION) }
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                if (code != 3 && code != 4) {
                    calls += "unexpected Metrics transaction $code"
                    return false
                }
                data.enforceInterface(METRICS_ACTION)
                val callback = checkNotNull(data.readStrongBinder())
                assertEquals(0, data.dataAvail())
                if (code == 3) {
                    calls += "register Metrics"
                    assertNull(metricsCallback)
                    metricsCallback = callback
                    if (metrics == Metrics.OneSample) sendMetrics(callback, 216.5)
                } else {
                    calls += "unregister Metrics"
                    assertSame(metricsCallback, callback)
                    metricsCallback = null
                }
                checkNotNull(reply).writeNoException()
                return true
            }
        }
        private val silent get() = silentUntilStop && "stop Affernet" !in calls
        private val stock = object : Binder() {
            init { attachInterface(null, V1BikeService.Affernet.descriptor) }
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                calls += "unexpected passive transaction $code"
                return false
            }
        }
        private val api = object : FixtureApi() {
            override fun linkToDeath(recipient: IBinder.DeathRecipient, flags: Int) {
                installedDeath = recipient
            }
            override fun unlinkToDeath(recipient: IBinder.DeathRecipient, flags: Int): Boolean {
                assertSame(installedDeath, recipient)
                installedDeath = null
                return true
            }
            override fun getLatest(): Bundle? = null
            override fun subscribe(listener: IMetricsListener) {
                calls += "subscribe"
                this@Fixture.listener = listener
                if (!silent) listener.onMetrics(installedSample())
            }
            override fun unsubscribe(listener: IMetricsListener) {
                calls += "unsubscribe"
                this@Fixture.listener = null
            }
            override fun setResistance(percent: Int) = fail("Unexpected motor command")
        }

        override fun bindService(intent: Intent, connection: ServiceConnection, flags: Int): Boolean {
            val kind = when (intent.action) {
                V1BikeService.Affernet.action ->
                    if (intent.component?.packageName == "com.spop.poverlay.test") "Affernet" else "passive"
                V1BikeService.SensorData.action -> if (legacy && silent) "silent SensorData" else "SensorData"
                com.spop.poverlay.sensor.v2.SERVICE_ACTION -> "Bike+"
                com.spop.poverlay.sensor.tread.SERVICE_ACTION -> "Tread"
                METRICS_ACTION -> "Metrics"
                AfferFree.ACTION_EQUIPMENT -> "installed"
                null -> "built-in"
                else -> error("Unexpected action ${intent.action}")
            }
            calls += "bind $kind"
            bound[connection] = kind
            return when (kind) {
                "passive" -> {
                    assertEquals("com.onepeloton.affernetservice/.AffernetService", intent.component?.flattenToShortString())
                    assertEquals(Context.BIND_AUTO_CREATE, flags)
                    when (passive) {
                        Passive.Missing -> return false
                        Passive.Denied -> throw SecurityException("test restriction")
                        Passive.Available -> {
                            connection.onServiceConnected(intent.component, stock)
                            passiveConnected.complete(Unit)
                            true
                        }
                    }
                }
                "Affernet" -> if (v1 == null) false else super.bindService(intent.setAction(v1), connection, flags)
                "silent SensorData" -> {
                    val silentService = Messenger(Handler(Looper.getMainLooper()) { true })
                    connection.onServiceConnected(intent.component, silentService.binder)
                    true
                }
                "SensorData" -> legacy && super.bindService(
                    intent.putExtra("singleSample", singleSensorSample), connection, flags)
                "Bike+" -> plus && super.bindService(Intent("vendor.cycle.PLUS")
                    .putExtra("singleSample", singlePlusSample)
                    .setClassName("com.spop.poverlay.test", "com.spop.poverlay.sensor.discovery.InterfaceProbeFixtureService"),
                    connection, flags)
                "Tread" -> false
                "Metrics" -> {
                    assertEquals(METRICS_PACKAGE, intent.`package`)
                    if (metrics == Metrics.Denied) throw SecurityException("test restriction")
                    connection.onServiceConnected(ComponentName(METRICS_PACKAGE,
                        "com.onepeloton.workoutservices.metrics.MetricsService"),
                        if (metrics == Metrics.Mismatch) stock else metricsBinder)
                    true
                }
                "installed" -> {
                    assertEquals("org.afferfree", intent.`package`)
                    if (installedBindThrowsSecurity) throw SecurityException("Permission Denial: requires org.afferfree.permission.BIKE")
                    if (installedBindFails) return false
                    connection.onServiceConnected(ComponentName("org.afferfree", "org.afferfree.BikeService"), api)
                    true
                }
                else -> {
                    assertEquals("org.afferfree.AfferFreeService", intent.component?.className)
                    val service = builtIn ?: return false
                    connection.onServiceConnected(intent.component, service)
                    true
                }
            }
        }

        override fun unbindService(connection: ServiceConnection) {
            val kind = checkNotNull(bound.remove(connection))
            if ((kind == "Affernet" && v1 != null) || (kind == "SensorData" && legacy) || (kind == "Bike+" && plus)) {
                super.unbindService(connection)
            }
            calls += "release $kind"
        }

        override fun stopService(intent: Intent): Boolean {
            assertEquals("com.onepeloton.affernetservice/.AffernetService", intent.component?.flattenToShortString())
            // The private service stays bound while its internal SensorData link retries.
            assertTrue("A previous reader is still bound: $bound", bound.values.all { it == "built-in" })
            calls += "stop Affernet"
            if (stopDenied) throw SecurityException("test restriction")
            return false
        }

        private fun candidate(protocol: V1BikeService, name: String) = V1ServiceCandidate(protocol,
            "com.spop.poverlay.test", "com.spop.poverlay.sensor.discovery.$name", "test", 0, null, true, true)

        fun sensor(owner: Job, forced: Boolean = false, installed: Boolean = true) =
            EquipmentSensorInterface(this, CoroutineScope(owner), if (plus) Machine.PLUS else Machine.BIKE, false,
                native = if (forced) null else if (plus) SensorSelection.BikePlus else SensorSelection.BikeV1,
                discover = {
                    check(!forced)
                    buildList {
                        add(candidate(V1BikeService.SensorData, "DiscoveryFixtureService"))
                        add(candidate(V1BikeService.Affernet, "InterfaceProbeFixtureService"))
                        if (anotherSensorData) add(candidate(V1BikeService.SensorData, "OtherSensorService"))
                    }
                },
                installed = {
                    if (installed) AfferFreeEndpoint(AfferFree.intent(), managesAffernet, installedPermissionGranted)
                    else null
                },
                metricsAvailable = ::metricsAvailable,
                internalBike = { !plus })

        fun g700(owner: Job, allowV1Fallback: Boolean = true, standalone: Boolean = false, forced: Boolean = false) =
            EquipmentSensorInterface(this, CoroutineScope(owner), Machine.NONE, controlSupported = true,
                native = if (forced) null else SensorSelection.BikePlus, allowV1Fallback = allowV1Fallback,
                discover = {
                    calls += "discover V1"
                    buildList {
                        if (legacy) add(candidate(V1BikeService.SensorData, "DiscoveryFixtureService"))
                        if (v1 != null) add(candidate(V1BikeService.Affernet, "InterfaceProbeFixtureService"))
                    }
                },
                installed = { if (standalone) AfferFreeEndpoint(AfferFree.intent(), true) else null },
                metricsAvailable = ::metricsAvailable,
                internalBike = { builtIn != null },
                pauseScans = { calls += if (it) "pause scans" else "resume scans" })
    }

    private suspend fun testSession(fixture: Fixture, forced: Boolean = false, installed: Boolean = true,
        check: suspend (EquipmentSensorInterface) -> Unit) =
        testSession({ fixture.sensor(it, forced, installed) }, check)

    private suspend fun testSession(create: (Job) -> EquipmentSensorInterface,
        check: suspend (EquipmentSensorInterface) -> Unit) = coroutineScope {
        val owner = SupervisorJob()
        val sensor = create(owner)
        val power = launch { sensor.power.collect() }
        val cadence = launch { sensor.cadence.collect() }
        try {
            withTimeout(20_000) { check(sensor) }
        } finally {
            power.cancelAndJoin()
            cadence.cancelAndJoin()
            owner.cancelAndJoin()
        }
    }

    @Test fun withoutMetricsAllFourReadersReleaseBeforeHandoffAndShareOneSubscription() = runBlocking {
        val fixture = Fixture()
        testSession(fixture) { sensor ->
            assertEquals(197.5f, sensor.power.first())
            assertEquals(70f, sensor.cadence.first())
            assertEquals(41f, sensor.resistance.first())
            assertEquals(EquipmentProvider.Installed, sensor.status.value.provider)
            assertEquals("Unavailable", sensor.metricsResult)
            assertTrue(sensor.status.value.calibrationAvailable)
            checkNotNull(fixture.installedDeath).binderDied()
            while ("release built-in" !in fixture.calls) delay(10)
        }
        assertNull(fixture.installedDeath)
        assertEquals(listOf("bind Affernet", "release Affernet", "bind passive", "bind SensorData", "release SensorData",
            "bind installed", "subscribe", "unsubscribe", "release installed",
            "bind built-in", "release built-in", "release passive"), fixture.calls.toList())
    }

    @Test fun silentAffernetFallsBackToSensorDataWithoutStoppingIt() = runBlocking {
        val fixture = Fixture("vendor.cycle.SILENT", legacy = true).apply { metrics = Metrics.OneSample }
        testSession(fixture) { sensor ->
            assertEquals(250.5f, sensor.power.first())
            assertEquals(V1BikeService.SensorData.action, sensor.status.value.profile?.endpoint?.action)
            assertEquals("com.spop.poverlay.test", sensor.status.value.profile?.endpoint?.packageName)
            assertEquals(EquipmentProvider.SensorData, sensor.status.value.provider)
            val packet = checkNotNull(sensor.frames.first())
            assertEquals(AfferFree.SENSOR_DATA, packet.getString(AfferFree.SOURCE))
            assertEquals(250.5, packet.getDouble(AfferFree.WATTS), 0.0)
            assertEquals(0, packet.getInt(AfferFree.RPM, -1))
            assertEquals(31, packet.getInt(AfferFree.RESISTANCE))
        }
        assertEquals(listOf("bind Affernet", "release Affernet", "bind passive", "bind SensorData",
            "release SensorData", "release passive"), fixture.calls.toList())
    }

    @Test fun staleNativeSessionMovesToSensorDataAndClearsOldReadings() = runBlocking {
        // The remote fixture emits one valid reading and then falls silent.
        val fixture = Fixture("vendor.cycle.V1", legacy = true)
        testSession(fixture) { sensor ->
            assertEquals(1234.5f, sensor.power.first())
            assertEquals(EquipmentProvider.Affernet, sensor.status.value.provider)
            assertEquals(V1BikeService.Affernet.action, sensor.status.value.profile?.endpoint?.action)
            assertEquals(0f, sensor.power.first { it != 1234.5f })
            assertEquals(250.5f, sensor.power.first { it > 0 })
            assertEquals(EquipmentProvider.SensorData, sensor.status.value.provider)
        }
        assertEquals(listOf("bind Affernet", "release Affernet", "bind passive", "bind SensorData",
            "release SensorData", "release passive"), fixture.calls.toList())
    }

    @Test fun stalledSensorDataSwitchesToLiveMetricsWithoutStoppingAffernet() = runBlocking {
        val fixture = Fixture(legacy = true).apply {
            singleSensorSample = true
            metrics = Metrics.OneSample
        }
        testSession(fixture, installed = false) { sensor ->
            assertEquals(250.5f, sensor.power.first())
            assertEquals(EquipmentProvider.SensorData, sensor.status.value.provider)
            assertEquals(0f, sensor.power.first { it != 250.5f })
            assertEquals(216.5f, sensor.power.first { it > 0f })
            assertEquals(EquipmentProvider.Metrics, sensor.status.value.provider)
            assertFalse(sensor.status.value.calibrationAvailable)
            sendMetrics(checkNotNull(fixture.metricsCallback), 225.0)
            assertEquals(225f, sensor.power.first())
        }
        assertNull(fixture.metricsCallback)
        assertEquals(1, fixture.metricsLookups)
        assertEquals(listOf("bind Affernet", "release Affernet", "bind passive", "bind SensorData",
            "release SensorData", "bind Metrics", "register Metrics", "release passive",
            "unregister Metrics", "release Metrics"), fixture.calls.toList())
    }

    @Test fun laterMetricsStallAdvancesToAfferFreeWithoutReplayingTheSensorDataTimeout() = runBlocking {
        val fixture = Fixture(legacy = true).apply {
            singleSensorSample = true
            anotherSensorData = true
            metrics = Metrics.OneSample
        }
        testSession(fixture) { sensor ->
            sensor.power.first { it == 216.5f }
            sensor.power.first { it == 197.5f }
            assertEquals(EquipmentProvider.Installed, sensor.status.value.provider)
            assertEquals("Stream stalled", sensor.metricsResult)
        }
        assertEquals(1, fixture.metricsLookups)
        assertEquals(listOf("bind Affernet", "release Affernet", "bind passive", "bind SensorData",
            "release SensorData", "bind Metrics", "register Metrics", "release passive",
            "unregister Metrics", "release Metrics", "bind passive", "bind installed", "subscribe",
            "unsubscribe", "release installed", "release passive"), fixture.calls.toList())
    }

    @Test fun silentMetricsReleasesBeforeStoppingAffernetAndRetryingSensorData() = runBlocking {
        val fixture = Fixture(legacy = true).apply {
            silentUntilStop = true
            metrics = Metrics.Silent
        }
        testSession(fixture) { sensor ->
            assertEquals(250.5f, sensor.power.first())
            assertEquals(EquipmentProvider.SensorData, sensor.status.value.provider)
            assertEquals("No callbacks", sensor.metricsResult)
        }
        assertEquals(1, fixture.metricsLookups)
        assertEquals(listOf("bind Affernet", "release Affernet", "bind passive", "bind silent SensorData",
            "release silent SensorData", "bind Metrics", "register Metrics", "unregister Metrics",
            "release Metrics", "release passive", "stop Affernet", "bind SensorData", "release SensorData"),
            fixture.calls.toList())
    }

    @Test fun silentSensorDataReleasesBothBindingsBeforeRetryingWithoutPassive() = runBlocking {
        val fixture = Fixture(legacy = true).apply { silentUntilStop = true }
        testSession(fixture) { sensor ->
            assertEquals(250.5f, sensor.power.first())
            assertEquals(EquipmentProvider.SensorData, sensor.status.value.provider)
        }
        assertEquals(listOf("bind Affernet", "release Affernet", "bind passive", "bind silent SensorData",
            "release silent SensorData", "release passive", "stop Affernet", "bind SensorData", "release SensorData"),
            fixture.calls.toList())
        assertEquals(1, fixture.metricsLookups)
    }

    @Test fun cancellingHealthyNativeSessionNeverStopsAffernet() = runBlocking {
        val fixture = Fixture("vendor.cycle.V1", legacy = true).apply { metrics = Metrics.OneSample }
        testSession(fixture) { assertEquals(1234.5f, it.power.first()) }
        assertEquals(listOf("bind Affernet", "release Affernet"), fixture.calls.toList())
    }

    @Test fun managedStandaloneAllowsOneSilentSensorDataAttemptBeforeSharedMetrics() = runBlocking {
        val fixture = Fixture("vendor.cycle.PLUS", legacy = true).apply {
            managesAffernet = true
            silentUntilStop = true
            anotherSensorData = true
            metrics = Metrics.OneSample
        }
        testSession(fixture) { sensor ->
            assertEquals(216.5f, sensor.power.first())
            assertEquals(87f, sensor.cadence.first())
            assertEquals(EquipmentProvider.Metrics, sensor.status.value.provider)
            assertEquals("Live", sensor.metricsResult)
            assertFalse(sensor.status.value.calibrationAvailable)
            assertNull(sensor.bikeControl)
            val callback = checkNotNull(fixture.metricsCallback)
            assertEquals(45f, sensor.resistance.first())
            sendMetrics(callback, 225.0)
            assertEquals(225f, sensor.nativePower.first())
            assertNull(fixture.listener)
        }
        assertNull(fixture.metricsCallback)
        assertEquals(1, fixture.metricsLookups)
        assertEquals(listOf("bind Affernet", "release Affernet", "bind silent SensorData", "release silent SensorData",
            "bind Metrics", "register Metrics", "unregister Metrics", "release Metrics"), fixture.calls.toList())
    }

    @Test fun unusableMetricsReleasesBeforeManagedAfferFree() = runBlocking {
        for ((response, result) in listOf(Metrics.Silent to "No callbacks", Metrics.Denied to "Access denied",
            Metrics.Mismatch to "Wrong interface")) {
            val fixture = Fixture("vendor.cycle.PLUS").apply {
                managesAffernet = true
                metrics = response
            }
            testSession(fixture) { sensor ->
                assertEquals(197.5f, sensor.power.first())
                assertEquals(EquipmentProvider.Installed, sensor.status.value.provider)
                assertEquals(result, sensor.metricsResult)
                assertNull(fixture.metricsCallback)
            }
            val registration = if (response == Metrics.Silent) listOf("register Metrics", "unregister Metrics")
                else emptyList()
            assertEquals(listOf("bind Affernet", "release Affernet", "bind SensorData", "release SensorData",
                "bind Metrics") + registration +
                listOf("release Metrics", "bind installed", "subscribe", "unsubscribe", "release installed"),
                fixture.calls.toList())
        }
    }

    @Test fun g700StalledMetricsCannotReplaceTheNextReaderWithALateCallback() = runBlocking {
        val fixture = Fixture("vendor.cycle.PLUS").apply { metrics = Metrics.OneSample }
        testSession({ fixture.g700(it, standalone = true) }) { sensor ->
            assertEquals(216.5f, sensor.power.first())
            assertEquals(EquipmentProvider.Metrics, sensor.status.value.provider)
            assertFalse(checkNotNull(sensor.bikeControl).state.value.connected)
            assertFalse(sensor.status.value.calibrationAvailable)
            val old = checkNotNull(fixture.metricsCallback)
            sensor.power.first { it == 197.5f }
            assertEquals(EquipmentProvider.Installed, sensor.status.value.provider)
            assertNull(fixture.metricsCallback)
            assertEquals("Stream stalled", sensor.metricsResult)
            sendMetrics(old, 450.0)
            assertEquals(197.5f, sensor.power.first())
        }
        assertEquals(listOf("bind Bike+", "release Bike+", "discover V1", "bind Affernet", "release Affernet",
            "pause scans", "bind Metrics", "register Metrics", "unregister Metrics", "release Metrics",
            "bind installed", "subscribe", "unsubscribe", "release installed", "resume scans"),
            fixture.calls.toList())
    }

    private fun Fixture.sharedTablet(owner: Job, model: String, platform: String?, usb: Machine?, preferAfferFree: Boolean = false) =
        directMachine(platform) { usb }.let { machine ->
            EquipmentSensorInterface(this, CoroutineScope(owner), machine ?: Machine.NONE,
                supportsBikeControl(true, platform, model, machine),
                native = selectSensorForDevice(true, model, platform, machine).nativeReader(preferAfferFree),
                allowV1Fallback = org.afferfree.canProbeG700Bike(model, platform, machine),
                discover = { emptyList() }, installed = { AfferFreeEndpoint(AfferFree.intent()) },
                metricsAvailable = { false })
        }

    private fun auroraSample(time: Long, speed: Int = 60) = org.afferfree.AuroraReader.Sample(
        org.afferfree.ControllerCallback.Aurora(3006002, 79, time, 0, 125, 150, speed, 50, 65, 55),
        SystemClock.elapsedRealtime())

    private fun auroraBundle(time: Long, speed: Int = 60) = Bundle().apply {
        auroraSample(time, speed).writeTo(this)
        putLong(AfferFree.SEQUENCE, time)
    }

    private fun usbSample(counter: Int, now: Long = SystemClock.elapsedRealtime()) = AuroraReader.Sample(
        ControllerCallback.Aurora(0, 0, 500L + counter / 5, -1, 125, 150, 20 + counter, 15, 45, 30),
        now, AuroraStream.Status(107, 86, 5, counter, 200, 255, 0, 255, 1, 0, 0))

    private fun usbBundle(counter: Int, now: Long) = Bundle().apply {
        usbSample(counter, now).writeTo(this)
        putLong(AfferFree.SEQUENCE, counter.toLong())
    }

    private class FakeAuroraUsb(private val owned: Boolean = false, val denyFirst: Boolean = false) : DirectAurora {
        var opens = 0
        var closes = 0
        private var visible = false
        @Volatile override var permissionMissing = false
        override val result = "USB synthetic"
        override fun occupied() = owned
        override fun foreground(shown: Boolean): Boolean {
            val launch = shown && !visible
            visible = shown
            if (launch) permissionMissing = false
            return launch
        }
        override val readings = flow {
            check(!owned)
            opens++
            try {
                if (denyFirst && opens == 1) {
                    permissionMissing = true
                    return@flow
                }
                for (counter in 1..6) {
                    val sample = AuroraReader.Sample(
                        ControllerCallback.Aurora(0, 0, 30L + counter / 5, -1, 125, 150, 30 + counter, 35, 45, 40),
                        SystemClock.elapsedRealtime(), AuroraStream.Status(107, 86, 5, counter, 200, 1, 0, 255, 1, 0, 0))
                    emit(sample.reading())
                    delay(15)
                }
                awaitCancellation()
            } finally {
                closes++
            }
        }
    }

    @Test fun deniedUsbReleasesFallbackForOneNewVisitAndLeavesLiveUsbAlone() = runBlocking {
        val fixture = Fixture()
        val usb = FakeAuroraUsb(denyFirst = true)
        val fallback = CompletableDeferred<Unit>()
        val route = AuroraTelemetry(false, MutableStateFlow(true), flow {
            fixture.calls += "stock opened"
            fallback.complete(Unit)
            try { awaitCancellation() } finally { fixture.calls += "stock released" }
        }, usb = usb)
        route.foreground(true)
        testSession({ fixture.auroraSensor(it, route) }) { sensor ->
            fallback.await()
            assertTrue(usb.permissionMissing)
            sensor.auroraForeground(true)
            assertTrue(usb.permissionMissing)
            assertEquals(1, usb.opens)
            sensor.auroraForeground(false)
            sensor.auroraForeground(true)
            sensor.speed.first { it == 3.6f }
            assertFalse(usb.permissionMissing)
            assertEquals(listOf("stock opened", "stock released"), fixture.calls.toList())
            assertEquals(EquipmentProvider.BuiltIn, sensor.status.value.provider)
            sensor.auroraForeground(false)
            sensor.auroraForeground(true)
            assertEquals(2, usb.opens)
            assertEquals(1, usb.closes)
        }
        assertEquals(2, usb.closes)
    }

    @Test fun foregroundUsbSharesOneStreamReleasesOnIdentityLossAndNeverExposesControls() = runBlocking {
        val fixture = Fixture()
        val identity = MutableStateFlow(true)
        val usb = FakeAuroraUsb()
        val route = AuroraTelemetry(false, identity, flow {
            fixture.calls += "stock opened"
            try { awaitCancellation() } finally { fixture.calls += "stock released" }
        }, usb = usb)
        testSession({ fixture.auroraSensor(it, route) }) { sensor ->
            while ("stock opened" !in fixture.calls) delay(5)
            assertEquals(0, usb.opens)
            sensor.auroraForeground(true)
            sensor.speed.first { it == 3.6f }
            assertEquals(listOf("stock opened", "stock released"), fixture.calls.toList())
            assertEquals(3.5f, sensor.incline.first(), 0.001f)
            assertEquals(EquipmentProvider.BuiltIn, sensor.status.value.provider)
            assertFalse(sensor.status.value.localAuroraSteps)
            assertNull(sensor.bikeControl)
            assertNull(sensor.antPlusTrainer)
            assertTrue(sensor.auroraSnapshot()!!.callback!!.contains("targets 45/40"))
            assertEquals("USB synthetic", sensor.auroraSnapshot()!!.usb)
            assertEquals("USB synthetic", sensor.status.value.auroraUsbStatus)
            sensor.auroraForeground(false)
            sensor.auroraForeground(true)
            assertEquals(1, usb.opens)
            identity.value = false
            sensor.speed.first { it == 0f }
            assertEquals(1, usb.closes)
            assertNull(sensor.auroraSnapshot()?.callback)
            assertNull(sensor.status.value.auroraUsbStatus)
            identity.value = true
            sensor.speed.first { it == 3.6f }
            assertEquals(2, usb.opens)
        }
        assertEquals(2, usb.closes)
    }

    @Test fun automaticUsesExistingUsbOwnerAndRejectsAFrozenControllerWithoutBindingStock() = runBlocking {
        val fixture = Fixture()
        val usb = FakeAuroraUsb(owned = true)
        val route = AuroraTelemetry(false, MutableStateFlow(true), flow { error("Competing Affernet bind") }, usb = usb)
        route.foreground(true)
        var received = 0L
        fixture.installedSample = {
            received = SystemClock.elapsedRealtime() - 450
            usbBundle(4, received)
        }
        testSession({ fixture.auroraSensor(it, route) }) { sensor ->
            while (received == 0L || fixture.listener == null) delay(5)
            val listener = checkNotNull(fixture.listener)
            listener.onMetrics(usbBundle(5, received + 200))
            sensor.speed.first { it == 2.5f }
            listener.onMetrics(usbBundle(6, received + 400))
            sensor.speed.first { it == 2.6f }
            assertEquals("Via installed AfferFree", sensor.auroraSnapshot()?.usb)
            assertEquals(EquipmentProvider.Installed, sensor.status.value.provider)
            assertEquals("Hardware unlocked · AfferFree owns USB", sensor.status.value.auroraUsbStatus)
            assertFalse(sensor.status.value.localAuroraSteps)
            assertEquals(0, usb.opens)
            listener.onMetrics(usbBundle(6, SystemClock.elapsedRealtime()).apply { putLong(AfferFree.SEQUENCE, 7) })
            sensor.speed.first { it == 0f }
            while (fixture.listener != null) delay(5)
            assertEquals(listOf("bind installed", "subscribe", "unsubscribe", "release installed"), fixture.calls.toList())
        }
    }

    private fun Fixture.auroraSensor(owner: Job, route: AuroraTelemetry, supported: Boolean = true,
        permissionGranted: Boolean = true) =
        EquipmentSensorInterface(this, CoroutineScope(owner), Machine.AURORA, controlSupported = true,
            native = SensorSelection.TreadPlus, aurora = route, allowV1Fallback = true,
            installed = { AfferFreeEndpoint(AfferFree.intent(), permissionGranted = permissionGranted, auroraTelemetry = supported) },
            discover = { error("Unexpected Bike scan") }, internalBike = { error("Unexpected serial probe") },
            metricsAvailable = { error("Unexpected MetricsService fallback") })

    private fun sendTread(callback: IBinder, speed: Double, incline: Double?, units: Boolean = false) {
        val event = Parcel.obtain()
        try {
            event.writeInterfaceToken(METRICS_CALLBACK)
            event.writeInt(1)
            Bundle().apply {
                putString("metrics_callback_type_name", "METRICS")
                val fields = HashMap<String, HashMap<String, Any>>()
                fields["speed"] = hashMapOf<String, Any>("current" to speed).apply { if (units) put("unit", "mph") }
                if (incline != null) fields["incline"] = hashMapOf<String, Any>("current" to incline).apply {
                    if (units) put("units", "%")
                }
                putSerializable("metrics_tread_map", fields)
            }.writeToParcel(event, 0)
            assertTrue(callback.transact(1, event, null, IBinder.FLAG_ONEWAY))
        } finally {
            event.recycle()
        }
    }

    private fun Fixture.auroraFallback(identity: MutableStateFlow<Boolean>, prefer: Boolean = false) =
        AuroraTelemetry(prefer, identity, flow {
            calls += "stock mismatch"
            error("Unverified interface · skipped")
        }, LiveTreadMetrics(this, ::metricsAvailable))

    private suspend fun Fixture.waitForMetrics(): IBinder {
        while (metricsCallback == null) delay(5)
        return checkNotNull(metricsCallback)
    }

    @Test fun g700BlockedStockAndOldAfferFreeUseOneLiveReaderWithNoCommands() = runBlocking {
        val fixture = Fixture().apply { metrics = Metrics.Silent }
        val identity = MutableStateFlow(true)
        val route = fixture.auroraFallback(identity)
        testSession({ fixture.auroraSensor(it, route, supported = false) }) { sensor ->
            val callback = fixture.waitForMetrics()
            sendMetrics(callback, 250.0)
            sendTread(callback, 0.0, 0.0)
            assertFalse(sensor.status.value.connected)
            assertTrue(sensor.auroraSnapshot()!!.metrics.outcome.contains("snapshot only"))
            delay(120)
            sendTread(callback, 1.3, null)
            assertNull(sensor.liveTreadMetrics.value)
            sendTread(callback, 1.3, 0.0)
            sensor.status.first { it.connected && it.treadMetrics }
            assertEquals(EquipmentProvider.Metrics, sensor.status.value.provider)
            val pair = checkNotNull(sensor.liveTreadMetrics.value)
            assertEquals(1.3, pair.speed(), 0.0)
            assertEquals(0.0, pair.incline(), 0.0)
            assertFalse(pair.hasUnits())
            assertNull(sensor.bikeControl)
            assertNull(sensor.antPlusTrainer)
            val report = checkNotNull(sensor.auroraSnapshot())
            assertTrue(report.callback.orEmpty().contains("1.300 raw"))
            assertTrue(report.metrics.outcome.contains("2 updates"))
            delay(5)
            sendTread(callback, 2.2, 1.0)
            sensor.liveTreadMetrics.first { it?.speed() == 2.2 }
            assertEquals(1.0, sensor.liveTreadMetrics.value!!.incline(), 0.0)
            assertTrue(report.callback.orEmpty().contains("2 updates"))
            assertTrue(sensor.auroraSnapshot()!!.metrics.outcome.contains("3 updates"))
            identity.value = false
            sensor.status.first { !it.connected }
            while ("release Metrics" !in fixture.calls) delay(5)
            assertNull(sensor.liveTreadMetrics.value)
            assertNull(sensor.auroraSnapshot()?.callback)
            sendTread(callback, 7.0, 7.0)
            assertNull(sensor.liveTreadMetrics.value)
            assertNull(fixture.metricsCallback)
        }
        assertEquals(listOf("stock mismatch", "bind Metrics", "register Metrics", "unregister Metrics",
            "release Metrics"), fixture.calls.toList())
    }

    @Test fun preferAfferFreeSkipsRunningButDeniedServiceAndWaitsForLiveTreadPairs() = runBlocking {
        val fixture = Fixture().apply { metrics = Metrics.Silent }
        val route = fixture.auroraFallback(MutableStateFlow(true), prefer = true)
        testSession({ fixture.auroraSensor(it, route, permissionGranted = false) }) { sensor ->
            val callback = fixture.waitForMetrics()
            // Registration can deliver a tread snapshot and an unrelated event immediately.
            sendTread(callback, 0.0, 0.0)
            sendMetrics(callback, 125.0)
            val report = checkNotNull(sensor.auroraSnapshot())
            assertTrue(report.metrics.outcome.contains("2 callbacks · snapshot only"))
            assertTrue(report.affernet.contains("Unverified interface"))
            assertFalse(sensor.status.value.connected)
            assertNull(sensor.liveTreadMetrics.value)
            delay(120)
            sendTread(callback, 0.0, 0.0)
            val live = sensor.status.first { it.connected }
            assertEquals(EquipmentProvider.Metrics, live.provider)
            assertFalse(live.localAuroraSteps)
            assertTrue(sensor.auroraSnapshot()!!.metrics.outcome.contains("2 updates"))
        }
        assertEquals(listOf("stock mismatch", "bind Metrics", "register Metrics", "unregister Metrics",
            "release Metrics"), fixture.calls.toList())
    }

    @Test fun changingUnitsDisconnectsBeforePublishingAnotherValue() = runBlocking {
        val fixture = Fixture().apply {
            metrics = Metrics.Silent
            installedSample = { auroraBundle(1, 32) }
        }
        testSession({ fixture.auroraSensor(it, fixture.auroraFallback(MutableStateFlow(true))) }) { sensor ->
            val callback = fixture.waitForMetrics()
            sendTread(callback, 6.0, 5.0, true)
            delay(120)
            sendTread(callback, 6.0, 5.0, true)
            assertEquals(311.4f, sensor.nativePower.first(), 0.2f)
            delay(5)
            // Status and the shared reading flow advance independently. Observe the actual
            // handoff, including the disconnect reset, on one continuous subscription.
            val speeds = sensor.speed.onEach {
                if (it == 6f) sendTread(callback, 9.0, 5.0)
            }.take(3).toList()
            assertEquals(listOf(6f, 0f, 3.2f), speeds)
            assertEquals(EquipmentProvider.Installed, sensor.status.value.provider)
            assertEquals("MetricsService units changed", sensor.metricsResult)
            assertNull(sensor.liveTreadMetrics.value)
            assertNull(fixture.metricsCallback)
        }
    }

    @Test fun liveMetricsExpireAndReleaseBeforeHandingOffToInstalledAfferFree() = runBlocking {
        val fixture = Fixture().apply {
            metrics = Metrics.Silent
            installedSample = { auroraBundle(1, 48) }
        }
        testSession({ fixture.auroraSensor(it, fixture.auroraFallback(MutableStateFlow(true))) }) { sensor ->
            val old = fixture.waitForMetrics()
            sendTread(old, 0.0, 0.0, true)
            delay(120)
            sendTread(old, 6.0, 5.0, true)
            assertEquals(6f, sensor.speed.first(), 0.001f)
            assertEquals(5f, sensor.incline.first(), 0.001f)
            assertEquals(311.4f, sensor.nativePower.first(), 0.2f)
            sendTread(old, Double.NaN, 10.0, true)
            sendMetrics(old, 450.0)
            sensor.speed.first { it == 4.8f }
            assertEquals(EquipmentProvider.Installed, sensor.status.value.provider)
            assertNull(sensor.liveTreadMetrics.value)
            sendTread(old, 8.0, 1.0, true)
            assertEquals(4.8f, sensor.speed.first(), 0.001f)
            assertTrue(fixture.calls.indexOf("release Metrics") in 0 until fixture.calls.indexOf("bind installed"))
        }
        assertNull(fixture.metricsCallback)
    }

    @Test fun preferInstalledUnderstandsMetricsServiceAndRejectsFrozenSequence() = runBlocking {
        val fixture = Fixture().apply {
            metrics = Metrics.Silent
            installedSample = {
                Bundle().apply {
                    TreadMetrics(5.1, 2.0, "mph", "%", SystemClock.elapsedRealtime(), 3L).writeTo(this)
                    putLong(AfferFree.SEQUENCE, 7)
                }
            }
        }
        testSession({ fixture.auroraSensor(it, fixture.auroraFallback(MutableStateFlow(true), true)) }) { sensor ->
            assertEquals(5.1f, sensor.speed.first(), 0.001f)
            assertTrue(sensor.status.value.treadMetrics)
            assertEquals(EquipmentProvider.Installed, sensor.status.value.provider)
            assertNotNull(sensor.auroraSnapshot()?.metrics?.fields)
            assertEquals(listOf("bind installed", "subscribe"), fixture.calls.toList())
            checkNotNull(fixture.listener).onMetrics(fixture.installedSample().apply { putLong(AfferFree.SEQUENCE, 8) })
            fixture.waitForMetrics()
            assertNull(sensor.liveTreadMetrics.value)
            assertEquals(listOf("bind installed", "subscribe", "unsubscribe", "release installed",
                "stock mismatch", "bind Metrics", "register Metrics"), fixture.calls.toList())
        }
    }

    @Test fun deniedMissingAndWrongMetricsInterfaceFallThroughWithoutCommands() = runBlocking {
        for (failure in listOf(Metrics.Missing, Metrics.Denied, Metrics.Mismatch)) {
            val fixture = Fixture().apply {
                metrics = failure
                installedSample = { auroraBundle(1, 23) }
            }
            testSession({ fixture.auroraSensor(it, fixture.auroraFallback(MutableStateFlow(true))) }) { sensor ->
                assertEquals(2.3f, sensor.speed.first(), 0.001f)
                assertEquals(EquipmentProvider.Installed, sensor.status.value.provider)
                assertFalse(fixture.calls.any { it == "stop Affernet" || it == "register Metrics" })
            }
        }
    }

    @Test fun treadMetricsEquipmentFramesNeverImplyUsbOrMotionPermission() = runBlocking {
        val reader = AfferFreeSensorInterface(Machine.AURORA, share = true)
        val received = async(start = CoroutineStart.UNDISPATCHED) { reader.frames.first() }
        val sample = TreadMetrics(5.0, 2.0, "mph", "%", SystemClock.elapsedRealtime(), 2L)
        reader.publish(sample.reading())
        val frame = withTimeout(2_000) { received.await() }
        assertEquals(sample, equipmentReading(Machine.AURORA, frame)?.treadMetrics)
        assertNull(equipmentReading(Machine.TREAD, frame))
        assertNull(equipmentReading(Machine.BIKE, frame))
        val api = AfferFreeApi(Fixture(), false, null, this) { "Offline" }
        val usb = AfferFreeApi(Fixture(), true, null, this) { "Offline" }
        for (client in listOf(api, usb)) {
            client.enable()
            client.publish(frame)
            assertTrue(runCatching { client.setSpeed(20) }.exceptionOrNull() is UnsupportedOperationException)
            assertTrue(runCatching { client.setIncline(15) }.exceptionOrNull() is UnsupportedOperationException)
        }
        assertNull(usb.getLatest())
        assertNotNull(api.getLatest())
        usb.disable()
        api.disable()
    }

    @Test fun auroraInstalledStreamsUntilDisconnectThenReleasesBeforeStock() = runBlocking {
        val fixture = Fixture()
        fixture.installedSample = { auroraBundle(100) }
        val identity = MutableStateFlow(true)
        val stock = flow {
            fixture.calls += "open Aurora"
            try {
                emit(auroraSample(10, 41).reading())
                awaitCancellation()
            } finally {
                fixture.calls += "release Aurora"
            }
        }
        val route = AuroraTelemetry(true, identity, stock)
        testSession({ fixture.auroraSensor(it, route) }) { sensor ->
            assertEquals(6f, sensor.speed.first(), 0.001f)
            assertEquals(5f, sensor.incline.first(), 0.001f)
            assertEquals(311.4f, sensor.nativePower.first(), 0.2f)
            assertEquals(DeviceType.Tread, sensor.deviceType)
            assertNull(sensor.bikeControl)
            assertNull(sensor.antPlusTrainer)
            sensor.requestUsbAccess(automatic = true)
            assertEquals(EquipmentProvider.Installed, sensor.status.value.provider)
            assertTrue(sensor.auroraSnapshot()?.callback.orEmpty().contains("targets 65/55"))
            val listener = checkNotNull(fixture.listener)
            listener.onMetrics(auroraBundle(101, 42))
            sensor.speed.first { it == 4.2f }
            assertEquals(listOf("bind installed", "subscribe"), fixture.calls.toList())
            listener.onDisconnected()
            sensor.speed.first { it == 4.1f }
            assertEquals(EquipmentProvider.Affernet, sensor.status.value.provider)
            assertEquals(listOf("bind installed", "subscribe", "unsubscribe", "release installed", "open Aurora"),
                fixture.calls.toList())
            assertNull(fixture.listener)
            assertNull(fixture.installedDeath)
            listener.onMetrics(auroraBundle(102, 105))
            assertEquals(4.1f, sensor.speed.first(), 0.001f)
            identity.value = false
            sensor.speed.first { it == 0f }
            assertFalse(sensor.status.value.connected)
            assertNull(sensor.auroraSnapshot()?.callback)
            assertEquals("release Aurora", fixture.calls.last())
            // Reconnection is a new subscription with a fresh sequence and controller clock.
            fixture.installedSample = { auroraBundle(1, 30) }
            identity.value = true
            sensor.speed.first { it == 3f }
            assertEquals(EquipmentProvider.Installed, sensor.status.value.provider)
        }
        assertEquals(2, fixture.calls.count { it == "unsubscribe" })
        assertFalse(fixture.calls.contains("stop Affernet"))
    }

    @Test fun auroraAutomaticSharesStockAndClearsBeforeInstalledFallback() = runBlocking {
        val fixture = Fixture()
        val change = CompletableDeferred<Unit>()
        val lost = CompletableDeferred<Unit>()
        fixture.installedSample = { auroraBundle(100, 53) }
        val stock = flow {
            fixture.calls += "open Aurora"
            try {
                emit(auroraSample(5, 48).reading())
                change.await()
                emit(auroraSample(6, 55).reading())
                lost.await()
                throw java.io.IOException("stock died")
            } finally {
                fixture.calls += "release Aurora"
            }
        }
        testSession({ fixture.auroraSensor(it, AuroraTelemetry(false, MutableStateFlow(true), stock)) }) { sensor ->
            assertEquals(4.8f, sensor.speed.first(), 0.001f)
            assertEquals(EquipmentProvider.Affernet, sensor.status.value.provider)
            change.complete(Unit)
            sensor.speed.first { it == 5.5f }
            lost.complete(Unit)
            sensor.speed.first { it == 5.3f }
            assertEquals(EquipmentProvider.Installed, sensor.status.value.provider)
            assertEquals(listOf("open Aurora", "release Aurora", "bind installed", "subscribe"), fixture.calls.toList())
        }
        assertEquals("release installed", fixture.calls.last())
    }

    @Test fun missingOrBlockedStockAndOldInstalledNeverStartOtherServices() = runBlocking {
        for (blocked in listOf(true, false)) {
            val fixture = Fixture()
            val stock = flow<Reading> {
                fixture.calls += "open Aurora"
                if (blocked) throw SecurityException("test")
                else throw java.io.IOException("Stock service unavailable")
            }
            val route = AuroraTelemetry(true, MutableStateFlow(true), stock)
            testSession({ fixture.auroraSensor(it, route, supported = false) }) { sensor ->
                sensor.status.first { it.message.contains("unavailable") }
                assertFalse(sensor.status.value.connected)
                assertNull(sensor.bikeControl)
                assertEquals(listOf("open Aurora"), fixture.calls.toList())
            }
        }
    }

    @Test fun installedAuroraRejectsRepeatedControllerTimeAndUnverifiedUnits() = runBlocking {
        for (bad in listOf(AfferFree.CONTROLLER_TIME, AfferFree.SPEED_UNIT_RAW, AfferFree.STOCK_VERSION)) {
            val fixture = Fixture()
            fixture.installedSample = { auroraBundle(1, 50) }
            val stock = flow {
                emit(auroraSample(2, 31).reading())
                awaitCancellation()
            }
            testSession({ fixture.auroraSensor(it, AuroraTelemetry(true, MutableStateFlow(true), stock)) }) { sensor ->
                assertEquals(5f, sensor.speed.first(), 0.001f)
                checkNotNull(fixture.listener).onMetrics(auroraBundle(2, 100).apply {
                    if (bad == AfferFree.CONTROLLER_TIME) putLong(bad, 1) else putInt(bad, 1)
                })
                sensor.speed.first { it == 3.1f }
                assertEquals(EquipmentProvider.Affernet, sensor.status.value.provider)
                assertNull(fixture.listener)
            }
        }
    }

    @Test fun sharedAuroraFramesPreserveTargetsAndNeverBecomeUsbOrPrism() = runBlocking {
        val reader = AfferFreeSensorInterface(Machine.AURORA, share = true)
        val received = async(start = CoroutineStart.UNDISPATCHED) { reader.frames.first() }
        reader.publish(auroraSample(6, 55).reading())
        val frame = withTimeout(2_000) { received.await() }
        assertEquals(AfferFree.AURORA_STOCK, frame.getString(AfferFree.SOURCE))
        assertEquals(55, frame.getInt(AfferFree.SPEED_RAW))
        assertEquals(65, frame.getInt(AfferFree.TARGET_SPEED_RAW))
        assertNull(equipmentReading(Machine.TREAD, frame))
        assertNull(equipmentReading(Machine.BIKE, frame))
    }

    @Test fun g700WithoutAConfirmedAuroraRouteNeverBindsEvenWithAnAdapterOrSavedPreference() = runBlocking {
        val fixture = Fixture()
        val owner = SupervisorJob()
        try {
            for (prefer in listOf(false, true)) {
                for (usb in listOf(Machine.NONE, Machine.BIKE, Machine.TREAD, Machine.PLUS)) {
                    val sensor = fixture.sharedTablet(owner, "g700", "aurora", usb, prefer)
                    assertEquals(DeviceType.Tread, sensor.deviceType)
                    assertNull(sensor.bikeControl)
                    assertNull(sensor.antPlusTrainer)
                    assertFalse(sensor.probeV1)
                    assertNull(withTimeoutOrNull(100) { sensor.speed.first() })
                    assertEquals(EquipmentStatus.TreadPlus, sensor.status.value)
                    sensor.requestUsbAccess(automatic = true)
                }
            }
            assertTrue(fixture.calls.toString(), fixture.calls.isEmpty())
        } finally {
            owner.cancelAndJoin()
        }
    }

    @Test fun g700TitanEnablesAntTrainerOnAffernetAndInstalledUsb() = runBlocking {
        for (native in listOf(true, false)) {
            val fixture = Fixture(plus = native).apply {
                installedSample = { sample().apply {
                    putString(AfferFree.MACHINE, AfferFree.BIKE_PLUS)
                    putString(AfferFree.SOURCE, AfferFree.USB)
                    putInt(AfferFree.TARGET_RESISTANCE, 40)
                } }
            }
            lateinit var channel: FitnessEquipment
            lateinit var equipment: EquipmentSensorInterface
            val target = byteArrayOf(49, -1, -1, -1, -1, -1, 0xe8.toByte(), 3) // 250 W
            testSession({ owner ->
                equipment = if (native) fixture.sharedTablet(owner, "G700", " TITAN ", null)
                    else fixture.sharedTablet(owner, "PLTN-ATR01", " ", Machine.usb(0x317e, 0xa005))
                val trainer = checkNotNull(equipment.antPlusTrainer)
                assertTrue(equipment.supportsTrainerTargets)
                assertSame(equipment.bikeControl, trainer)
                assertTrue(AntPlusServer(fixture, equipment, emptyFlow(), trainer).supportsFitnessEquipment)
                channel = FitnessEquipment(trainer, ByteArray(8), ByteArray(8))
                channel.receive(target)
                assertNull(trainer.state.value.externalControl)
                equipment
            }) { sensor ->
                val trainer = checkNotNull(sensor.antPlusTrainer)
                val status = sensor.status.first { it.connected }
                assertEquals(if (native) EquipmentProvider.Affernet else EquipmentProvider.Installed, status.provider)
                trainer.state.first { it.connected }
                channel.receive(target)
                assertEquals("ANT+ FE-C", trainer.state.value.externalControl)
                assertEquals(250, trainer.state.value.targetWatts)
            }
            channel.receive(target)
            val stopped = checkNotNull(equipment.antPlusTrainer).state.value
            assertEquals(ControlMode.Manual, stopped.mode)
            assertNull(stopped.externalControl)
        }
    }

    @Test fun diagnosticsNeverOpenOrStopServicesEvenWhenIdentifiedOnlyByUsb() = runBlocking {
        val fixture = Fixture()
        val owner = SupervisorJob()
        try {
            for (prefer in listOf(false, true)) {
                for (controller in listOf(Machine.AURORA, Machine.CAESAR, Machine.PHOENIX, Machine.V3, Machine.UNSUPPORTED)) {
                    for (platform in setOf(null, "unknown", controller.name.takeUnless { controller == Machine.UNSUPPORTED })) {
                        val sensor = fixture.sharedTablet(owner, "G700", platform, controller, prefer)
                        assertEquals(if (controller == Machine.AURORA) DeviceType.Tread else DeviceType.Diagnostics,
                            sensor.deviceType)
                        assertTrue(sensor.diagnosticsOnly)
                        assertNull(sensor.bikeControl)
                        assertNull(sensor.antPlusTrainer)
                        assertFalse(sensor.probeV1)
                        assertNull(withTimeoutOrNull(80) { sensor.power.first() })
                        assertEquals(controller, sensor.status.value.controller)
                        sensor.requestUsbAccess()
                    }
                }
            }
            assertTrue(fixture.calls.toString(), fixture.calls.isEmpty())
        } finally {
            owner.cancelAndJoin()
        }
    }

    @Test fun flatironStockSnapshotCannotExposeTitanControl() = runBlocking {
        for (platform in listOf("flatiron", "titan", "unknown")) {
            val fixture = Fixture(plus = true)
            val owner = SupervisorJob()
            try {
                val sensor = fixture.sharedTablet(owner, "G700", platform, Machine.FLATIRON)
                assertNull(sensor.bikeControl)
                assertNull(sensor.antPlusTrainer)
                assertEquals(1234.5f, withTimeout(4000) { sensor.power.first() })
                assertEquals(Machine.FLATIRON, sensor.status.value.controller)
                assertFalse(sensor.status.value.calibrationAvailable)
                assertNull(sensor.status.value.profile)
            } finally {
                owner.cancelAndJoin()
            }
            assertEquals(listOf("bind Bike+", "release Bike+"), fixture.calls.toList())
        }
    }

    @Test fun flatironBundlesRequireUsbAndValidatedRawFields() {
        val packet = flatironFrame(AfferFree.USB, 275f, 80, 52, 330, 1)
        assertEquals(AfferFree.FLATIRON, packet.getString(AfferFree.MACHINE))
        assertFalse(packet.containsKey(AfferFree.TARGET_RESISTANCE))
        val sample = checkNotNull(equipmentReading(Machine.FLATIRON, packet))
        assertEquals(275f, sample.watts)
        assertEquals(330, sample.brakePosition)
        assertEquals(1, sample.systemState)
        assertNull(equipmentReading(Machine.PLUS, packet))
        assertNull(equipmentReading(Machine.BIKE, packet))
        packet.putInt(AfferFree.BRAKE_POSITION, 641)
        assertNull(equipmentReading(Machine.FLATIRON, packet))
        packet.putInt(AfferFree.BRAKE_POSITION, 330)
        packet.putString(AfferFree.SOURCE, AfferFree.SENSOR_DATA)
        assertNull(equipmentReading(Machine.FLATIRON, packet))
    }

    @Test fun sharedTabletNeverAdvertisesAntTrainerWithoutTitanIdentification() = runBlocking {
        val fixture = Fixture()
        val owner = SupervisorJob()
        try {
            for ((platform, usb) in listOf(null to null, "" to Machine.NONE, null to Machine.BIKE,
                null to Machine.TREAD, "v1" to Machine.PLUS, "prism" to Machine.PLUS, "caesar" to Machine.PLUS,
                "titanium" to Machine.NONE)) {
                val sensor = fixture.sharedTablet(owner, "G700", platform, usb)
                assertNull(sensor.antPlusTrainer)
                assertFalse(AntPlusServer(fixture, sensor, emptyFlow(), sensor.antPlusTrainer).supportsFitnessEquipment)
            }
        } finally {
            owner.cancelAndJoin()
        }
        assertTrue(fixture.calls.isEmpty())
    }

    @Test fun bikePlusIdentifiesTheBoundComponentWithoutEnablingOriginalBikeCalibration() = runBlocking {
        val fixture = Fixture(plus = true)
        testSession(fixture) { sensor ->
            assertEquals(1234.5f, sensor.power.first())
            val status = sensor.status.value
            val profile = checkNotNull(status.profile)
            assertEquals(BikeProtocol.AffernetBikePlus, profile.protocol)
            assertEquals("com.spop.poverlay.test", profile.endpoint.packageName)
            assertEquals("com.spop.poverlay.sensor.discovery.InterfaceProbeFixtureService", profile.endpoint.className)
            assertEquals(BikeProtocol.AffernetBikePlus.action, profile.endpoint.action)
            assertFalse(status.calibrationAvailable)
        }
        assertEquals(listOf("bind Bike+", "release Bike+"), fixture.calls.toList())
    }

    private fun assertReadOnly(sensor: EquipmentSensorInterface, protocol: BikeProtocol) {
        assertFalse(sensor.supportsTrainerTargets)
        val status = sensor.status.value
        assertTrue(status.connected)
        assertEquals(protocol, status.profile?.protocol)
        assertFalse(status.calibrationAvailable)
        val control = checkNotNull(sensor.bikeControl)
        assertFalse(control.state.value.connected)
        assertFalse(control.localResistance(42))
    }

    @Test fun g700ReleasesFailedBikePlusBeforeSharingReadOnlyV1() = runBlocking {
        val fixture = Fixture("vendor.cycle.V1", legacy = true)
        testSession({ fixture.g700(it) }) { sensor ->
            assertEquals(1234.5f, sensor.power.first())
            assertEquals(0f, sensor.cadence.first())
            assertReadOnly(sensor, BikeProtocol.AffernetV1)
        }
        assertEquals(listOf("bind Bike+", "release Bike+", "discover V1", "bind Affernet", "release Affernet"),
            fixture.calls.toList())
    }

    @Test fun g700SensorDataProbePausesScansWithoutStoppingAffernet() = runBlocking {
        val fixture = Fixture(legacy = true)
        testSession({ fixture.g700(it) }) { sensor ->
            assertEquals(250.5f, sensor.power.first())
            assertReadOnly(sensor, BikeProtocol.SensorData)
        }
        assertEquals(listOf("bind Bike+", "release Bike+", "discover V1", "pause scans",
            "bind SensorData", "release SensorData", "resume scans"), fixture.calls.toList())
    }

    @Test fun g700RejectsWrongDescriptorAndReleasesTheProbe() = runBlocking {
        val fixture = Fixture("vendor.cycle.PLUS")
        testSession({ fixture.g700(it) }) { sensor ->
            sensor.status.first { it.message.startsWith("Native service unavailable") }
            assertFalse(sensor.status.value.connected)
            assertFalse(checkNotNull(sensor.bikeControl).state.value.connected)
        }
        assertEquals(listOf("bind Bike+", "release Bike+", "discover V1", "bind Affernet", "release Affernet"),
            fixture.calls.toList())
    }

    @Test fun verifiedG700BikePlusNeverSwitchesToV1EvenWhenTelemetryStops() = runBlocking {
        val fixture = Fixture("vendor.cycle.V1", plus = true).apply { singlePlusSample = true }
        testSession({ fixture.g700(it) }) { sensor ->
            assertEquals(1234.5f, sensor.power.first())
            assertEquals(BikeProtocol.AffernetBikePlus, sensor.status.value.profile?.protocol)
            assertEquals(0f, sensor.power.first { it == 0f })
            sensor.status.first { it.message.startsWith("Native service unavailable") }
            assertFalse(checkNotNull(sensor.bikeControl).state.value.connected)
        }
        assertEquals(listOf("bind Bike+", "release Bike+"), fixture.calls.toList())
    }

    @Test fun missingControllerAloneDoesNotEnableV1Fallback() = runBlocking {
        val fixture = Fixture("vendor.cycle.V1", legacy = true)
        testSession({ fixture.g700(it, allowV1Fallback = false) }) { sensor ->
            sensor.status.first { it.message.startsWith("Native service unavailable") }
        }
        assertEquals(listOf("bind Bike+", "release Bike+"), fixture.calls.toList())
    }

    @Test fun unconfirmedG700AcceptsOnlyInternalBikeReadingsFromStandaloneAndRestoresDiscovery() = runBlocking {
        val fixture = Fixture()
        testSession({ fixture.g700(it, standalone = true) }) { sensor ->
            assertEquals(197.5f, sensor.power.first())
            assertEquals(EquipmentProvider.Installed, sensor.status.value.provider)
            assertFalse(sensor.status.value.calibrationAvailable)
            assertFalse(checkNotNull(sensor.bikeControl).state.value.connected)
            checkNotNull(fixture.listener).onMetrics(sample().apply {
                putString(AfferFree.SOURCE, AfferFree.METRICS_SERVICE)
                putLong(AfferFree.SEQUENCE, 2L)
            })
            sensor.status.first { it.connected && it.message.endsWith("MetricsService") }
            assertFalse(sensor.status.value.calibrationAvailable)
            assertFalse(checkNotNull(sensor.bikeControl).state.value.connected)
            checkNotNull(fixture.listener).onMetrics(sample().apply {
                putString(AfferFree.SOURCE, AfferFree.USB)
                putLong(AfferFree.SEQUENCE, 3L)
            })
            sensor.status.first { it.message.startsWith("Native service unavailable") }
            assertNull(fixture.listener)
            assertEquals("resume scans", fixture.calls.last())
        }
        assertEquals(listOf("bind Bike+", "release Bike+", "discover V1", "pause scans",
            "bind installed", "subscribe", "unsubscribe", "release installed", "resume scans"), fixture.calls.toList())
    }

    @Test @androidx.test.filters.SdkSuppress(minSdkVersion = 24)
    fun g700CanPreferBuiltInWithoutTakingOverAffernet() = runBlocking {
        val fixture = Fixture()
        val owner = SupervisorJob()
        val reader = SensorDataTest.readerUntilStop(false) { true }
        fixture.builtIn = AfferFreeService.LocalBinder(CoroutineScope(owner), reader) { false }
        try {
            testSession({ fixture.g700(it, forced = true) }) { sensor ->
                assertEquals(219.5f, sensor.power.first())
                assertEquals(EquipmentProvider.BuiltIn, sensor.status.value.provider)
                assertFalse(sensor.status.value.calibrationAvailable)
                assertNull(sensor.bikeControl)
            }
        } finally {
            owner.cancelAndJoin()
        }
        assertEquals(listOf("pause scans", "bind built-in", "release built-in", "resume scans"), fixture.calls.toList())
    }

    @Test fun preferringAfferFreeKeepsOnePassiveBindingUntilTheLastReaderLeaves() = runBlocking {
        val fixture = Fixture().apply { metrics = Metrics.OneSample }
        testSession(fixture, forced = true) {
            assertEquals(197.5f, it.power.first())
            assertTrue(it.status.value.calibrationAvailable)
        }
        assertEquals(0, fixture.metricsLookups)
        assertEquals(listOf("bind passive", "bind installed", "subscribe", "unsubscribe", "release installed",
            "release passive"), fixture.calls.toList())
    }

    @Test fun unavailablePassiveBindingDoesNotBlockAfferFreeOrTriggerAStop() = runBlocking {
        for (result in listOf(Passive.Denied, Passive.Missing)) {
            val fixture = Fixture().apply { passive = result }
            testSession(fixture, forced = true) { assertEquals(197.5f, it.power.first()) }
            assertEquals(listOf("bind passive", "release passive", "bind installed", "subscribe",
                "unsubscribe", "release installed"), fixture.calls.toList())
        }
    }

    @Test fun cancellingDuringTheAffernetProbeReleasesWithoutStoppingOrOpeningTheReader() = runBlocking {
        val fixture = Fixture()
        testSession(fixture, forced = true) { fixture.passiveConnected.await() }
        assertEquals(listOf("bind passive", "release passive"), fixture.calls.toList())
    }

    @Test fun silentInstalledReaderRetriesOnceEvenWhenAndroidDeniesTheStop() = runBlocking {
        val fixture = Fixture().apply { silentUntilStop = true; stopDenied = true }
        testSession(fixture, forced = true) { sensor ->
            assertEquals(197.5f, sensor.power.first())
            assertEquals(EquipmentProvider.Installed, sensor.status.value.provider)
        }
        assertEquals(listOf("bind passive", "bind installed", "subscribe", "unsubscribe", "release installed",
            "release passive", "stop Affernet", "bind installed", "subscribe", "unsubscribe", "release installed"),
            fixture.calls.toList())
    }

    @Test fun standaloneManagingAffernetStartsWithoutAnotherOwner() = runBlocking {
        for (forced in listOf(true, false)) {
            val fixture = Fixture().apply { managesAffernet = true }
            if (InstrumentationRegistry.getArguments().getString("managedAfferFree") == "true") {
                // Optional cross-APK check with the matching standalone build installed.
                assertTrue(installedAfferFree(fixture)?.managesAffernet == true)
            }
            testSession(fixture, forced = forced) { assertEquals(197.5f, it.power.first()) }
            val native = if (forced) emptyList() else listOf("bind Affernet", "release Affernet",
                "bind SensorData", "release SensorData")
            assertEquals(native + listOf("bind installed", "subscribe", "unsubscribe", "release installed"),
                fixture.calls.toList())
        }
    }

    @Test fun nativeSensorDataWinsOverMetricsAndManagedStandalone() = runBlocking {
        val fixture = Fixture(legacy = true).apply { managesAffernet = true; metrics = Metrics.OneSample }
        testSession(fixture) { sensor ->
            assertEquals(250.5f, sensor.power.first())
            assertEquals(EquipmentProvider.SensorData, sensor.status.value.provider)
        }
        assertEquals(0, fixture.metricsLookups)
        assertEquals(listOf("bind Affernet", "release Affernet", "bind SensorData", "release SensorData"),
            fixture.calls.toList())
    }

    @Test fun failedManagedStandaloneMovesStraightToBuiltInAfterAllNativeReaders() = runBlocking {
        val fixture = Fixture().apply {
            managesAffernet = true
            metrics = Metrics.Denied
            installedBindFails = true
        }
        testSession(fixture) { sensor ->
            sensor.status.first { it.provider == EquipmentProvider.BuiltIn && it.message.contains("unavailable") }
        }
        assertEquals(listOf("bind Affernet", "release Affernet", "bind SensorData", "release SensorData",
            "bind Metrics", "release Metrics", "bind installed", "release installed",
            "bind passive", "bind built-in", "release built-in", "release passive"), fixture.calls.toList())
    }

    @Test fun standaloneMetricsReplacesHeldSensorDataWithoutEnablingCalibration() = runBlocking {
        val fixture = Fixture().apply { managesAffernet = true }
        testSession(fixture, forced = true) { sensor ->
            assertEquals(197.5f, sensor.power.first())
            assertTrue(sensor.status.value.calibrationAvailable)
            val listener = checkNotNull(fixture.listener)
            listener.onDisconnected()
            listener.onMetrics(sample().apply {
                putString(AfferFree.SOURCE, AfferFree.METRICS_SERVICE)
                putDouble(AfferFree.WATTS, 121.75)
                putLong(AfferFree.SEQUENCE, 2L)
            })
            sensor.power.first { it == 121.75f }
            assertTrue(sensor.status.value.message.endsWith("MetricsService"))
            assertFalse(sensor.status.value.calibrationAvailable)
            assertEquals(0L, sensor.holdReadingsUntilMs)
            assertEquals("Not tried", sensor.metricsResult)
            listener.onMetrics(sample().apply { putLong(AfferFree.SEQUENCE, 3L) })
            sensor.power.first { it == 197.5f }
            assertTrue(sensor.status.value.calibrationAvailable)
            assertSame(listener, fixture.listener)
        }
    }

    @Test fun standaloneSensorDataRecoversOnTheSameSubscriptionAfterADroppedRound() = runBlocking {
        for (managed in listOf(false, true)) {
            val fixture = Fixture().apply { managesAffernet = managed }
            testSession(fixture, forced = true) { sensor ->
                val watts = async(start = CoroutineStart.UNDISPATCHED) { sensor.power.take(2).toList() }
                assertEquals(197.5f, sensor.power.first())
                val listener = checkNotNull(fixture.listener)
                listener.onDisconnected()
                delay(2_300) // Longer than the measured disconnect and reconnect on a Classic.
                assertTrue(sensor.status.value.connected)
                assertEquals(197.5f, sensor.displayPower.first().watts)
                assertEquals(70f, sensor.cadence.first())
                assertEquals(41f, sensor.resistance.first())
                listener.onDisconnected()
                listener.onMetrics(sample()) // The last pre-disconnect sequence cannot restore the ride.
                listener.onMetrics(sample().apply {
                    putLong(AfferFree.SEQUENCE, 2L)
                    putDouble(AfferFree.WATTS, 205.0)
                })
                assertEquals(listOf(197.5f, 205f), watts.await())
                assertSame(listener, fixture.listener)
                assertTrue(sensor.status.value.calibrationAvailable)
            }
            val subscription = listOf("bind installed", "subscribe", "unsubscribe", "release installed")
            assertEquals(if (managed) subscription else listOf("bind passive") + subscription + "release passive",
                fixture.calls.toList())
        }
    }

    @Test fun realZeroDuringABriefDropReplacesHeldReadingsImmediately() = runBlocking {
        val fixture = Fixture()
        testSession(fixture, forced = true) { sensor ->
            assertEquals(197.5f, sensor.power.first())
            val listener = checkNotNull(fixture.listener)
            listener.onDisconnected()
            listener.onMetrics(sample().apply {
                putLong(AfferFree.SEQUENCE, 2L)
                putDouble(AfferFree.WATTS, 0.0)
                putInt(AfferFree.RPM, 0)
                putInt(AfferFree.RESISTANCE, 35)
            })
            withTimeout(1_000) {
                assertEquals(0f, sensor.power.first { it == 0f })
                assertEquals(0f, sensor.cadence.first())
                assertEquals(35f, sensor.resistance.first())
                assertTrue(sensor.status.value.connected)
            }
        }
    }

    @Test fun silentSensorExpiresFromLastValidSampleEvenWithoutADisconnect() = runBlocking {
        val fixture = Fixture()
        testSession(fixture, forced = true) { sensor ->
            assertEquals(197.5f, sensor.power.first())
            val before = SystemClock.elapsedRealtime()
            // Display and transmitters share the power selector. It must keep the same
            // deadline and clear an expired reading without another averaging interval.
            val output = async {
                val scope = CoroutineScope(SupervisorJob())
                try {
                    val selected = ExternalPowerSensorInterface(sensor, MutableStateFlow(null),
                        scope, SystemClock::elapsedRealtime)
                    assertTrue(selected.holdReadingsUntilMs > before)
                    selected.displayPower.take(2).toList()
                } finally {
                    scope.cancel()
                }
            }
            val listener = checkNotNull(fixture.listener)
            delay(1_500)
            listener.onMetrics(sample()) // duplicate
            listener.onMetrics(sample().apply {
                putLong(AfferFree.SEQUENCE, 2L)
                putLong(AfferFree.RECEIVED_MS, before - 1_000L)
            })
            assertEquals(197.5f, sensor.power.first())
            assertEquals(0f, sensor.power.first { it == 0f })
            assertTrue(SystemClock.elapsedRealtime() - before in 2_700L..4_000L)
            assertEquals(0L, sensor.holdReadingsUntilMs)
            assertEquals(listOf(PowerDisplay(197.5f), PowerDisplay(0f, DisplayPowerSource.Unavailable)),
                withTimeout(500) { output.await() })
            assertEquals(0f, sensor.cadence.first())
            assertEquals(0f, sensor.resistance.first())
            assertFalse(sensor.status.value.connected)
            assertSame(listener, fixture.listener)
        }
    }

    @Test fun originalBikeUsbDisconnectStillHandsOffImmediately() = runBlocking {
        val fixture = Fixture()
        testSession(fixture, forced = true) { sensor ->
            assertEquals(197.5f, sensor.power.first())
            val listener = checkNotNull(fixture.listener)
            listener.onMetrics(sample().apply {
                putString(AfferFree.SOURCE, AfferFree.USB)
                putLong(AfferFree.SEQUENCE, 2L)
            })
            listener.onDisconnected()
            withTimeout(3_000) { while ("release installed" !in fixture.calls) delay(10) }
            assertNull(fixture.listener)
        }
        assertFalse("stop Affernet" in fixture.calls)
    }

    @Test fun repeatedOfflineNoticesAndOldPacketsCannotKeepASilentReaderAlive() = runBlocking {
        val fixture = Fixture()
        testSession(fixture, forced = true) { sensor ->
            assertEquals(197.5f, sensor.power.first())
            val old = checkNotNull(fixture.listener)
            old.onDisconnected()
            assertEquals(0f, sensor.power.first { it == 0f })
            val noise = launch {
                while (isActive && fixture.listener === old) {
                    old.onDisconnected()
                    old.onMetrics(sample())
                    delay(500)
                }
            }
            try {
                assertEquals(197.5f, sensor.power.first { it > 0f })
                assertNotSame(old, fixture.listener)
                assertEquals(EquipmentProvider.Installed, sensor.status.value.provider)
            } finally {
                noise.cancelAndJoin()
            }
        }
        assertEquals(listOf("bind passive", "bind installed", "subscribe", "unsubscribe", "release installed",
            "release passive", "stop Affernet", "bind installed", "subscribe", "unsubscribe", "release installed"),
            fixture.calls.toList())
    }

    @Test @androidx.test.filters.SdkSuppress(minSdkVersion = 24)
    fun builtInSensorDataRetriesAfterReleasingPassiveAndStoppingOnce() = runBlocking {
        verifyBuiltInRecovery(startsLive = false)
    }

    @Test @androidx.test.filters.SdkSuppress(minSdkVersion = 24)
    fun twoMissedRoundsMidRideHoldReadingsAndStopOnceBeforeRebinding() = runBlocking {
        verifyBuiltInRecovery(startsLive = true)
    }

    private suspend fun verifyBuiltInRecovery(startsLive: Boolean) {
        val fixture = Fixture()
        val owner = SupervisorJob()
        var attempts = 0
        val reader = SensorDataTest.readerUntilStop(startsLive) {
            ++attempts
            "stop Affernet" in fixture.calls
        }
        fixture.builtIn = AfferFreeService.LocalBinder(CoroutineScope(owner), reader) { false }
        try {
            testSession(fixture, forced = true, installed = false) { sensor ->
                val expected = if (startsLive) listOf(219.5f, 219.5f) else listOf(219.5f)
                assertEquals(expected, sensor.power.take(expected.size).toList())
                // Only a proven session retries the first missed round without a rebind.
                assertEquals(if (startsLive) 2 else 3, attempts)
            }
        } finally {
            owner.cancelAndJoin()
        }
        assertEquals(listOf("bind passive", "bind built-in", "release passive", "stop Affernet",
            "release built-in"), fixture.calls.toList())
    }

    @Test fun failedStandaloneBindKeepsPassiveThroughBuiltInHandoff() = runBlocking {
        val fixture = Fixture().apply { installedBindFails = true }
        testSession(fixture, forced = true) {
            while ("release built-in" !in fixture.calls) delay(10)
        }
        assertEquals(listOf("bind passive", "bind installed", "release installed", "bind built-in",
            "release built-in", "release passive"), fixture.calls.toList())
    }

    @Test fun missingStandaloneAppGoesStraightToPrivateService() = runBlocking {
        val fixture = Fixture()
        testSession(fixture, forced = true, installed = false) {
            while ("release built-in" !in fixture.calls) delay(10)
        }
        assertEquals(listOf("bind passive", "bind built-in", "release built-in", "release passive"),
            fixture.calls.toList())
    }

    @Test fun captureRetainsOneAfferFreeReaderAndPairsRawWattsUntilDisconnect() = runBlocking {
        val fixture = Fixture()
        val id = "afferfree-calibration-${System.nanoTime()}"
        val directory = File(fixture.cacheDir, id).apply { mkdirs() }
        val context = object : ContextWrapper(fixture) {
            override fun getFilesDir() = directory
            override fun getSharedPreferences(name: String, mode: Int) = fixture.getSharedPreferences("$id-$name", mode)
            override fun stopService(intent: Intent): Boolean {
                assertEquals(CalibrationCaptureService::class.java.name, intent.component?.className)
                return true
            }
        }
        val owner = SupervisorJob()
        val model = GrupettoCalibrationManager(context)
        val pedals = MutableStateFlow<ExternalPowerReading?>(null)
        lateinit var capture: BikeCalibrationManager
        val sensor = EquipmentSensorInterface(fixture, CoroutineScope(owner), Machine.BIKE, false,
            installed = { AfferFreeEndpoint(AfferFree.intent()) }, internalBike = { true }, powerCalibration = model,
            metricsAvailable = { false },
            onCalibrationLost = { withContext(Dispatchers.Main) { capture.stopIfCollecting() } })
        capture = BikeCalibrationManager(context, pedals, false, model) { sensor }
        val point = CalibrationSample(675.0, 70.0, 200.0, 220.0, 1)
        val original = CalibrationCapture("bike", "meter", 2040490, List(31) { 175 + it * 40 }, listOf(point))
        try {
            withTimeout(10_000) {
                withContext(Dispatchers.Main) {
                    model.importBackup(CalibrationBackup(null, updateUnifiedCalibration(original, null)))
                    model.activate(true)
                }
                model.state.first { it.active }
                val settings = launch { sensor.power.collect() }
                sensor.status.first { it.connected }
                assertTrue(capture.supported)
                assertFalse(capture.boardSetupSupported)
                val listener = checkNotNull(fixture.listener)
                val packets = launch {
                    var sequence = 1L
                    while (isActive) {
                        pedals.value = ExternalPowerReading(217, SystemClock.elapsedRealtime(), "meter")
                        listener.onMetrics(sample().apply {
                            putLong(AfferFree.SEQUENCE, ++sequence)
                            putInt(AfferFree.ADC, 675)
                        })
                        delay(100)
                    }
                }
                val display = sensor.displayPower.first { it.source == DisplayPowerSource.Corrected }
                assertEquals(217.25f, display.watts, .001f)
                assertEquals(197.5f, display.nativeWatts)
                withContext(Dispatchers.Main) {
                    capture.updateStreamSettings(CalibrationStreamSettings(settleSeconds = 0))
                    model.record(true, null)
                    capture.setEnabled(true)
                }
                capture.state.first { it.frame != null }
                settings.cancelAndJoin()
                // The shared reader normally stops one second after the last consumer leaves.
                capture.state.first { it.sampleCount >= 3 }
                packets.cancelAndJoin()
                listener.onDisconnected()
                model.state.first { !it.recording }
                assertFalse(capture.supported)
                assertTrue(model.state.value.active)
                assertNull(model.afferFreePosition)
                val recorded = capture.savedCapture()!!
                assertEquals(original.bike, recorded.bike)
                assertTrue(recorded.samples.all { it.nativeWatts == 197.5 && it.pedalWatts == 217.0 &&
                    it.ad == 675.0 && it.temperature != null })
                assertEquals(1, fixture.calls.count { it == "subscribe" })
                assertFalse("bind Affernet" in fixture.calls)
            }
        } finally {
            withContext(Dispatchers.Main) { capture.stop() }
            owner.cancelAndJoin()
            directory.deleteRecursively()
        }
    }

    @Test fun bikePlusAndTreadSkipTheOriginalBikeReader() = runBlocking {
        for ((machine, native) in listOf(Machine.PLUS to SensorSelection.BikePlus, Machine.TREAD to SensorSelection.Tread)) {
            val fixture = Fixture()
            val owner = SupervisorJob()
            val sensor = EquipmentSensorInterface(fixture, CoroutineScope(owner), machine, false,
                native = native, allowV1Fallback = true,
                discover = { fixture.calls += "discover V1"; emptyList() },
                metricsAvailable = { fixture.calls += "check Metrics"; true },
                installed = { null }, internalBike = { false })
            val power = launch { sensor.power.collect() }
            try {
                withTimeout(5_000) { while ("release built-in" !in fixture.calls) delay(10) }
            } finally {
                power.cancelAndJoin()
                owner.cancelAndJoin()
            }
            assertEquals(listOf("bind ${machine.label}", "release ${machine.label}", "stop Affernet",
                "bind built-in", "release built-in"), fixture.calls.toList())
        }
    }

    @Test fun bikePlusUsbWaitsForTheConsoleAndAllowsExplicitRetryAfterDenial() = runBlocking {
        val owner = SupervisorJob()
        val scope = CoroutineScope(owner)
        val fixture = Fixture()
        var requests = 0
        val service = AfferFreeService.LocalBinder(scope,
            AfferFreeReader(Machine.PLUS) { throw UsbPermissionRequired() }) { requests++; true }
        fixture.builtIn = service
        val sensor = EquipmentSensorInterface(fixture, scope, Machine.PLUS, false,
            native = SensorSelection.BikePlus, installed = { null }, metricsAvailable = { false })
        try {
            scope.launch { sensor.power.collect() }
            withTimeout(5_000) { sensor.status.first { it.needsBikePlusUsb } }
            assertEquals(0, requests) // Background readers cannot prompt.
            sensor.requestUsbAccess(automatic = true)
            sensor.requestUsbAccess() // A tap while Android is already asking.
            assertEquals(1, requests)
            service.onUsbPermissionResult() // Denied. Resuming the console must not ask again.
            sensor.requestUsbAccess(automatic = true)
            assertEquals(1, requests)
            sensor.requestUsbAccess()
            assertEquals(2, requests)
        } finally {
            owner.cancelAndJoin()
        }
        assertEquals(listOf("bind Bike+", "release Bike+", "stop Affernet", "bind built-in", "release built-in"),
            fixture.calls.toList())
    }

    @Test fun installedBikePlusDiscardsDuplicateSamplesAndRejectsWritesAfterRelease() = runBlocking {
        val writes = mutableListOf<Int>()
        val service = object : FixtureApi() {
            override fun getLatest(): Bundle? = null
            override fun subscribe(listener: IMetricsListener) {
                for ((sequence, level) in listOf(1L to 38, 1L to 60, 2L to 39)) {
                    listener.onMetrics(sample().apply {
                        putLong(AfferFree.SEQUENCE, sequence)
                        putString(AfferFree.MACHINE, AfferFree.BIKE_PLUS)
                        putString(AfferFree.SOURCE, AfferFree.USB)
                        putInt(AfferFree.TARGET_RESISTANCE, level)
                        putInt(AfferFree.MOTOR_POSITION, 2000 + level)
                    })
                }
            }
            override fun unsubscribe(listener: IMetricsListener) = Unit
            override fun setResistance(percent: Int) { writes += percent }
        }
        val client = InstalledAfferFree(Machine.PLUS, service)
        assertFalse(client.setResistance(10))
        val readings = withTimeout(3_000) {
            client.events.filterIsInstance<Reading>().onEach { assertTrue(client.setResistance(it.resistance)) }.take(2).toList()
        }
        assertEquals(listOf(38, 39), readings.map { it.resistance })
        for (reading in readings) {
            val time = checkNotNull(reading.receivedMs)
            assertEquals(BikeSample(197.5f, 70f, reading.resistance, time, 41, 2000 + reading.resistance),
                reading.bikeSample())
        }
        assertFalse(client.setResistance(40))
        assertEquals(listOf(38, 39), writes)
    }

    @Test fun installedPowerModeNeverIssuesAnOrdinaryResistanceWrite() = runBlocking {
        val at = SystemClock.elapsedRealtime() - 80
        val service = object : FixtureApi() {
            override fun getLatest(): Bundle? = null
            override fun subscribe(listener: IMetricsListener) {
                listener.onMetrics(sample().apply {
                    putString(AfferFree.MACHINE, AfferFree.BIKE_PLUS)
                    putString(AfferFree.SOURCE, AfferFree.USB)
                    putInt(AfferFree.TARGET_RESISTANCE, 43)
                    putInt(AfferFree.MOTOR_POSITION, 2591)
                    putInt(AfferFree.POWER_MODE, 1)
                    putInt(AfferFree.TARGET_WATTS, 305)
                    putFloat(AfferFree.POWER_TARGET_RESISTANCE, 42.75f)
                    putLong(AfferFree.RECEIVED_MS, at)
                })
            }
            override fun unsubscribe(listener: IMetricsListener) = Unit
            override fun setResistance(percent: Int) = fail("Power mode owns resistance")
        }
        val client = InstalledAfferFree(Machine.PLUS, service)
        val reading = withTimeout(3_000) {
            client.events.filterIsInstance<Reading>().onEach { assertFalse(client.setResistance(30)) }.first()
        }
        assertEquals(BikeSample(197.5f, 70f, 43, at, 41, 2591, 1, 305), reading.bikeSample())
        assertEquals(42.75f, reading.powerTargetResistance)
        assertFalse(client.setResistance(40))
    }

    @Test fun stockBikePlusCoreSamplePreservesBothLevelsAndPositionWithoutOverflow() = runBlocking {
        for (position in listOf(2912L, Long.MAX_VALUE)) {
            val reading = CompletableDeferred<BikeSample>()
            val binder = object : Binder() {
                override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                    check(code == 14)
                    checkNotNull(reply).apply {
                        writeNoException()
                        writeInt(1)
                        writeLong(81)
                        writeLong(20050)
                        writeLong(position)
                        writeLong(0)
                        writeInt(38)
                        writeInt(40)
                    }
                    return true
                }
            }
            val sensor = BikePlusCombinedSensor(binder) { if (it != null) reading.complete(it) }
            val started = SystemClock.elapsedRealtime()
            sensor.start()
            try {
                val sample = withTimeout(3_000) { reading.await() }
                assertTrue(sample.timestamp in started..SystemClock.elapsedRealtime())
                assertEquals(38, sample.actualResistance)
                assertEquals(40, sample.targetResistance)
                assertEquals(if (position == Long.MAX_VALUE) null else 2912, sample.motorPosition)
            } finally {
                sensor.stop()
            }
        }
    }

    @Test fun lateBikePlusResponseCannotRearmOrDisarmTheReplacementProvider() {
        val started = CountDownLatch(1)
        val finish = CountDownLatch(1)
        lateinit var poller: Thread
        val updates = CopyOnWriteArrayList<String>()
        val binder = object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                check(code == 14)
                poller = Thread.currentThread()
                started.countDown()
                check(finish.await(5, TimeUnit.SECONDS))
                checkNotNull(reply).apply {
                    writeNoException()
                    writeInt(1)
                    writeLong(82)
                    writeLong(21000)
                    writeLong(0)
                    writeLong(0)
                    writeInt(31)
                    writeInt(31)
                }
                return true
            }
        }
        val sensor = BikePlusCombinedSensor(binder) { updates.add(if (it == null) "stop" else "sample") }
        sensor.start()
        try {
            assertTrue(started.await(3, TimeUnit.SECONDS))
            sensor.stop()
            updates.add("replacement connected")
        } finally {
            finish.countDown()
        }
        poller.join(3_000)
        assertFalse(poller.isAlive)
        assertEquals(listOf("stop", "replacement connected"), updates.toList())
    }

    @Test fun originalBikeDisplaysAndSharesCorrectedWattsWhilePreservingRawPower() = runBlocking {
        val reading = Reading(197.5f, 70f, 41, source = AfferFree.SENSOR_DATA, adc = 675)
        for (share in listOf(false, true)) {
            val sensor = AfferFreeSensorInterface(Machine.BIKE, share)
            val outgoing = async(start = CoroutineStart.UNDISPATCHED) { sensor.frames.first() }
            sensor.publish(reading, corrected = 215f)
            assertEquals(197.5f, sensor.nativePower.first())
            assertEquals(215f, sensor.power.first())
            assertEquals(PowerDisplay(215f, DisplayPowerSource.Corrected, 197.5f), sensor.displayPower.first())
            if (share) {
                val packet = withTimeout(1_000) { outgoing.await() }
                assertEquals(215.0, packet.getDouble(AfferFree.WATTS), 0.0)
                assertEquals(675, packet.getInt(AfferFree.ADC))
            } else {
                yield()
                assertFalse(outgoing.isCompleted)
                outgoing.cancelAndJoin()
            }
            sensor.publish(reading.copy(adc = null))
            assertEquals(PowerDisplay(197.5f), sensor.displayPower.first())
        }
    }

    @Test fun standaloneOriginalBikeKeepsSensorTimeAndOnlyValidRawResistance() {
        val packet = sample()
        val received = SystemClock.elapsedRealtime() - 200
        packet.putLong(AfferFree.RECEIVED_MS, received)
        for (source in listOf(AfferFree.SENSOR_DATA, AfferFree.USB)) {
            packet.putString(AfferFree.SOURCE, source)
            for ((adc, expected) in listOf(-1 to null, 0 to null, 1 to 1, 675 to 675, 9999 to 9999, 10000 to null)) {
                packet.putInt(AfferFree.ADC, adc)
                val reading = checkNotNull(equipmentReading(Machine.BIKE, packet))
                assertEquals(received, reading.receivedMs)
                assertEquals(expected, reading.adc)
            }
        }
    }

    @Test fun bikePlusAndTreadIgnoreOriginalBikeCorrection() = runBlocking {
        val plus = AfferFreeSensorInterface(Machine.PLUS, share = true)
        plus.publish(Reading(197.5f, 70f, 41), corrected = 215f)
        assertEquals(PowerDisplay(197.5f), plus.displayPower.first())
        val tread = AfferFreeSensorInterface(Machine.TREAD, share = false)
        tread.publish(Reading(speedTenths = 0), corrected = 215f)
        assertEquals(PowerDisplay(0f), tread.displayPower.first())
    }

    @Test fun workoutMetricsKeepTheirSourceAndTimestampWithoutRawSensorFields() {
        val received = SystemClock.elapsedRealtime() - 1500
        val packet = sample().apply {
            putString(AfferFree.SOURCE, AfferFree.METRICS_SERVICE)
            putLong(AfferFree.RECEIVED_MS, received)
            putInt(AfferFree.ADC, 675)
        }
        assertEquals(Reading(197.5f, 70f, 41, source = AfferFree.METRICS_SERVICE, receivedMs = received),
            equipmentReading(Machine.BIKE, packet))
        assertNull(equipmentReading(Machine.PLUS, packet))
        assertNull(equipmentReading(Machine.TREAD, packet))
        packet.putLong(AfferFree.RECEIVED_MS, SystemClock.elapsedRealtime() - AfferFree.METRICS_MAX_AGE_MS - 1)
        assertNull(equipmentReading(Machine.BIKE, packet))
    }

    @Test fun standaloneSamplesRequireFreshMatchingCompleteTelemetry() {
        val packet = sample()
        assertEquals(Reading(197.5f, 70f, 41, source = AfferFree.SENSOR_DATA, receivedMs = packet.getLong(AfferFree.RECEIVED_MS)),
            equipmentReading(Machine.BIKE, packet))
        assertNull(equipmentReading(Machine.PLUS, packet))
        assertNull(equipmentReading(Machine.NONE, packet))
        assertNull(equipmentReading(Machine.BIKE, sample().apply { remove(AfferFree.RPM) }))
        assertNull(equipmentReading(Machine.BIKE, sample().apply { putDouble(AfferFree.WATTS, Double.NaN) }))
        assertNull(equipmentReading(Machine.BIKE, sample().apply { putString(AfferFree.SOURCE, "unknown") }))
        packet.putLong(AfferFree.RECEIVED_MS, SystemClock.elapsedRealtime() - 750)
        assertNotNull(equipmentReading(Machine.BIKE, packet))
        packet.putString(AfferFree.SOURCE, AfferFree.USB)
        assertNull(equipmentReading(Machine.BIKE, packet))
        packet.putLong(AfferFree.RECEIVED_MS, SystemClock.elapsedRealtime())
        packet.putString(AfferFree.MACHINE, AfferFree.BIKE_PLUS)
        packet.putInt(AfferFree.TARGET_RESISTANCE, 44)
        val received = packet.getLong(AfferFree.RECEIVED_MS)
        val legacy = checkNotNull(equipmentReading(Machine.PLUS, packet))
        assertEquals(Reading(197.5f, 70f, 44, actualResistance = 41, receivedMs = received), legacy)
        assertNull(legacy.bikeSample().motorPosition)
        packet.putString(AfferFree.MOTOR_POSITION, "bad")
        assertNull(checkNotNull(equipmentReading(Machine.PLUS, packet)).motorPosition)
        packet.putInt(AfferFree.MOTOR_POSITION, 0)
        assertEquals(0, checkNotNull(equipmentReading(Machine.PLUS, packet)).motorPosition)
        packet.putString(AfferFree.MACHINE, AfferFree.TREAD)
        packet.putDouble(AfferFree.SPEED_MPH, 6.4)
        packet.putDouble(AfferFree.GRADE_PERCENT, 3.5)
        assertEquals(Reading(speedTenths = 64, inclineTenths = 35), equipmentReading(Machine.TREAD, packet))
    }

    @Test fun standaloneWithoutPermissionSurfacesActionableErrorWithoutFightingBuiltInUsb() = runBlocking {
        for (forced in listOf(false, true)) {
            val fixture = Fixture(plus = false).apply {
                installedPermissionGranted = false
            }
            val owner = SupervisorJob()
            val sensor = EquipmentSensorInterface(
                fixture, CoroutineScope(owner), Machine.PLUS, false,
                native = if (forced) null else SensorSelection.BikePlus,
                installed = { AfferFreeEndpoint(AfferFree.intent(), managesAffernet = false, permissionGranted = false) },
                metricsAvailable = { false },
                internalBike = { false },
            )
            val power = launch { sensor.power.collect() }
            try {
                withTimeout(5_000) {
                    val status = sensor.status.first { it.standalonePermissionDenied }
                    assertTrue(status.terminalError)
                    assertFalse(status.connected)
                    assertEquals(EquipmentProvider.Installed, status.provider)
                    assertEquals(STANDALONE_AFFERFREE_PERMISSION_MESSAGE, status.message)
                }
            } finally {
                power.cancelAndJoin()
                owner.cancelAndJoin()
            }
            assertFalse("Must not bind standalone when permission is denied", "bind installed" in fixture.calls)
            assertFalse("Must not fall back to built-in USB reader", "bind built-in" in fixture.calls)
            assertFalse("Must not stop Affernet for built-in fallback", "stop Affernet" in fixture.calls)
        }
    }

    @Test fun standaloneWithoutPermissionSkipsSensorDataAndBuiltInWithoutTouchingAffernet() = runBlocking {
        for (manages in listOf(false, true)) {
            val fixture = Fixture(legacy = true).apply {
                managesAffernet = manages
                installedPermissionGranted = false
            }
            testSession(fixture) { sensor ->
                val status = sensor.status.first { it.standalonePermissionDenied }
                assertTrue(status.terminalError)
                assertFalse(status.connected)
                assertEquals(STANDALONE_AFFERFREE_PERMISSION_MESSAGE, status.message)
            }
            assertFalse("Must not hold passive Affernet when standalone is installed", "bind passive" in fixture.calls)
            assertFalse("Must not open SensorData UART while standalone owns it", "bind SensorData" in fixture.calls)
            assertFalse("Must not stop Affernet while standalone is installed", "stop Affernet" in fixture.calls)
            assertFalse("bind installed" in fixture.calls)
            assertFalse("bind built-in" in fixture.calls)
        }
    }

    @Test fun standaloneWithoutPermissionStillAllowsReadOnlyMetricsService() = runBlocking {
        val fixture = Fixture(legacy = true).apply {
            managesAffernet = true
            installedPermissionGranted = false
            metrics = Metrics.OneSample
        }
        testSession(fixture) { sensor ->
            assertEquals(216.5f, sensor.power.first())
            assertEquals(EquipmentProvider.Metrics, sensor.status.value.provider)
            assertFalse(sensor.status.value.standalonePermissionDenied)
        }
        assertFalse("bind passive" in fixture.calls)
        assertFalse("bind SensorData" in fixture.calls)
        assertFalse("bind installed" in fixture.calls)
        assertFalse("bind built-in" in fixture.calls)
    }

    @Test fun securityExceptionDuringStandaloneBindDoesNotFallBackToBuiltIn() = runBlocking {
        val fixture = Fixture().apply {
            installedBindThrowsSecurity = true
        }
        testSession(fixture, forced = true) { sensor ->
            val status = sensor.status.first { it.standalonePermissionDenied }
            assertTrue(status.terminalError)
            assertEquals(STANDALONE_AFFERFREE_PERMISSION_MESSAGE, status.message)
        }
        assertTrue("bind installed" in fixture.calls)
        assertFalse("bind built-in" in fixture.calls)
    }
}
