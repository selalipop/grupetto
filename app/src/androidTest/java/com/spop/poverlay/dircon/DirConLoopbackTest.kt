package com.spop.poverlay.dircon

import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.ContextWrapper
import androidx.test.platform.app.InstrumentationRegistry
import com.spop.poverlay.ble.BleServer
import com.spop.poverlay.control.BikeControl
import com.spop.poverlay.control.BikeSample
import com.spop.poverlay.control.ControlMode
import com.spop.poverlay.control.supportsBikeControl
import com.spop.poverlay.sensor.heartrate.HeartRateManager
import com.spop.poverlay.sensor.interfaces.DeviceType
import com.spop.poverlay.sensor.interfaces.SensorInterface
import java.io.DataInputStream
import java.net.Socket
import java.util.UUID
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.afferfree.Machine
import org.junit.Assert.*
import org.junit.Test

/** Same-device client (#121). Real Android GATT values, synthetic readings, no radios or motor. */
class DirConLoopbackTest {
    private class Sensor(override val deviceType: DeviceType, override val bikeControl: BikeControl?) : SensorInterface {
        override val cadence = flowOf(84f)
        override val power = flowOf(220f)
        override val resistance = flowOf(40f)
        override val incline = flowOf(4f)
        // Emit the first complete reading only after the client has subscribed.
        override val speed = MutableSharedFlow<Float>(replay = 1)
    }

    private val testContext = object : ContextWrapper(InstrumentationRegistry.getInstrumentation().targetContext) {
        override fun getApplicationContext(): Context = this
        override fun getSystemService(name: String): Any? =
            if (name == Context.NSD_SERVICE) null else super.getSystemService(name)
        override fun getSharedPreferences(name: String, mode: Int) =
            super.getSharedPreferences("dircon-loopback-test", mode)
        // Simulate a connected strap for the HR watchdog without granting permissions or scanning.
        override fun checkPermission(permission: String, pid: Int, uid: Int): Int =
            if (permission == android.Manifest.permission.BLUETOOTH_CONNECT)
                android.content.pm.PackageManager.PERMISSION_GRANTED
            else super.checkPermission(permission, pid, uid)
    }

    private fun fixture(type: DeviceType, control: BikeControl? = null, test: suspend (BleServer, Sensor) -> Unit) =
        runBlocking<Unit> {
            val sensor = Sensor(type, control)
            val server = BleServer(testContext, testContext.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager, sensor)
            try {
                server.syncTransports(bleEnabled = false, dirConEnabled = true)
                val status = withTimeout(4_000) {
                    server.dirConStatus.first { it == DirConStatus.Listening || it == DirConStatus.Failed }
                }
                assertEquals("The fixture must own port 8081", DirConStatus.Listening, status)
                test(server, sensor)
                withTimeout(4_000) { server.dirConClientCount.first { it == 0 } }
            } finally {
                server.stop()
                server.cancel()
            }
        }

    private fun BleServer.client(test: Client.() -> Unit) {
        assertEquals(DirConStatus.Listening, dirConStatus.value)
        Socket("127.0.0.1", 8081).use { socket ->
            socket.soTimeout = 4_000
            Client(socket).test()
        }
    }

    private inner class Client(socket: Socket) {
        private val input = DataInputStream(socket.getInputStream())
        private val output = socket.getOutputStream()
        private var sequence = 0

        private fun receive(expectedCode: Int = 0): DirConMessage {
            val header = ByteArray(6).also { input.readFully(it) }
            val size = ((header[4].toInt() and 255) shl 8) or (header[5].toInt() and 255)
            val payload = ByteArray(size).also { input.readFully(it) }
            val frame = checkNotNull(DirConCodec.decode(header + payload)).message
            assertEquals(1, frame.version)
            assertEquals(expectedCode, frame.responseCode)
            return frame
        }

        private fun request(id: Int, uuid: UUID? = null, data: ByteArray = byteArrayOf(),
                            notifications: Int = 0): List<DirConMessage> {
            output.write(DirConCodec.encode(DirConMessage(identifier = id, sequenceNumber = ++sequence,
                uuid = uuid, data = data)))
            // Unsolicited notifications and the sequenced TCP acknowledgement share this socket.
            val frames = List(1 + notifications) { receive() }
            val response = frames.single { it.identifier == id }
            assertEquals(sequence, response.sequenceNumber)
            assertEquals(uuid, response.uuid)
            return frames
        }

        fun subscribe(vararg characteristics: UUID) {
            for (uuid in characteristics) request(5, uuid, byteArrayOf(1))
        }

        private fun List<DirConMessage>.valuesByUuid() = associate {
            assertEquals(6, it.identifier)
            checkNotNull(it.uuid) to it.data
        }

        fun notifications(count: Int) = List(count) { receive() }.valuesByUuid()

        fun rejectedWrite(bytes: ByteArray) {
            output.write(DirConCodec.encode(DirConMessage(identifier = 4, sequenceNumber = ++sequence,
                uuid = controlPoint, data = bytes)))
            val response = receive(DirConConstants.ResponseCharacteristicWriteFailed)
            assertEquals(4, response.identifier)
            assertEquals(sequence, response.sequenceNumber)
        }

        fun command(bytes: ByteArray, result: Int = 1, status: ByteArray? = null) {
            val replies = request(4, controlPoint, bytes, if (status == null) 1 else 2)
                .filterNot { it.identifier == 4 }.valuesByUuid()
            assertArrayEquals(byteArrayOf(0x80.toByte(), bytes[0], result.toByte()), replies[controlPoint])
            if (status != null) assertArrayEquals(status, replies[machineStatus])
        }

        fun discover(tread: Boolean, motor: Boolean) {
            val common = setOf(uuid("1826"), uuid("180a"), uuid("180d"))
            val expected = if (tread) common else common + setOf(uuid("1816"), uuid("1818"))
            assertEquals(expected, request(1).single().uuids.toSet())
            assertTrue(request(3, uuid("2a24")).single().data.isNotEmpty())
            assertTrue(request(3, uuid("2a25")).single().data.isNotEmpty())
            val ftms = request(2, uuid("1826")).single()
            val props = ftms.uuids.zip(ftms.properties).toMap()
            assertEquals(4, props.getValue(if (tread) treadmill else indoorBike))
            assertFalse(props.containsKey(if (tread) indoorBike else treadmill))
            assertEquals(motor, machineStatus in props)
            assertEquals(motor, uuid("2ad8") in props)
            if (motor) assertEquals(6, props.getValue(controlPoint)) else assertFalse(controlPoint in props)
            val features = request(3, uuid("2acc")).single().data
            assertArrayEquals(if (motor) byteArrayOf(12, 32, 0, 0) else ByteArray(4), features.copyOfRange(4, 8))
            if (motor) {
                assertArrayEquals(byteArrayOf(25, 0, 0xe8.toByte(), 3, 1, 0), request(3, uuid("2ad8")).single().data)
                assertArrayEquals(byteArrayOf(0, 0, 0xe8.toByte(), 3, 10, 0), request(3, uuid("2ad6")).single().data)
            }
        }
    }

    private fun uuid(id: String) = UUID.fromString("0000$id-0000-1000-8000-00805f9b34fb")
    private val indoorBike = uuid("2ad2")
    private val treadmill = uuid("2acd")
    private val controlPoint = uuid("2ad9")
    private val machineStatus = uuid("2ada")

    @Test fun g700TitanStreamsBikeDataAndAcceptsTerrainUntilDisconnect() {
        val control = BikeControl(supportsBikeControl(true, "titan", "G700", Machine.PLUS), { 1000L }) {
            error("No motor in loopback fixture")
        }
        control.acceptSample(BikeSample(220f, 84f, 40, 1000L))
        fixture(DeviceType.Bike, control) { server, sensor ->
            server.client {
                discover(tread = false, motor = true)
                val power = uuid("2a63")
                val csc = uuid("2a5b")
                subscribe(controlPoint, machineStatus, indoorBike, power, csc)
                command(byteArrayOf(0))
                command(byteArrayOf(7), status = byteArrayOf(4))
                command(byteArrayOf(4, 38, 2), status = byteArrayOf(7, 38, 2))
                assertEquals(55, control.state.value.targetResistance)
                command(byteArrayOf(5, 125, 0), status = byteArrayOf(8, 125, 0))
                assertEquals(125, control.state.value.targetWatts)
                server.client {
                    subscribe(controlPoint)
                    command(byteArrayOf(0), result = 5) // A second session cannot take ownership.
                }
                val terrain = byteArrayOf(0, 0, 0xfa.toByte(), 0, 40, 51) // +2.50% grade
                command(byteArrayOf(0x11) + terrain, status = byteArrayOf(0x12) + terrain)
                assertEquals(ControlMode.Simulation, control.state.value.mode)
                assertEquals("DirCon", control.state.value.externalControl)
                assertEquals(2.5f, control.state.value.targetIncline, .001f)
                sensor.speed.tryEmit(20f)
                val data = notifications(3)
                assertArrayEquals(byteArrayOf(0x64, 0, 0x92.toByte(), 12, 168.toByte(), 0, 40, 0, 220.toByte(), 0),
                    data[indoorBike])
                assertArrayEquals(byteArrayOf(0x30, 0, 220.toByte(), 0), data.getValue(power).copyOfRange(0, 4))
                assertEquals(3, data.getValue(csc)[0].toInt())
            }
            withTimeout(4_000) { control.state.first { it.externalControl == null } }
            assertEquals(ControlMode.Manual, control.state.value.mode)
            server.client {
                subscribe(controlPoint)
                command(byteArrayOf(0))
            }
        }
    }

    @Test fun originalBikeRelaysHeartRateAndRejectsTrainerTargets() = fixture(DeviceType.Bike) { server, sensor ->
        server.client {
            discover(tread = false, motor = false)
            rejectedWrite(byteArrayOf(0))
            rejectedWrite(byteArrayOf(5, 100, 0))
            val heartRate = uuid("2a37")
            subscribe(indoorBike, heartRate)
            HeartRateManager.start(testContext)
            try {
                HeartRateManager.onExternalHeartRate("test", "Fixture", 142)
                sensor.speed.tryEmit(20f)
                val data = notifications(2)
                assertArrayEquals(byteArrayOf(0, 142.toByte()), data[heartRate])
                assertEquals(142.toByte(), data.getValue(indoorBike)[10])
                HeartRateManager.onExternalHeartRateDisconnected("test")
                sensor.speed.tryEmit(21f)
                assertEquals(10, notifications(1).getValue(indoorBike).size)
            } finally {
                HeartRateManager.stop()
            }
        }
    }

    @Test fun treadStreamsSpeedAndInclineWithoutCyclingOrMotorTargets() = fixture(DeviceType.Tread) { server, sensor ->
        server.client {
            discover(tread = true, motor = false)
            subscribe(treadmill)
            rejectedWrite(byteArrayOf(3, 40, 0))
            sensor.speed.tryEmit(6f)
            assertArrayEquals(byteArrayOf(8, 0, 0xc6.toByte(), 3, 40, 0, 23, 0), notifications(1)[treadmill])
        }
    }
}
