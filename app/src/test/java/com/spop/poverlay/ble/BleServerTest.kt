package com.spop.poverlay.ble

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.BluetoothLeAdvertiser
import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import com.spop.poverlay.sensor.interfaces.SensorInterface
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import io.mockk.verifyOrder
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelChildren
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

class BleServerTest {

    private lateinit var context: Context
    private lateinit var bluetoothManager: BluetoothManager
    private lateinit var sensorInterface: SensorInterface
    private lateinit var timeProvider: FakeTimeProvider
    private lateinit var bleServer: BleServer

    @Before
    fun setup() {
        context = mockk(relaxed = true)
        bluetoothManager = mockk(relaxed = true)
        sensorInterface = mockk(relaxed = true)
        every { sensorInterface.power } returns flowOf(0f)
        every { sensorInterface.cadence } returns flowOf(0f)
        every { sensorInterface.resistance } returns flowOf(0f)
        every { sensorInterface.incline } returns flowOf(0f)
        timeProvider = FakeTimeProvider()
        // Initialize with default time 0
        timeProvider.currentTime = 0
        bleServer = BleServer(context, bluetoothManager, sensorInterface, timeProvider)
    }

    @Test
    fun `initial values are zero`() {
        assertEquals(0L, bleServer.cscCumulativeWheelRev)
        assertEquals(0, bleServer.cscLastWheelEvtTime)
        assertEquals(0, bleServer.cscCumulativeCrankRev)
        assertEquals(0, bleServer.cscLastCrankEvtTime)
    }

    @Test
    fun `updateWheelAndCrankRev updates wheel revs correctly`() {
        // speed 30km/h = 8.333 m/s. 
        // Wheel size 2.127m
        // RPM = (8.333 / 2.127) * 60 = 235.0728 RPM
        // Revs per second = 3.91788
        
        // Advance time by 1 second
        timeProvider.currentTime = 1000
        bleServer.updateWheelAndCrankRev(30f, 0f)
        
        // Expected revs: floor(3.91788) = 3
        assertEquals(3L, bleServer.cscCumulativeWheelRev)
        
        // Residual should be ~0.91788
        
        // Advance time by another 1 second
        timeProvider.currentTime = 2000
        bleServer.updateWheelAndCrankRev(30f, 0f)
        
        // Total elapsed 2s. Total revs should be 3.91788 * 2 = 7.83576
        // floor(7.83576) = 7.
        // Logic: 3 (existing) + floor(residual 0.91788 + new 3.91788) 
        // = 3 + floor(4.83576) = 3 + 4 = 7.
        assertEquals(7L, bleServer.cscCumulativeWheelRev)
    }

    @Test
    fun `updateWheelAndCrankRev updates crank revs correctly`() {
        // Cadence 90 RPM
        // Revs per second = 90 / 60 = 1.5
        
        // Advance 1s
        timeProvider.currentTime = 1000
        bleServer.updateWheelAndCrankRev(0f, 90f)
        
        // Expected: floor(1.5) = 1
        assertEquals(1, bleServer.cscCumulativeCrankRev)
        
        // Residual 0.5
        
        // Advance 1s
        timeProvider.currentTime = 2000
        bleServer.updateWheelAndCrankRev(0f, 90f)
        
        // New delta: 1.5. Total residual: 0.5 + 1.5 = 2.0.
        // Add 2. Total 1 + 2 = 3.
        assertEquals(3, bleServer.cscCumulativeCrankRev)
    }

    @Test
    fun `no updates when speed and cadence are zero`() {
        timeProvider.currentTime = 1000
        bleServer.updateWheelAndCrankRev(0f, 0f)
        assertEquals(0L, bleServer.cscCumulativeWheelRev)
        assertEquals(0, bleServer.cscCumulativeCrankRev)
    }

    @Test
    fun `updates event time correctly`() {
        // Cadence 60 RPM -> 1 rev per second.
        // Period = 1s = 1024 ticks (since unit is 1/1024s)
        
        timeProvider.currentTime = 1000
        bleServer.updateWheelAndCrankRev(0f, 60f)
        
        // 1 rev added.
        // Last event time should increase by Period * 1 = 1024.
        assertEquals(1024, bleServer.cscLastCrankEvtTime)
        
        // Advance another second
        timeProvider.currentTime = 2000
        bleServer.updateWheelAndCrankRev(0f, 60f)
        
        assertEquals(2048, bleServer.cscLastCrankEvtTime)
    }
    
    @Test
    fun `handle event time wrapping`() {
        // Force event time to near limit
        // We can't set it directly as it's private set, but we can fast forward
        // However, simulating 65536 worth of ticks takes a bit of simulated time.
        // 65536 ticks / 1024 ticks/s = 64 seconds at 60rpm.
        
        // Let's do 70 seconds at 60 RPM
        timeProvider.currentTime = 70_000
        bleServer.updateWheelAndCrankRev(0f, 60f)
        
        // 70 revs. 70 * 1024 = 71680 ticks.
        // Wrapped: 71680 % 65536 = 6144
        assertEquals(6144, bleServer.cscLastCrankEvtTime)
    }

    @Test
    fun `concurrent starts cannot overlap GATT server registrations`() {
        mockkStatic(ContextCompat::class)
        every { ContextCompat.checkSelfPermission(context, any()) } returns
            PackageManager.PERMISSION_GRANTED
        val adapter = mockk<BluetoothAdapter>(relaxed = true)
        val advertiser = mockk<BluetoothLeAdvertiser>(relaxed = true)
        every { bluetoothManager.adapter } returns adapter
        every { adapter.state } returns BluetoothAdapter.STATE_ON
        every { adapter.bluetoothLeAdvertiser } returns advertiser
        val activeOpens = AtomicInteger(0)
        val maximumActiveOpens = AtomicInteger(0)
        every { bluetoothManager.openGattServer(context, any()) } answers {
            val active = activeOpens.incrementAndGet()
            maximumActiveOpens.updateAndGet { current -> maxOf(current, active) }
            Thread.sleep(50)
            activeOpens.decrementAndGet()
            null
        }

        try {
            val ready = CountDownLatch(2)
            val start = CountDownLatch(1)
            val workers = List(2) {
                Thread {
                    ready.countDown()
                    start.await()
                    bleServer.start()
                }.also { it.start() }
            }

            ready.await()
            start.countDown()
            workers.forEach { it.join() }

            assertEquals(1, maximumActiveOpens.get())
        } finally {
            unmockkStatic(ContextCompat::class)
        }
    }

    @Test
    fun `startup requests Grupetto name before registering GATT`() = withStartupAdapter { adapter ->
        every { adapter.name } returns "PLTN-TTR01"
        every { adapter.setName("Grupetto") } returns true

        bleServer.start()

        verifyOrder {
            adapter.setName("Grupetto")
            bluetoothManager.openGattServer(context, any())
        }
    }

    @Test
    fun `startup leaves an already correct adapter name alone`() = withStartupAdapter { adapter ->
        every { adapter.name } returns "Grupetto"

        bleServer.start()

        verify(exactly = 0) { adapter.setName(any()) }
        verify(exactly = 1) { bluetoothManager.openGattServer(context, any()) }
    }

    @Test
    fun `rejected rename does not prevent BLE startup`() = withStartupAdapter { adapter ->
        every { adapter.name } returns "PLTN-TTR01"
        every { adapter.setName("Grupetto") } returns false

        bleServer.start()

        verify(exactly = 1) { adapter.setName("Grupetto") }
        verify(exactly = 1) { bluetoothManager.openGattServer(context, any()) }
    }

    @Test
    fun `permission revoked during rename does not crash startup`() = withStartupAdapter { adapter ->
        every { adapter.name } returns "PLTN-TTR01"
        every { adapter.setName("Grupetto") } throws SecurityException("Permission revoked")

        bleServer.start()

        verify(exactly = 1) { bluetoothManager.openGattServer(context, any()) }
    }

    private fun withStartupAdapter(test: (BluetoothAdapter) -> Unit) {
        mockkStatic(ContextCompat::class)
        every { ContextCompat.checkSelfPermission(context, any()) } returns PackageManager.PERMISSION_GRANTED
        val adapter = mockk<BluetoothAdapter>(relaxed = true)
        every { bluetoothManager.adapter } returns adapter
        every { adapter.state } returns BluetoothAdapter.STATE_ON
        every { adapter.bluetoothLeAdvertiser } returns mockk(relaxed = true)
        // Stop at GATT registration so these tests don't need real Android services.
        every { bluetoothManager.openGattServer(context, any()) } returns null
        try {
            test(adapter)
        } finally {
            unmockkStatic(ContextCompat::class)
        }
    }

    @Test
    fun `descriptor reads are forwarded to the owning service`() {
        val device = mockk<android.bluetooth.BluetoothDevice>()
        val descriptor = mockk<android.bluetooth.BluetoothGattDescriptor>()
        val service = mockk<BaseBleService>(relaxed = true)
        val uuid = java.util.UUID.fromString("00001818-0000-1000-8000-00805f9b34fb")
        every { descriptor.characteristic.service.uuid } returns uuid
        every { service.service.uuid } returns uuid
        BleServer::class.java.getDeclaredField("registeredServices").apply {
            isAccessible = true
            @Suppress("UNCHECKED_CAST")
            (get(bleServer) as MutableList<BaseBleService>).add(service)
        }

        bleServer.onDescriptorReadRequest(device, 7, 0, descriptor)

        verify(exactly = 1) { service.onDescriptorReadRequest(device, 7, 0, descriptor) }
    }

    @Test
    fun `service added after client connects receives onConnected`() {
        val device = mockk<android.bluetooth.BluetoothDevice>(relaxed = true)
        every { device.address } returns "AA:BB:CC:DD:EE:FF"
        val gattService = mockk<android.bluetooth.BluetoothGattService>()
        val service = mockk<BaseBleService>(relaxed = true)
        val uuid = java.util.UUID.fromString("00001826-0000-1000-8000-00805f9b34fb")
        every { gattService.uuid } returns uuid
        every { service.service } returns gattService

        val nextService = mockk<BaseBleService>(relaxed = true)
        val gattServer = mockk<BluetoothGattServer>(relaxed = true)
        every { gattServer.addService(any()) } returns true
        BleServer::class.java.getDeclaredField("gattServer").apply {
            isAccessible = true
            set(bleServer, gattServer)
        }
        BleServer::class.java.getDeclaredField("currentlyRegisteringService").apply {
            isAccessible = true
            set(bleServer, service)
        }
        BleServer::class.java.getDeclaredField("servicesToRegister").apply {
            isAccessible = true
            @Suppress("UNCHECKED_CAST")
            (get(bleServer) as java.util.LinkedList<BaseBleService>).add(nextService)
        }

        try {
            bleServer.onConnectionStateChange(
                device,
                android.bluetooth.BluetoothGatt.GATT_SUCCESS,
                android.bluetooth.BluetoothProfile.STATE_CONNECTED
            )
            verify(exactly = 0) { service.onConnected(device) }

            bleServer.onServiceAdded(android.bluetooth.BluetoothGatt.GATT_SUCCESS, gattService)

            verify(exactly = 1) { service.onConnected(device) }
        } finally {
            bleServer.coroutineContext.cancel()
        }
    }

    @Test
    fun `stop closes GATT server without clearing services first`() {
        val gattServer = mockk<BluetoothGattServer>(relaxed = true)
        BleServer::class.java.getDeclaredField("gattServer").apply {
            isAccessible = true
            set(bleServer, gattServer)
        }

        bleServer.stop()

        verify(exactly = 0) { gattServer.clearServices() }
        verify(exactly = 1) { gattServer.close() }
    }

    @Test
    fun `transmitted resistance follows increases and decreases without smoothing`() = runBlocking {
        val resistance = MutableStateFlow(99f)
        every { sensorInterface.resistance } returns resistance
        every { sensorInterface.speed } returns flowOf(0f)
        withBikePackets { packets ->
            for (level in listOf(99, 100, 99, 1, 0, 100)) {
                resistance.value = level.toFloat()
                val packet = withTimeout(5_000) { packets.receive() }
                val transmitted = (packet[6].toInt() and 0xFF) or
                    ((packet[7].toInt() and 0xFF) shl 8)
                assertEquals("Latest received resistance $level", level, transmitted)
            }
        }
    }

    @Test
    fun `shared BLE and DirCon telemetry forwards overlay watts without another average`() = runBlocking {
        val power = MutableStateFlow(195.5f)
        every { sensorInterface.power } returns power
        every { sensorInterface.speed } returns flowOf(0f)
        withBikePackets { packets ->
            for (watts in listOf(195.5f, 300f, 50f, 0f)) {
                power.value = watts
                val packet = withTimeout(5000) { packets.receive() }
                val transmitted = (packet[8].toInt() and 255) or ((packet[9].toInt() and 255) shl 8)
                assertEquals(com.spop.poverlay.sensor.power.telemetryWatts(watts), transmitted)
            }
        }
    }

    @Test
    fun `BLE and DirCon keep sending the same bike packet only until the sensor deadline`() = runBlocking {
        val rpm = MutableStateFlow(86f)
        every { sensorInterface.cadence } returns rpm
        every { sensorInterface.power } returns flowOf(219.5f)
        every { sensorInterface.resistance } returns flowOf(31f)
        every { sensorInterface.speed } returns flowOf(20f)
        every { sensorInterface.holdReadingsUntilMs } returns 3_000L
        withBikePackets { packets ->
            val expected = FitnessMachineData.encode(86f, 219.5f, 20f, 31f)
            for (ms in listOf(500L, 1_500L, 2_500L)) {
                timeProvider.currentTime = ms
                assertArrayEquals(expected, withTimeout(2_500) { packets.receive() })
            }
            timeProvider.currentTime = 3_000L
            assertNull(withTimeoutOrNull(1_300) { packets.receive() })
            val cranks = bleServer.cscCumulativeCrankRev
            val wheels = bleServer.cscCumulativeWheelRev
            timeProvider.currentTime = 8_000L
            assertNull(withTimeoutOrNull(1_100) { packets.receive() })
            timeProvider.currentTime = 9_000L
            every { sensorInterface.holdReadingsUntilMs } returns 12_000L
            rpm.value = 87f
            assertArrayEquals(FitnessMachineData.encode(87f, 219.5f, 20f, 31f),
                withTimeout(2_500) { packets.receive() })
            // Only a second of riding elapsed after the outage. Do not backfill distance.
            assertTrue(bleServer.cscCumulativeCrankRev - cranks in 1..2)
            assertTrue(bleServer.cscCumulativeWheelRev - wheels in 4L..5L)
        }
    }

    @Test
    fun `BLE and DirCon replace held readings on a genuine zero`() = runBlocking {
        val watts = MutableStateFlow(230f)
        val rpm = MutableStateFlow(90f)
        val speed = MutableStateFlow(20f)
        every { sensorInterface.cadence } returns rpm
        every { sensorInterface.power } returns watts
        every { sensorInterface.resistance } returns flowOf(42f)
        every { sensorInterface.speed } returns speed
        every { sensorInterface.holdReadingsUntilMs } returns 3_000L
        withBikePackets { packets ->
            assertArrayEquals(FitnessMachineData.encode(90f, 230f, 20f, 42f), withTimeout(2_500) { packets.receive() })
            timeProvider.currentTime = 1_500L
            watts.value = 0f
            rpm.value = 0f
            speed.value = 0f
            assertArrayEquals(FitnessMachineData.encode(0f, 0f, 0f, 42f), withTimeout(2_500) { packets.receive() })
        }
    }

    private suspend fun withBikePackets(check: suspend (Channel<ByteArray>) -> Unit) {
        val packets = Channel<ByteArray>(4)
        val service = mockk<BaseBleService>(relaxed = true)
        every { service.onSensorDataUpdated(any(), any(), any(), any(), any()) } answers {
            packets.trySend(FitnessMachineData.encode(arg(0), arg(1), arg(2), arg(3)))
            Unit
        }
        BleServer::class.java.getDeclaredField("modelServices").apply {
            isAccessible = true
            @Suppress("UNCHECKED_CAST")
            (get(bleServer) as MutableList<BaseBleService>).add(service)
        }
        try {
            BleServer::class.java.getDeclaredMethod("startSensorDataUpdates").apply { isAccessible = true; invoke(bleServer) }
            check(packets)
        } finally {
            bleServer.coroutineContext.cancel()
            packets.close()
        }
    }

    @Test
    fun `DirCon retains one publisher when BLE stays off or the adapter is unavailable`() {
        every { bluetoothManager.adapter } returns null
        every { sensorInterface.speed } returns flowOf(0f)
        val control = mockk<com.spop.poverlay.control.BikeControl>(relaxed = true)
        every { sensorInterface.bikeControl } returns control
        val tcp = mockk<com.spop.poverlay.dircon.DirConServer>(relaxed = true)
        every { tcp.status } returns MutableStateFlow(com.spop.poverlay.dircon.DirConStatus.Listening)
        BleServer::class.java.getDeclaredField("dirConDelegate").apply {
            isAccessible = true
            set(bleServer, lazyOf(tcp))
        }
        val job = BleServer::class.java.getDeclaredField("sensorDataJob").apply { isAccessible = true }
        BleServer::class.java.getDeclaredField("modelServices").apply {
            isAccessible = true
            @Suppress("UNCHECKED_CAST")
            (get(bleServer) as MutableList<BaseBleService>).add(mockk(relaxed = true))
        }
        try {
            bleServer.syncTransports(bleEnabled = false, dirConEnabled = true)
            val publisher = job.get(bleServer) as kotlinx.coroutines.Job
            for (ble in listOf(false, true, false)) {
                bleServer.syncTransports(bleEnabled = ble, dirConEnabled = true)
                assertTrue(bleServer.hasActiveTransport)
                assertTrue(publisher === job.get(bleServer) && publisher.isActive)
            }
            verify(exactly = 0) { tcp.stop() }
            verify(atLeast = 1) { tcp.start() }
            verify(exactly = 0) { control.disconnectTransport(any()) }
            bleServer.syncTransports(bleEnabled = false, dirConEnabled = false)
            verify(exactly = 1) { tcp.stop() }
            assertTrue(publisher.isCancelled)
        } finally {
            bleServer.coroutineContext.cancel()
        }
    }

    @Test
    fun `start registers ride lifecycle receiver with Grupetto publish permission`() {
        every { context.packageName } returns "com.spop.poverlay"
        mockkStatic(ContextCompat::class)
        io.mockk.mockkConstructor(android.content.IntentFilter::class)
        every { ContextCompat.checkSelfPermission(context, any()) } returns PackageManager.PERMISSION_GRANTED
        every {
            ContextCompat.registerReceiver(any(), any(), any(), any(), any(), any())
        } returns null
        val adapter = mockk<BluetoothAdapter>(relaxed = true)
        val gattServer = mockk<BluetoothGattServer>(relaxed = true)
        every { bluetoothManager.adapter } returns adapter
        every { adapter.state } returns BluetoothAdapter.STATE_ON
        every { adapter.name } returns "Grupetto"
        every { adapter.bluetoothLeAdvertiser } returns mockk(relaxed = true)
        every { bluetoothManager.openGattServer(context, any()) } returns gattServer
        every { gattServer.addService(any()) } returns false

        try {
            bleServer.start()

            verify(exactly = 1) {
                ContextCompat.registerReceiver(
                    context,
                    any(),
                    any(),
                    "com.spop.poverlay.permission.PUBLISH_RIDE_LIFECYCLE",
                    null,
                    ContextCompat.RECEIVER_EXPORTED
                )
            }
        } finally {
            bleServer.stop()
            bleServer.coroutineContext.cancel()
            io.mockk.unmockkConstructor(android.content.IntentFilter::class)
            unmockkStatic(ContextCompat::class)
            RideLifecycleSnapshotStore.resetForTest()
        }
    }

    @Test
    fun `onServiceAdded refreshes HeartRateInputService lifecycle payload recorded before registration`() {
        RideLifecycleSnapshotStore.resetForTest()
        val gattService = mockk<android.bluetooth.BluetoothGattService>()
        every { gattService.uuid } returns HeartRateInputConstants.ServiceUUID
        val hrInputService = mockk<HeartRateInputService>(relaxed = true)
        every { hrInputService.service } returns gattService
        val nextService = mockk<BaseBleService>(relaxed = true)
        val gattServer = mockk<BluetoothGattServer>(relaxed = true)
        every { gattServer.addService(any()) } returns true
        BleServer::class.java.getDeclaredField("gattServer").apply {
            isAccessible = true
            set(bleServer, gattServer)
        }
        BleServer::class.java.getDeclaredField("currentlyRegisteringService").apply {
            isAccessible = true
            set(bleServer, hrInputService)
        }
        BleServer::class.java.getDeclaredField("servicesToRegister").apply {
            isAccessible = true
            @Suppress("UNCHECKED_CAST")
            (get(bleServer) as java.util.LinkedList<BaseBleService>).add(nextService)
        }

        try {
            // Event arrives while HeartRateInputService is still registering (not yet in registeredServices).
            BleServer::class.java.getDeclaredField("isServerStarted").apply {
                isAccessible = true
                setBoolean(bleServer, true)
            }
            bleServer.handleRideLifecycleEvent(RideLifecycleState.ACTIVE, 777)
            val expected = RideLifecycleSnapshotStore.currentPayload()
            verify(exactly = 0) { hrInputService.publishRideLifecyclePayload(any()) }

            bleServer.onServiceAdded(android.bluetooth.BluetoothGatt.GATT_SUCCESS, gattService)

            verify(exactly = 1) {
                hrInputService.syncRideLifecyclePayload(match { it.contentEquals(expected) })
            }
        } finally {
            bleServer.coroutineContext.cancel()
            RideLifecycleSnapshotStore.resetForTest()
        }
    }

    @Test
    fun `stop invalidates ride lifecycle snapshot and ignores late events while GATT restart preserves active state`() {
        RideLifecycleSnapshotStore.resetForTest()
        BleServer::class.java.getDeclaredField("isServerStarted").apply {
            isAccessible = true
            setBoolean(bleServer, true)
        }
        try {
            bleServer.handleRideLifecycleEvent(RideLifecycleState.ACTIVE, 5150)
            val activeSnapshot = RideLifecycleSnapshotStore.currentPayload()
            assertEquals(RideLifecycleState.ACTIVE.code, activeSnapshot[1])

            // GATT-only restart keeps the lifecycle receiver registered and must preserve state.
            BleServer::class.java.getDeclaredMethod("restartGattAndAdvertising", String::class.java).apply {
                isAccessible = true
                invoke(bleServer, "test restart")
            }
            org.junit.Assert.assertArrayEquals(activeSnapshot, RideLifecycleSnapshotStore.currentPayload())

            // Full stop unregisters the receiver and must invalidate any cached ACTIVE state.
            bleServer.stop()
            val afterStop = RideLifecycleSnapshotStore.currentPayload()
            assertEquals(RideLifecycleState.IDLE.code, afterStop[1])
            assertEquals(0, afterStop[2].toInt() or afterStop[3].toInt() or afterStop[4].toInt() or afterStop[5].toInt())

            // A late broadcast arriving after stop() must not overwrite the invalidated IDLE snapshot.
            bleServer.handleRideLifecycleEvent(RideLifecycleState.ACTIVE, 9999)
            org.junit.Assert.assertArrayEquals(afterStop, RideLifecycleSnapshotStore.currentPayload())

            // Even after a new BLE session starts, a stale event from a previous generation is rejected.
            val staleGeneration = BleServer::class.java.getDeclaredField("rideLifecycleGeneration").apply {
                isAccessible = true
            }.getLong(bleServer) - 1L
            BleServer::class.java.getDeclaredField("isServerStarted").apply {
                isAccessible = true
                setBoolean(bleServer, true)
            }
            bleServer.handleRideLifecycleEvent(
                RideLifecycleState.ACTIVE,
                8888,
                expectedGeneration = staleGeneration
            )
            org.junit.Assert.assertArrayEquals(afterStop, RideLifecycleSnapshotStore.currentPayload())
        } finally {
            bleServer.coroutineContext.cancel()
            RideLifecycleSnapshotStore.resetForTest()
        }
    }

    @Suppress("DEPRECATION")
    @Test
    fun `characteristic read honors nonzero offset and rejects out-of-bounds offset`() {
        val gattServer = mockk<BluetoothGattServer>(relaxed = true)
        BleServer::class.java.getDeclaredField("gattServer").apply {
            isAccessible = true
            set(bleServer, gattServer)
        }
        val device = mockk<android.bluetooth.BluetoothDevice>(relaxed = true)
        val payload = byteArrayOf(0x01, 0x03, 0x78, 0x56, 0x34, 0x12, 0x2A, 0x00)
        val ch = mockk<android.bluetooth.BluetoothGattCharacteristic>(relaxed = true)
        val svc = mockk<android.bluetooth.BluetoothGattService>(relaxed = true)
        every { svc.uuid } returns HeartRateInputConstants.ServiceUUID
        every { ch.uuid } returns HeartRateInputConstants.RideLifecycleUUID
        every { ch.service } returns svc
        every { ch.value } returns payload
        val registeredSvc = mockk<BaseBleService>(relaxed = true)
        every { registeredSvc.service } returns svc
        BleServer::class.java.getDeclaredField("registeredServices").apply {
            isAccessible = true
            @Suppress("UNCHECKED_CAST")
            (get(bleServer) as MutableList<BaseBleService>).add(registeredSvc)
        }

        bleServer.onCharacteristicReadRequest(device, 1, 2, ch)
        bleServer.onCharacteristicReadRequest(device, 2, 9, ch)

        verify(exactly = 1) {
            gattServer.sendResponse(
                device, 1, android.bluetooth.BluetoothGatt.GATT_SUCCESS, 2,
                match { it.contentEquals(byteArrayOf(0x78, 0x56, 0x34, 0x12, 0x2A, 0x00)) }
            )
            gattServer.sendResponse(
                device, 2, android.bluetooth.BluetoothGatt.GATT_INVALID_OFFSET, 9, null
            )
        }
    }

    @Suppress("DEPRECATION")
    @Test
    fun `ride lifecycle CCCD validates write mode and returns per-device subscription state`() {
        io.mockk.mockkConstructor(
            android.bluetooth.BluetoothGattCharacteristic::class,
            android.bluetooth.BluetoothGattDescriptor::class,
            android.bluetooth.BluetoothGattService::class
        )
        every { anyConstructed<android.bluetooth.BluetoothGattCharacteristic>().addDescriptor(any()) } returns true
        every { anyConstructed<android.bluetooth.BluetoothGattCharacteristic>().setValue(any<ByteArray>()) } returns true
        every { anyConstructed<android.bluetooth.BluetoothGattDescriptor>().setValue(any<ByteArray>()) } returns true
        every { anyConstructed<android.bluetooth.BluetoothGattService>().addCharacteristic(any()) } returns true

        val gattServer = mockk<BluetoothGattServer>(relaxed = true)
        BleServer::class.java.getDeclaredField("gattServer").apply {
            isAccessible = true
            set(bleServer, gattServer)
        }
        val watchA = mockk<android.bluetooth.BluetoothDevice>(relaxed = true)
        val watchB = mockk<android.bluetooth.BluetoothDevice>(relaxed = true)
        every { watchA.address } returns "AA:AA:AA:AA:AA:01"
        every { watchB.address } returns "BB:BB:BB:BB:BB:02"

        val lifecycleChar = mockk<android.bluetooth.BluetoothGattCharacteristic>(relaxed = true)
        val svc = mockk<android.bluetooth.BluetoothGattService>(relaxed = true)
        every { svc.uuid } returns HeartRateInputConstants.ServiceUUID
        every { lifecycleChar.uuid } returns HeartRateInputConstants.RideLifecycleUUID
        every { lifecycleChar.service } returns svc
        every { lifecycleChar.properties } returns (
            android.bluetooth.BluetoothGattCharacteristic.PROPERTY_READ or
                android.bluetooth.BluetoothGattCharacteristic.PROPERTY_NOTIFY
            )
        val cccd = mockk<android.bluetooth.BluetoothGattDescriptor>(relaxed = true)
        every { cccd.uuid } returns HeartRateInputConstants.ClientCharacteristicConfigUUID
        every { cccd.characteristic } returns lifecycleChar

        try {
            val hrInput = HeartRateInputService(bleServer)
            every { hrInput.service.uuid } returns HeartRateInputConstants.ServiceUUID
            BleServer::class.java.getDeclaredField("registeredServices").apply {
                isAccessible = true
                @Suppress("UNCHECKED_CAST")
                (get(bleServer) as MutableList<BaseBleService>).add(hrInput)
            }

            // Invalid writes (indication on notify-only, prepared write, nonzero offset, malformed length)
            // must be rejected before mutating subscriptions.
            bleServer.onDescriptorWriteRequest(
                watchA, 10, cccd, preparedWrite = false, responseNeeded = true, offset = 0,
                value = byteArrayOf(0x02, 0x00)
            )
            bleServer.onDescriptorWriteRequest(
                watchA, 11, cccd, preparedWrite = true, responseNeeded = true, offset = 0,
                value = byteArrayOf(0x01, 0x00)
            )
            bleServer.onDescriptorWriteRequest(
                watchA, 12, cccd, preparedWrite = false, responseNeeded = true, offset = 1,
                value = byteArrayOf(0x01, 0x00)
            )
            bleServer.onDescriptorWriteRequest(
                watchA, 13, cccd, preparedWrite = false, responseNeeded = true, offset = 0,
                value = byteArrayOf(0x01)
            )
            verify(exactly = 1) {
                gattServer.sendResponse(watchA, 10, android.bluetooth.BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED, 0, null)
                gattServer.sendResponse(watchA, 11, android.bluetooth.BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED, 0, null)
                gattServer.sendResponse(watchA, 12, android.bluetooth.BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED, 1, null)
                gattServer.sendResponse(watchA, 13, android.bluetooth.BluetoothGatt.GATT_INVALID_ATTRIBUTE_LENGTH, 0, null)
            }
            org.junit.Assert.assertFalse(bleServer.isClientSubscribed(watchA, HeartRateInputConstants.RideLifecycleUUID))

            // Valid notify subscription for Watch A succeeds without mutating shared descriptor.value.
            bleServer.onDescriptorWriteRequest(
                watchA, 1, cccd, preparedWrite = false, responseNeeded = true, offset = 0,
                value = byteArrayOf(0x01, 0x00)
            )
            verify(exactly = 0) { cccd.setValue(any()) }

            // Watch A reads ENABLED, Watch B reads DISABLED.
            bleServer.onDescriptorReadRequest(watchA, 2, 0, cccd)
            bleServer.onDescriptorReadRequest(watchB, 3, 0, cccd)
            verify(exactly = 1) {
                gattServer.sendResponse(
                    watchA, 2, android.bluetooth.BluetoothGatt.GATT_SUCCESS, 0,
                    match { it.contentEquals(byteArrayOf(0x01, 0x00)) }
                )
            }
            verify(exactly = 1) {
                gattServer.sendResponse(
                    watchB, 3, android.bluetooth.BluetoothGatt.GATT_SUCCESS, 0,
                    match { it.contentEquals(byteArrayOf(0x00, 0x00)) }
                )
            }

            // After Watch A disconnects, a subsequent read sees DISABLED.
            bleServer.onConnectionStateChange(
                watchA, android.bluetooth.BluetoothGatt.GATT_SUCCESS, android.bluetooth.BluetoothProfile.STATE_DISCONNECTED
            )
            bleServer.onDescriptorReadRequest(watchA, 4, 0, cccd)
            verify(exactly = 1) {
                gattServer.sendResponse(
                    watchA, 4, android.bluetooth.BluetoothGatt.GATT_SUCCESS, 0,
                    match { it.contentEquals(byteArrayOf(0x00, 0x00)) }
                )
            }

            // Indication-capable characteristics (e.g. FTMS Control Point) still allow 0x0002.
            val indicateChar = mockk<android.bluetooth.BluetoothGattCharacteristic>(relaxed = true)
            every { indicateChar.uuid } returns FitnessMachineConstants.ControlPointUUID
            every { indicateChar.properties } returns (
                android.bluetooth.BluetoothGattCharacteristic.PROPERTY_WRITE or
                    android.bluetooth.BluetoothGattCharacteristic.PROPERTY_INDICATE
                )
            val indicateCccd = mockk<android.bluetooth.BluetoothGattDescriptor>(relaxed = true)
            every { indicateCccd.uuid } returns HeartRateInputConstants.ClientCharacteristicConfigUUID
            every { indicateCccd.characteristic } returns indicateChar
            bleServer.onDescriptorWriteRequest(
                watchB, 20, indicateCccd, preparedWrite = false, responseNeeded = false, offset = 0,
                value = byteArrayOf(0x02, 0x00)
            )
            org.junit.Assert.assertTrue(bleServer.isClientSubscribed(watchB, FitnessMachineConstants.ControlPointUUID))
        } finally {
            bleServer.coroutineContext.cancel()
            io.mockk.unmockkConstructor(
                android.bluetooth.BluetoothGattCharacteristic::class,
                android.bluetooth.BluetoothGattDescriptor::class,
                android.bluetooth.BluetoothGattService::class
            )
        }
    }

    @Suppress("DEPRECATION")
    @Test
    fun `dirConBridge hides HeartRateInputService characteristics from reads and writes`() {
        val lifecycleChar = mockk<android.bluetooth.BluetoothGattCharacteristic>(relaxed = true)
        every { lifecycleChar.uuid } returns HeartRateInputConstants.RideLifecycleUUID
        every { lifecycleChar.value } returns byteArrayOf(0x01, 0x01, 0x01, 0x00, 0x00, 0x00, 0x01, 0x00)
        every { lifecycleChar.properties } returns (
            android.bluetooth.BluetoothGattCharacteristic.PROPERTY_READ or
                android.bluetooth.BluetoothGattCharacteristic.PROPERTY_WRITE
            )
        val hiddenSvc = mockk<BaseBleService>(relaxed = true)
        every { hiddenSvc.service.uuid } returns HeartRateInputConstants.ServiceUUID
        every { hiddenSvc.service.characteristics } returns listOf(lifecycleChar)

        val ftmsChar = mockk<android.bluetooth.BluetoothGattCharacteristic>(relaxed = true)
        every { ftmsChar.uuid } returns FitnessMachineConstants.FeatureUUID
        every { ftmsChar.value } returns byteArrayOf(0x02, 0, 0, 0, 12, 32, 0, 0)
        val ftmsSvc = mockk<BaseBleService>(relaxed = true)
        every { ftmsSvc.service.uuid } returns FitnessMachineConstants.ServiceUUID
        every { ftmsSvc.service.characteristics } returns listOf(ftmsChar)

        // Android registered the watch service, but FTMS is still waiting for its callback.
        BleServer::class.java.getDeclaredField("registeredServices").apply {
            isAccessible = true
            @Suppress("UNCHECKED_CAST")
            (get(bleServer) as MutableList<BaseBleService>).add(hiddenSvc)
        }
        BleServer::class.java.getDeclaredField("modelServices").apply {
            isAccessible = true
            @Suppress("UNCHECKED_CAST")
            (get(bleServer) as MutableList<BaseBleService>).add(ftmsSvc)
        }

        val bridge = BleServer::class.java.getDeclaredField("dirConBridge").apply {
            isAccessible = true
        }.get(bleServer) as com.spop.poverlay.dircon.DirConGattBridge

        assertEquals(listOf(FitnessMachineConstants.ServiceUUID), bridge.services().map { it.uuid })
        org.junit.Assert.assertNull(bridge.readCharacteristic(HeartRateInputConstants.RideLifecycleUUID))
        org.junit.Assert.assertFalse(bridge.writeCharacteristic(HeartRateInputConstants.RideLifecycleUUID, byteArrayOf(1)))
        assertArrayEquals(byteArrayOf(0x02, 0, 0, 0, 0, 0, 0, 0), bridge.readCharacteristic(FitnessMachineConstants.FeatureUUID))
        every { sensorInterface.supportsTrainerTargets } returns true
        assertArrayEquals(byteArrayOf(0x02, 0, 0, 0, 12, 32, 0, 0), bridge.readCharacteristic(FitnessMachineConstants.FeatureUUID))
    }

    @Suppress("DEPRECATION")
    @Test
    fun `bonded watch retains lifecycle CCCD across reconnect and counts as connected client`() {
        io.mockk.mockkConstructor(
            android.bluetooth.BluetoothGattCharacteristic::class,
            android.bluetooth.BluetoothGattDescriptor::class,
            android.bluetooth.BluetoothGattService::class
        )
        every { anyConstructed<android.bluetooth.BluetoothGattCharacteristic>().addDescriptor(any()) } returns true
        every { anyConstructed<android.bluetooth.BluetoothGattCharacteristic>().setValue(any<ByteArray>()) } returns true
        every { anyConstructed<android.bluetooth.BluetoothGattDescriptor>().setValue(any<ByteArray>()) } returns true
        every { anyConstructed<android.bluetooth.BluetoothGattService>().addCharacteristic(any()) } returns true

        val gattServer = mockk<BluetoothGattServer>(relaxed = true)
        BleServer::class.java.getDeclaredField("gattServer").apply {
            isAccessible = true
            set(bleServer, gattServer)
        }
        val bondedWatch = mockk<android.bluetooth.BluetoothDevice>(relaxed = true)
        every { bondedWatch.address } returns "CC:CC:CC:CC:CC:03"
        every { bondedWatch.bondState } returns android.bluetooth.BluetoothDevice.BOND_BONDED
        val unbondedWatch = mockk<android.bluetooth.BluetoothDevice>(relaxed = true)
        every { unbondedWatch.address } returns "DD:DD:DD:DD:DD:04"
        every { unbondedWatch.bondState } returns android.bluetooth.BluetoothDevice.BOND_NONE

        val lifecycleChar = mockk<android.bluetooth.BluetoothGattCharacteristic>(relaxed = true)
        val svc = mockk<android.bluetooth.BluetoothGattService>(relaxed = true)
        every { svc.uuid } returns HeartRateInputConstants.ServiceUUID
        every { lifecycleChar.uuid } returns HeartRateInputConstants.RideLifecycleUUID
        every { lifecycleChar.service } returns svc
        every { lifecycleChar.properties } returns (
            android.bluetooth.BluetoothGattCharacteristic.PROPERTY_READ or
                android.bluetooth.BluetoothGattCharacteristic.PROPERTY_NOTIFY
            )
        val cccd = mockk<android.bluetooth.BluetoothGattDescriptor>(relaxed = true)
        every { cccd.uuid } returns HeartRateInputConstants.ClientCharacteristicConfigUUID
        every { cccd.characteristic } returns lifecycleChar

        try {
            val hrInput = HeartRateInputService(bleServer)
            every { hrInput.service.uuid } returns HeartRateInputConstants.ServiceUUID
            BleServer::class.java.getDeclaredField("registeredServices").apply {
                isAccessible = true
                @Suppress("UNCHECKED_CAST")
                (get(bleServer) as MutableList<BaseBleService>).add(hrInput)
            }

            // Both watches subscribe to 7A4C0003 only (no FTMS telemetry).
            bleServer.onDescriptorWriteRequest(
                bondedWatch, 1, cccd, preparedWrite = false, responseNeeded = true, offset = 0,
                value = byteArrayOf(0x01, 0x00)
            )
            bleServer.onDescriptorWriteRequest(
                unbondedWatch, 2, cccd, preparedWrite = false, responseNeeded = true, offset = 0,
                value = byteArrayOf(0x01, 0x00)
            )
            @Suppress("UNCHECKED_CAST")
            val bleCountFlow = BleServer::class.java.getDeclaredField("mutableBleClientCount").apply {
                isAccessible = true
            }.get(bleServer) as MutableStateFlow<Int>
            assertEquals(2, bleCountFlow.value)

            // Both disconnect, then reconnect without rewriting CCCD.
            bleServer.onConnectionStateChange(
                bondedWatch, android.bluetooth.BluetoothGatt.GATT_SUCCESS, android.bluetooth.BluetoothProfile.STATE_DISCONNECTED
            )
            bleServer.onConnectionStateChange(
                unbondedWatch, android.bluetooth.BluetoothGatt.GATT_SUCCESS, android.bluetooth.BluetoothProfile.STATE_DISCONNECTED
            )
            assertEquals(0, bleCountFlow.value)

            bleServer.onConnectionStateChange(
                bondedWatch, android.bluetooth.BluetoothGatt.GATT_SUCCESS, android.bluetooth.BluetoothProfile.STATE_CONNECTED
            )
            bleServer.onConnectionStateChange(
                unbondedWatch, android.bluetooth.BluetoothGatt.GATT_SUCCESS, android.bluetooth.BluetoothProfile.STATE_CONNECTED
            )

            // Bonded watch is restored (ENABLED + counted); unbonded watch stays DISABLED.
            assertEquals(1, bleCountFlow.value)
            bleServer.onDescriptorReadRequest(bondedWatch, 3, 0, cccd)
            bleServer.onDescriptorReadRequest(unbondedWatch, 4, 0, cccd)
            verify(exactly = 1) {
                gattServer.sendResponse(
                    bondedWatch, 3, android.bluetooth.BluetoothGatt.GATT_SUCCESS, 0,
                    match { it.contentEquals(byteArrayOf(0x01, 0x00)) }
                )
                gattServer.sendResponse(
                    unbondedWatch, 4, android.bluetooth.BluetoothGatt.GATT_SUCCESS, 0,
                    match { it.contentEquals(byteArrayOf(0x00, 0x00)) }
                )
            }

            // Full BLE stop() must preserve bonded watch subscription across restart.
            bleServer.stop()
            BleServer::class.java.getDeclaredField("gattServer").apply {
                isAccessible = true
                set(bleServer, gattServer)
            }
            BleServer::class.java.getDeclaredField("registeredServices").apply {
                isAccessible = true
                @Suppress("UNCHECKED_CAST")
                (get(bleServer) as MutableList<BaseBleService>).add(hrInput)
            }
            bleServer.onConnectionStateChange(
                bondedWatch, android.bluetooth.BluetoothGatt.GATT_SUCCESS, android.bluetooth.BluetoothProfile.STATE_CONNECTED
            )
            bleServer.onDescriptorReadRequest(bondedWatch, 5, 0, cccd)
            verify(exactly = 1) {
                gattServer.sendResponse(
                    bondedWatch, 5, android.bluetooth.BluetoothGatt.GATT_SUCCESS, 0,
                    match { it.contentEquals(byteArrayOf(0x01, 0x00)) }
                )
            }
        } finally {
            bleServer.coroutineContext.cancel()
            io.mockk.unmockkConstructor(
                android.bluetooth.BluetoothGattCharacteristic::class,
                android.bluetooth.BluetoothGattDescriptor::class,
                android.bluetooth.BluetoothGattService::class
            )
        }
    }

    @Test
    fun `malformed ride lifecycle broadcast extras are ignored without throwing`() {
        val receiver = BleServer::class.java.getDeclaredField("rideLifecycleReceiver").apply {
            isAccessible = true
        }.get(bleServer) as android.content.BroadcastReceiver
        val badIntent = mockk<android.content.Intent>()
        every { badIntent.action } returns HeartRateInputConstants.ACTION_RIDE_LIFECYCLE
        every { badIntent.getStringExtra(HeartRateInputConstants.EXTRA_STATE) } throws
            android.os.BadParcelableException("Unknown class")

        // Must not crash on the main thread.
        receiver.onReceive(context, badIntent)
    }

    private fun createNotifyCccdMock(
        serviceUuid: UUID = HeartRateInputConstants.ServiceUUID,
        characteristicUuid: UUID = HeartRateInputConstants.RideLifecycleUUID
    ): android.bluetooth.BluetoothGattDescriptor {
        val characteristic = mockk<android.bluetooth.BluetoothGattCharacteristic>(relaxed = true)
        val svc = mockk<BluetoothGattService>(relaxed = true)
        every { svc.uuid } returns serviceUuid
        every { characteristic.uuid } returns characteristicUuid
        every { characteristic.service } returns svc
        every { characteristic.properties } returns (
            android.bluetooth.BluetoothGattCharacteristic.PROPERTY_READ or
                android.bluetooth.BluetoothGattCharacteristic.PROPERTY_NOTIFY
            )
        val cccd = mockk<android.bluetooth.BluetoothGattDescriptor>(relaxed = true)
        every { cccd.uuid } returns HeartRateInputConstants.ClientCharacteristicConfigUUID
        every { cccd.characteristic } returns characteristic
        return cccd
    }

    private fun createBondedWatchMock(address: String): android.bluetooth.BluetoothDevice {
        val device = mockk<android.bluetooth.BluetoothDevice>(relaxed = true)
        every { device.address } returns address
        every { device.bondState } returns android.bluetooth.BluetoothDevice.BOND_BONDED
        return device
    }

    private fun attachGattServerMock(): BluetoothGattServer {
        val gattServer = mockk<BluetoothGattServer>(relaxed = true)
        BleServer::class.java.getDeclaredField("gattServer").apply {
            isAccessible = true
            set(bleServer, gattServer)
        }
        return gattServer
    }

    private fun triggerBondedSync() {
        BleServer::class.java.getDeclaredMethod("scheduleBondedSubscriptionsSync").apply {
            isAccessible = true
            invoke(bleServer)
        }
    }

    private fun installControlledSharedPrefs(
        initialSaved: Set<String>,
        onLoad: () -> Unit = {},
        onSaveStart: (writeIndex: Int, snapshot: Set<String>) -> Unit = { _, _ -> },
        onSaveComplete: (writeIndex: Int, snapshot: Set<String>) -> Unit = { _, _ -> }
    ): Pair<java.util.concurrent.CopyOnWriteArrayList<Set<String>>, AtomicInteger> {
        val stored = java.util.concurrent.atomic.AtomicReference(initialSaved.toSet())
        val writes = java.util.concurrent.CopyOnWriteArrayList<Set<String>>()
        val inFlightWrites = AtomicInteger(0)
        val maxConcurrentWrites = AtomicInteger(0)
        val writeCounter = AtomicInteger(0)

        val prefs = mockk<android.content.SharedPreferences>()
        every { prefs.getStringSet(any(), any()) } answers {
            onLoad()
            stored.get().toSet()
        }
        every { prefs.edit() } answers {
            var pending: Set<String>? = null
            val editor = mockk<android.content.SharedPreferences.Editor>(relaxed = true)
            every { editor.putStringSet(any(), any()) } answers {
                @Suppress("UNCHECKED_CAST")
                pending = (arg<Set<String>?>(1) ?: emptySet()).toSet()
                editor
            }
            every { editor.apply() } answers {
                val active = inFlightWrites.incrementAndGet()
                maxConcurrentWrites.accumulateAndGet(active, ::maxOf)
                val idx = writeCounter.incrementAndGet()
                val snapshot = pending ?: emptySet()
                try {
                    onSaveStart(idx, snapshot)
                    stored.set(snapshot)
                    writes.add(snapshot)
                } finally {
                    inFlightWrites.decrementAndGet()
                }
                onSaveComplete(idx, snapshot)
            }
            editor
        }
        every { context.getSharedPreferences(any(), any()) } returns prefs
        return writes to maxConcurrentWrites
    }

    @Test
    fun `bonded lifecycle subscriber saves are serialized when toggled rapidly`() {
        val firstWriteEntered = CountDownLatch(1)
        val releaseFirstWrite = CountDownLatch(1)
        val secondWriteFinished = CountDownLatch(1)
        val (writes, maxConcurrentWrites) = installControlledSharedPrefs(
            initialSaved = emptySet(),
            onSaveStart = { writeIndex, _ ->
                if (writeIndex == 1) {
                    firstWriteEntered.countDown()
                    org.junit.Assert.assertTrue(
                        "Timed out waiting to release first write",
                        releaseFirstWrite.await(5, java.util.concurrent.TimeUnit.SECONDS)
                    )
                }
            },
            onSaveComplete = { writeIndex, _ ->
                if (writeIndex == 2) {
                    secondWriteFinished.countDown()
                }
            }
        )

        attachGattServerMock()
        val bondedWatch = createBondedWatchMock("EE:EE:EE:EE:EE:01")
        val cccd = createNotifyCccdMock()

        try {
            // Enable first, wait until the first SharedPreferences save is mid-flight on IO.
            bleServer.onDescriptorWriteRequest(
                bondedWatch, 1, cccd, preparedWrite = false, responseNeeded = true, offset = 0,
                value = byteArrayOf(0x01, 0x00)
            )
            org.junit.Assert.assertTrue(
                "First write never started",
                firstWriteEntered.await(5, java.util.concurrent.TimeUnit.SECONDS)
            )

            // Disable while the first save is still in flight; the second save must wait for it.
            bleServer.onDescriptorWriteRequest(
                bondedWatch, 2, cccd, preparedWrite = false, responseNeeded = true, offset = 0,
                value = byteArrayOf(0x00, 0x00)
            )
            releaseFirstWrite.countDown()
            org.junit.Assert.assertTrue(
                "Second write never finished",
                secondWriteFinished.await(5, java.util.concurrent.TimeUnit.SECONDS)
            )

            assertEquals(1, maxConcurrentWrites.get())
            assertEquals(listOf(setOf("EE:EE:EE:EE:EE:01"), emptySet()), writes.toList())
        } finally {
            releaseFirstWrite.countDown()
            bleServer.coroutineContext.cancel()
        }
    }

    @Test
    fun `late load restores enabled measurements and respects early per-characteristic disables`() {
        val address = "EE:EE:EE:EE:EE:02"
        val power = "$address|${CyclingPowerConstants.MeasurementUUID}"
        val cadence = "$address|${CyclingSpeedAndCadenceConstants.MeasurementUUID}"
        val loadEntered = CountDownLatch(1)
        val releaseLoad = CountDownLatch(1)
        val writeFinished = CountDownLatch(1)
        val (writes, _) = installControlledSharedPrefs(
            initialSaved = setOf(address, power, cadence),
            onLoad = {
                loadEntered.countDown()
                org.junit.Assert.assertTrue(
                    "Timed out waiting to release load",
                    releaseLoad.await(5, java.util.concurrent.TimeUnit.SECONDS)
                )
            },
            onSaveComplete = { _, _ -> writeFinished.countDown() }
        )

        attachGattServerMock()
        val bondedWatch = createBondedWatchMock(address)
        val cccd = createNotifyCccdMock()
        val cadenceCccd = createNotifyCccdMock(
            CyclingSpeedAndCadenceConstants.ServiceUUID, CyclingSpeedAndCadenceConstants.MeasurementUUID
        )

        try {
            triggerBondedSync()
            org.junit.Assert.assertTrue(
                "Initial load never started",
                loadEntered.await(5, java.util.concurrent.TimeUnit.SECONDS)
            )

            bleServer.onConnectionStateChange(bondedWatch, 0, BluetoothProfile.STATE_CONNECTED)
            assertEquals(0, bleServer.transportStatus.value.clientCount)
            bleServer.onDescriptorWriteRequest(
                bondedWatch, 1, cccd, preparedWrite = false, responseNeeded = true, offset = 0,
                value = byteArrayOf(0x00, 0x00)
            )
            bleServer.onDescriptorWriteRequest(bondedWatch, 2, cadenceCccd, false, false, 0, byteArrayOf(0, 0))
            releaseLoad.countDown()

            org.junit.Assert.assertTrue(
                "Reconciled removal was never persisted",
                writeFinished.await(5, java.util.concurrent.TimeUnit.SECONDS)
            )
            assertEquals(listOf(setOf(power)), writes.toList())
            assertEquals(1, bleServer.transportStatus.value.clientCount)
            assertTrue(bleServer.isClientSubscribed(bondedWatch, CyclingPowerConstants.MeasurementUUID))
            assertFalse(bleServer.isClientSubscribed(bondedWatch, CyclingSpeedAndCadenceConstants.MeasurementUUID))
            assertFalse(bleServer.isClientSubscribed(bondedWatch, HeartRateInputConstants.RideLifecycleUUID))
        } finally {
            releaseLoad.countDown()
            bleServer.coroutineContext.cancel()
        }
    }

    @Suppress("DEPRECATION")
    private fun changeBond(device: BluetoothDevice, state: Int) {
        val receiver = BleServer::class.java.getDeclaredField("bondStateReceiver").apply {
            isAccessible = true
        }.get(bleServer) as android.content.BroadcastReceiver
        val intent = mockk<android.content.Intent>()
        val previous = device.bondState
        every { device.bondState } returns state
        every { intent.action } returns BluetoothDevice.ACTION_BOND_STATE_CHANGED
        every { intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, any()) } returns state
        every { intent.getIntExtra(BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE, any()) } returns previous
        every { intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE) } returns device
        receiver.onReceive(context, intent)
    }

    @Suppress("DEPRECATION")
    @Test
    fun `pairing remembers an active power subscription and reads it only for that watch`() {
        val gatt = attachGattServerMock()
        val watch = createBondedWatchMock("EE:EE:EE:EE:EE:07")
        every { watch.bondState } returns BluetoothDevice.BOND_BONDING
        val other = createBondedWatchMock("EE:EE:EE:EE:EE:08")
        val cccd = createNotifyCccdMock(CyclingPowerConstants.ServiceUUID, CyclingPowerConstants.MeasurementUUID)
        val power = object : BaseBleService(bleServer) {
            override val service = cccd.characteristic.service
            override fun onSensorDataUpdated(
                cadence: Float, power: Float, speed: Float, resistance: Float, incline: Float
            ) = Unit
        }
        @Suppress("UNCHECKED_CAST")
        val services = BleServer::class.java.getDeclaredField("registeredServices").apply {
            isAccessible = true
        }.get(bleServer) as MutableList<BaseBleService>
        services.add(power)
        try {
            bleServer.onConnectionStateChange(watch, 0, BluetoothProfile.STATE_CONNECTED)
            bleServer.onDescriptorWriteRequest(watch, 1, cccd, false, true, 0, byteArrayOf(1, 0))
            verify(exactly = 0) { cccd.setValue(any()) }
            changeBond(watch, BluetoothDevice.BOND_BONDED)
            bleServer.onConnectionStateChange(watch, 0, BluetoothProfile.STATE_DISCONNECTED)
            bleServer.onConnectionStateChange(watch, 0, BluetoothProfile.STATE_CONNECTED)
            bleServer.onConnectionStateChange(other, 0, BluetoothProfile.STATE_CONNECTED)
            bleServer.onDescriptorReadRequest(watch, 2, 0, cccd)
            bleServer.onDescriptorReadRequest(other, 3, 0, cccd)
            verify {
                gatt.sendResponse(watch, 2, BluetoothGatt.GATT_SUCCESS, 0, byteArrayOf(1, 0))
                gatt.sendResponse(other, 3, BluetoothGatt.GATT_SUCCESS, 0, byteArrayOf(0, 0))
            }
            assertEquals(1, bleServer.transportStatus.value.clientCount)
            changeBond(watch, BluetoothDevice.BOND_NONE)
            assertEquals(0, bleServer.transportStatus.value.clientCount)
            // Re-pairing before the old link closes must not revive the forgotten subscription.
            changeBond(watch, BluetoothDevice.BOND_BONDED)
            bleServer.onConnectionStateChange(watch, 0, BluetoothProfile.STATE_DISCONNECTED)
            bleServer.onConnectionStateChange(watch, 0, BluetoothProfile.STATE_CONNECTED)
            assertEquals(0, bleServer.transportStatus.value.clientCount)
        } finally {
            bleServer.coroutineContext.cancel()
        }
    }

    @Test
    fun `early unbond before initial load persists reconciled removal`() {
        val address = "EE:EE:EE:EE:EE:03"
        val loadEntered = CountDownLatch(1)
        val releaseLoad = CountDownLatch(1)
        val writeFinished = CountDownLatch(1)
        val (writes, _) = installControlledSharedPrefs(
            initialSaved = setOf(
                address,
                "$address|${CyclingPowerConstants.MeasurementUUID}",
                "$address|${CyclingSpeedAndCadenceConstants.MeasurementUUID}",
                "$address|${FitnessMachineConstants.IndoorBikeDataUUID}"
            ),
            onLoad = {
                loadEntered.countDown()
                org.junit.Assert.assertTrue(
                    "Timed out waiting to release load",
                    releaseLoad.await(5, java.util.concurrent.TimeUnit.SECONDS)
                )
            },
            onSaveComplete = { _, _ -> writeFinished.countDown() }
        )

        val bondedWatch = createBondedWatchMock(address)

        try {
            triggerBondedSync()
            org.junit.Assert.assertTrue(
                "Initial load never started",
                loadEntered.await(5, java.util.concurrent.TimeUnit.SECONDS)
            )

            changeBond(bondedWatch, BluetoothDevice.BOND_NONE)
            releaseLoad.countDown()

            org.junit.Assert.assertTrue(
                "Reconciled unbond removal was never persisted",
                writeFinished.await(5, java.util.concurrent.TimeUnit.SECONDS)
            )
            assertEquals(listOf(emptySet<String>()), writes.toList())
        } finally {
            releaseLoad.countDown()
            bleServer.coroutineContext.cancel()
        }
    }

    @Test
    fun `early bonded lifecycle subscribe before initial load merges with saved subscribers`() {
        val loadEntered = CountDownLatch(1)
        val releaseLoad = CountDownLatch(1)
        val writeFinished = CountDownLatch(1)
        val (writes, _) = installControlledSharedPrefs(
            initialSaved = setOf("EE:EE:EE:EE:EE:04"),
            onLoad = {
                loadEntered.countDown()
                org.junit.Assert.assertTrue(
                    "Timed out waiting to release load",
                    releaseLoad.await(5, java.util.concurrent.TimeUnit.SECONDS)
                )
            },
            onSaveComplete = { _, _ -> writeFinished.countDown() }
        )

        attachGattServerMock()
        val secondWatch = createBondedWatchMock("EE:EE:EE:EE:EE:05")
        val cccd = createNotifyCccdMock()

        try {
            triggerBondedSync()
            org.junit.Assert.assertTrue(
                "Initial load never started",
                loadEntered.await(5, java.util.concurrent.TimeUnit.SECONDS)
            )

            // Subscribe a second bonded watch while initial load is still in flight.
            bleServer.onDescriptorWriteRequest(
                secondWatch, 1, cccd, preparedWrite = false, responseNeeded = true, offset = 0,
                value = byteArrayOf(0x01, 0x00)
            )
            // Must not overwrite saved subscribers before load completes.
            assertEquals(emptyList<Set<String>>(), writes.toList())

            releaseLoad.countDown()
            org.junit.Assert.assertTrue(
                "Merged subscriber set was never persisted",
                writeFinished.await(5, java.util.concurrent.TimeUnit.SECONDS)
            )
            assertEquals(
                listOf(setOf("EE:EE:EE:EE:EE:04", "EE:EE:EE:EE:EE:05")),
                writes.toList()
            )
        } finally {
            releaseLoad.countDown()
            bleServer.coroutineContext.cancel()
        }
    }

    @Test
    fun `cancelling child jobs while bonded save is in flight keeps single writer and persists latest state`() {
        val firstWriteEntered = CountDownLatch(1)
        val releaseFirstWrite = CountDownLatch(1)
        val secondWriteFinished = CountDownLatch(1)
        val (writes, maxConcurrentWrites) = installControlledSharedPrefs(
            initialSaved = emptySet(),
            onSaveStart = { writeIndex, _ ->
                if (writeIndex == 1) {
                    firstWriteEntered.countDown()
                    org.junit.Assert.assertTrue(
                        "Timed out waiting to release first write",
                        releaseFirstWrite.await(5, java.util.concurrent.TimeUnit.SECONDS)
                    )
                }
            },
            onSaveComplete = { writeIndex, _ ->
                if (writeIndex == 2) {
                    secondWriteFinished.countDown()
                }
            }
        )

        attachGattServerMock()
        val bondedWatch = createBondedWatchMock("EE:EE:EE:EE:EE:06")
        val cccd = createNotifyCccdMock()

        try {
            bleServer.onDescriptorWriteRequest(
                bondedWatch, 1, cccd, preparedWrite = false, responseNeeded = true, offset = 0,
                value = byteArrayOf(0x01, 0x00)
            )
            org.junit.Assert.assertTrue(
                "First write never started",
                firstWriteEntered.await(5, java.util.concurrent.TimeUnit.SECONDS)
            )

            // Cancel child jobs while the first save is still in flight, then mutate.
            bleServer.coroutineContext.cancelChildren()
            bleServer.onDescriptorWriteRequest(
                bondedWatch, 2, cccd, preparedWrite = false, responseNeeded = true, offset = 0,
                value = byteArrayOf(0x00, 0x00)
            )
            releaseFirstWrite.countDown()

            org.junit.Assert.assertTrue(
                "Second write never finished after child cancellation",
                secondWriteFinished.await(5, java.util.concurrent.TimeUnit.SECONDS)
            )
            assertEquals(1, maxConcurrentWrites.get())
            assertEquals(listOf(setOf("EE:EE:EE:EE:EE:06"), emptySet()), writes.toList())
        } finally {
            releaseFirstWrite.countDown()
            bleServer.coroutineContext.cancel()
        }
    }
}

class FakeTimeProvider : TimeProvider {
    var currentTime: Long = 0
    override fun elapsedRealtime(): Long = currentTime
}
