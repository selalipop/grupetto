package com.spop.poverlay.ble

import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattService
import com.spop.poverlay.sensor.heartrate.HeartRateManager
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

object HeartRateInputConstants {
    /** Custom primary GATT service for inbound BLE heart-rate writes and ride lifecycle status. */
    val ServiceUUID: UUID = UUID.fromString("7a4c0001-8c3d-4e5b-9f12-3a6b7c8d9e0f")

    /**
     * Writable characteristic accepting either a 1-byte raw uint8 BPM `[bpm]`
     * or a standard Bluetooth SIG Heart Rate Measurement payload (`[flags, bpm]` / `[flags, lo, hi]`).
     */
    val HeartRateWriteUUID: UUID = UUID.fromString("7a4c0002-8c3d-4e5b-9f12-3a6b7c8d9e0f")

    /**
     * Readable + notifiable 8-byte little-endian ride lifecycle characteristic:
     * `[version(u8), state(u8), rideId(u32 LE), sequence(u16 LE)]`.
     */
    val RideLifecycleUUID: UUID = UUID.fromString("7a4c0003-8c3d-4e5b-9f12-3a6b7c8d9e0f")

    val ClientCharacteristicConfigUUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    /** Explicit Android broadcast action sent by companion riding apps (e.g., OpenRide). */
    const val ACTION_RIDE_LIFECYCLE = "com.spop.poverlay.ACTION_RIDE_LIFECYCLE"
    const val PERMISSION_PUBLISH_RIDE_LIFECYCLE_SUFFIX = ".permission.PUBLISH_RIDE_LIFECYCLE"
    const val EXTRA_STATE = "state"
    const val EXTRA_RIDE_ID = "ride_id"

    const val RIDE_LIFECYCLE_PROTOCOL_VERSION: Byte = 0x01

    const val MIN_VALID_BPM = 25
    const val MAX_VALID_BPM = 250
}

enum class RideLifecycleState(val code: Byte) {
    IDLE(0x00),
    ACTIVE(0x01),
    PAUSED(0x02),
    FINISHED(0x03),
    DISCARDED(0x04),
    ;

    companion object {
        fun parse(raw: String?): RideLifecycleState? {
            if (raw.isNullOrBlank()) return null
            return when (raw.trim().uppercase()) {
                "IDLE" -> IDLE
                "ACTIVE", "STARTED", "RESUMED" -> ACTIVE
                "PAUSED" -> PAUSED
                "FINISHED", "STOPPED", "SAVED" -> FINISHED
                "DISCARDED" -> DISCARDED
                else -> null
            }
        }
    }
}

/**
 * Validates the optional `ride_id` broadcast extra.
 * Absent/null defaults to `0`; any non-Int value (e.g., Long or String) returns `null` so
 * malformed broadcasts are discarded rather than silently overwriting the snapshot with ride 0.
 */
internal fun parseRideLifecycleIdExtra(present: Boolean, rawValue: Any?): Int? = when {
    !present || rawValue == null -> 0
    rawValue is Int -> rawValue
    else -> null
}

internal fun encodeRideLifecyclePayload(
    state: RideLifecycleState,
    rideId: Int,
    sequence: Int,
): ByteArray {
    val seq = sequence and 0xFFFF
    return byteArrayOf(
        HeartRateInputConstants.RIDE_LIFECYCLE_PROTOCOL_VERSION,
        state.code,
        (rideId and 0xFF).toByte(),
        ((rideId ushr 8) and 0xFF).toByte(),
        ((rideId ushr 16) and 0xFF).toByte(),
        ((rideId ushr 24) and 0xFF).toByte(),
        (seq and 0xFF).toByte(),
        ((seq ushr 8) and 0xFF).toByte(),
    )
}

internal object RideLifecycleSnapshotStore {
    private val sequence = AtomicInteger(0)

    @Volatile
    private var latestPayload: ByteArray = encodeRideLifecyclePayload(RideLifecycleState.IDLE, 0, 0)

    fun currentPayload(): ByteArray = latestPayload.copyOf()

    fun record(state: RideLifecycleState, rideId: Int): ByteArray {
        val nextSeq = sequence.incrementAndGet()
        val payload = encodeRideLifecyclePayload(state, rideId, nextSeq)
        latestPayload = payload
        return payload.copyOf()
    }

    fun invalidate(): ByteArray {
        val nextSeq = sequence.incrementAndGet()
        val payload = encodeRideLifecyclePayload(RideLifecycleState.IDLE, 0, nextSeq)
        latestPayload = payload
        return payload.copyOf()
    }

    internal fun resetForTest() {
        sequence.set(0)
        latestPayload = encodeRideLifecyclePayload(RideLifecycleState.IDLE, 0, 0)
    }
}

internal fun parseHeartRateInputPayload(value: ByteArray?): Int? {
    if (value == null || value.isEmpty()) return null
    val bpm = when {
        value.size == 1 -> value[0].toInt() and 0xFF
        else -> {
            val flags = value[0].toInt() and 0xFF
            val isUint16 = (flags and 0x01) != 0
            if (isUint16) {
                if (value.size < 3) return null
                (value[1].toInt() and 0xFF) or ((value[2].toInt() and 0xFF) shl 8)
            } else {
                value[1].toInt() and 0xFF
            }
        }
    }
    return bpm.takeIf { it in HeartRateInputConstants.MIN_VALID_BPM..HeartRateInputConstants.MAX_VALID_BPM }
}

/**
 * Inbound BLE heart-rate receiver + ride lifecycle status broadcaster for devices (such as a
 * standalone Apple Watch running CBCentralManager) that cannot act as a standard BLE HR Peripheral.
 *
 * Registered in the GATT database without adding its 128-bit UUID to the 31-byte primary
 * advertising packet: clients discover Grupetto via standard FTMS (0x1826) / Cycling Power (0x1818),
 * connect, write live BPM on 7A4C0002, and read/subscribe to ride lifecycle on 7A4C0003.
 */
@Suppress("DEPRECATION")
class HeartRateInputService(server: BleServer) : BaseBleService(server) {
    private val heartRateWriteCharacteristic = BluetoothGattCharacteristic(
        HeartRateInputConstants.HeartRateWriteUUID,
        BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
        BluetoothGattCharacteristic.PERMISSION_WRITE
    )

    private val rideLifecycleCharacteristic = BluetoothGattCharacteristic(
        HeartRateInputConstants.RideLifecycleUUID,
        BluetoothGattCharacteristic.PROPERTY_READ or BluetoothGattCharacteristic.PROPERTY_NOTIFY,
        BluetoothGattCharacteristic.PERMISSION_READ
    ).apply {
        addDescriptor(
            BluetoothGattDescriptor(
                HeartRateInputConstants.ClientCharacteristicConfigUUID,
                BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE
            ).apply {
                value = BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE
            }
        )
        value = RideLifecycleSnapshotStore.currentPayload()
    }

    override val service = BluetoothGattService(
        HeartRateInputConstants.ServiceUUID,
        BluetoothGattService.SERVICE_TYPE_PRIMARY
    ).apply {
        addCharacteristic(heartRateWriteCharacteristic)
        addCharacteristic(rideLifecycleCharacteristic)
    }

    override fun onSensorDataUpdated(
        cadence: Float,
        power: Float,
        speed: Float,
        resistance: Float,
        incline: Float
    ) = Unit

    fun syncRideLifecyclePayload(payload: ByteArray = RideLifecycleSnapshotStore.currentPayload()) {
        rideLifecycleCharacteristic.value = payload.copyOf()
    }

    fun publishRideLifecyclePayload(payload: ByteArray) {
        syncRideLifecyclePayload(payload)
        for (device in connectedDevices) {
            server.notifyCharacteristicChanged(device, rideLifecycleCharacteristic, confirm = false)
        }
    }

    override fun onCharacteristicWriteRequest(
        device: BluetoothDevice,
        requestId: Int,
        characteristic: BluetoothGattCharacteristic,
        preparedWrite: Boolean,
        responseNeeded: Boolean,
        offset: Int,
        value: ByteArray?
    ) {
        if (characteristic.uuid != HeartRateInputConstants.HeartRateWriteUUID) {
            super.onCharacteristicWriteRequest(
                device, requestId, characteristic, preparedWrite, responseNeeded, offset, value
            )
            return
        }
        if (preparedWrite || offset != 0) {
            if (responseNeeded) {
                server.sendResponse(device, requestId, BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED, offset, null)
            }
            return
        }
        val bpm = parseHeartRateInputPayload(value)
        if (bpm == null) {
            if (responseNeeded) {
                server.sendResponse(device, requestId, BluetoothGatt.GATT_INVALID_ATTRIBUTE_LENGTH, offset, null)
            }
            return
        }
        val deviceName = try {
            device.name
        } catch (_: SecurityException) {
            null
        }
        HeartRateManager.onExternalHeartRate(device.address, deviceName, bpm)
        if (responseNeeded) {
            server.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, null)
        }
    }

    override fun onDisconnected(device: BluetoothDevice) {
        HeartRateManager.onExternalHeartRateDisconnected(device.address)
        super.onDisconnected(device)
    }
}
