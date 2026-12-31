package com.spop.poverlay.ble
import com.spop.poverlay.BuildConfig
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattService

@Suppress("DEPRECATION")
class DeviceInformationService(server: BleServer) : BaseBleService(server) {

    override val service =
            BluetoothGattService(
                            DeviceInformationConstants.ServiceUUID,
                            BluetoothGattService.SERVICE_TYPE_PRIMARY
                    )
                    .apply {
                        addCharacteristic(
                                BluetoothGattCharacteristic(
                                        DeviceInformationConstants.ManufacturerNameUUID,
                                        BluetoothGattCharacteristic.PROPERTY_READ,
                                        BluetoothGattCharacteristic.PERMISSION_READ
                                )
                        )
                        addCharacteristic(
                                BluetoothGattCharacteristic(
                                        DeviceInformationConstants.ModelNumberUUID,
                                        BluetoothGattCharacteristic.PROPERTY_READ,
                                        BluetoothGattCharacteristic.PERMISSION_READ
                                )
                        )
                        addCharacteristic(
                                BluetoothGattCharacteristic(
                                        DeviceInformationConstants.SerialNumberUUID,
                                        BluetoothGattCharacteristic.PROPERTY_READ,
                                        BluetoothGattCharacteristic.PERMISSION_READ
                                )
                        )
                        addCharacteristic(
                                BluetoothGattCharacteristic(
                                        DeviceInformationConstants.HardwareRevisionUUID,
                                        BluetoothGattCharacteristic.PROPERTY_READ,
                                        BluetoothGattCharacteristic.PERMISSION_READ
                                )
                        )
                        addCharacteristic(
                                BluetoothGattCharacteristic(
                                        DeviceInformationConstants.FirmwareRevisionUUID,
                                        BluetoothGattCharacteristic.PROPERTY_READ,
                                        BluetoothGattCharacteristic.PERMISSION_READ
                                )
                        )
                        addCharacteristic(
                                BluetoothGattCharacteristic(
                                        DeviceInformationConstants.SoftwareRevisionUUID,
                                        BluetoothGattCharacteristic.PROPERTY_READ,
                                        BluetoothGattCharacteristic.PERMISSION_READ
                                )
                        )
                    }
    init {
        // Clients can read the machine identity before the first sensor tick.
        service.getCharacteristic(DeviceInformationConstants.ManufacturerNameUUID)
                ?.setValue("Grupetto".toByteArray(Charsets.UTF_8))
        service.getCharacteristic(DeviceInformationConstants.ModelNumberUUID)
                ?.setValue(server.modelNumber.toByteArray(Charsets.UTF_8))
        service.getCharacteristic(DeviceInformationConstants.SerialNumberUUID)
                ?.setValue(server.serialNumber().toByteArray(Charsets.UTF_8))
        service.getCharacteristic(DeviceInformationConstants.HardwareRevisionUUID)
                ?.setValue("1.0".toByteArray(Charsets.UTF_8))
        service.getCharacteristic(DeviceInformationConstants.FirmwareRevisionUUID)
                ?.setValue(BuildConfig.VERSION_NAME.toByteArray(Charsets.UTF_8))
        service.getCharacteristic(DeviceInformationConstants.SoftwareRevisionUUID)
                ?.setValue(BuildConfig.VERSION_NAME.toByteArray(Charsets.UTF_8))
    }

    override fun onSensorDataUpdated(
        cadence: Float, power: Float, speed: Float, resistance: Float, incline: Float
    ) = Unit
}
