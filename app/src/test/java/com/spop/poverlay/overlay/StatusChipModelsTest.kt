package com.spop.poverlay.overlay

import com.spop.poverlay.antplus.AntPlusStatus
import com.spop.poverlay.ble.BleTransportState
import com.spop.poverlay.ble.BleTransportStatus
import com.spop.poverlay.dircon.DirConStatus
import com.spop.poverlay.sensor.interfaces.EquipmentProvider
import com.spop.poverlay.sensor.interfaces.EquipmentStatus
import com.spop.poverlay.sensor.interfaces.STANDALONE_AFFERFREE_PERMISSION_MESSAGE
import org.afferfree.Machine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StatusChipModelsTest {

    private fun snapshot(
        isTread: Boolean = false,
        equipmentStatus: EquipmentStatus? = EquipmentStatus("Affernet connected", connected = true, provider = EquipmentProvider.Affernet),
        bleEnabled: Boolean = true,
        hasBlePermissions: Boolean = true,
        bleStatus: BleTransportStatus = BleTransportStatus(BleTransportState.Advertising, clientCount = 0),
        dirConEnabled: Boolean = true,
        dirConStatus: DirConStatus = DirConStatus.Listening,
        dirConClientCount: Int = 0,
        antSupported: Boolean = false,
        antEnabled: Boolean = false,
        antStatus: AntPlusStatus = AntPlusStatus.Stopped,
        hrBpm: Int? = null,
        hrConnected: Boolean = false,
        hrConnecting: Boolean = false,
        hrHasSavedDevices: Boolean = false,
        hrManuallyDisconnected: Boolean = false,
        hrPermissionRequired: Boolean = false,
    ) = buildStatusChipSnapshot(
        isTread = isTread,
        equipmentStatus = equipmentStatus,
        bleEnabled = bleEnabled,
        hasBlePermissions = hasBlePermissions,
        bleStatus = bleStatus,
        dirConEnabled = dirConEnabled,
        dirConStatus = dirConStatus,
        dirConClientCount = dirConClientCount,
        antSupported = antSupported,
        antEnabled = antEnabled,
        antStatus = antStatus,
        hrBpm = hrBpm,
        hrConnected = hrConnected,
        hrConnecting = hrConnecting,
        hrHasSavedDevices = hrHasSavedDevices,
        hrManuallyDisconnected = hrManuallyDisconnected,
        hrPermissionRequired = hrPermissionRequired,
    )

    @Test
    fun `live bike shows emerald Bike check while overall G stays neutral Ready with zero linked receivers`() {
        val result = snapshot()
        assertEquals(ChipSeverity.Ready, result.overall)
        assertEquals("Bike ✓", result.bikeLabel)
        assertEquals(ChipSeverity.Connected, result.bikeSeverity)
        assertEquals(0, result.connectedCount)
        assertEquals(
            listOf(
                StatusChipRadio(StatusChipIcon.Bluetooth, "BT", ChipSeverity.Ready, clientCount = 0),
                StatusChipRadio(StatusChipIcon.Wifi, "Wi-Fi", ChipSeverity.Ready, clientCount = 0),
            ),
            result.radios,
        )
        assertNull(result.heartRate)
    }

    @Test
    fun `connected BT watch turns overall Connected with per-radio client count and lights only Bluetooth green`() {
        val result = snapshot(
            bleStatus = BleTransportStatus(BleTransportState.Advertising, clientCount = 1),
            dirConClientCount = 0,
            hrBpm = 148,
        )
        assertEquals(ChipSeverity.Connected, result.overall)
        assertEquals(ChipSeverity.Connected, result.bikeSeverity)
        assertEquals(1, result.connectedCount)
        assertEquals(
            listOf(
                StatusChipRadio(StatusChipIcon.Bluetooth, "BT", ChipSeverity.Connected, clientCount = 1),
                StatusChipRadio(StatusChipIcon.Wifi, "Wi-Fi", ChipSeverity.Ready, clientCount = 0),
            ),
            result.radios,
        )
        assertEquals(StatusChipHeartRate(bpm = 148, severity = ChipSeverity.Connected), result.heartRate)
    }

    @Test
    fun `connected BT and Wi-Fi receivers carry independent per-radio client counts and sum cleanly`() {
        val result = snapshot(
            bleStatus = BleTransportStatus(BleTransportState.Advertising, clientCount = 1),
            dirConClientCount = 2,
        )
        assertEquals(ChipSeverity.Connected, result.overall)
        assertEquals(3, result.connectedCount)
        assertEquals(
            listOf(
                StatusChipRadio(StatusChipIcon.Bluetooth, "BT", ChipSeverity.Connected, clientCount = 1),
                StatusChipRadio(StatusChipIcon.Wifi, "Wi-Fi", ChipSeverity.Connected, clientCount = 2),
            ),
            result.radios,
        )
    }

    @Test
    fun `standalone AfferFree permission denied turns Bike Perm and overall Error`() {
        val result = snapshot(
            equipmentStatus = EquipmentStatus(
                message = STANDALONE_AFFERFREE_PERMISSION_MESSAGE,
                provider = EquipmentProvider.Installed,
                standalonePermissionDenied = true,
                terminalError = true,
            ),
        )
        assertEquals(ChipSeverity.Error, result.overall)
        assertEquals("Bike Perm", result.bikeLabel)
        assertEquals(ChipSeverity.Error, result.bikeSeverity)
    }

    @Test
    fun `bike USB permission required turns Bike USB Error`() {
        val result = snapshot(
            equipmentStatus = EquipmentStatus(
                message = "Built-in AfferFree · USB access required",
                usbPermissionFor = Machine.PLUS,
                provider = EquipmentProvider.BuiltIn,
            ),
        )
        assertEquals(ChipSeverity.Error, result.overall)
        assertEquals("Bike USB", result.bikeLabel)
        assertEquals(ChipSeverity.Error, result.bikeSeverity)
    }

    @Test
    fun `bike terminal error without standalone permission denial shows Bike ! Error`() {
        val result = snapshot(
            equipmentStatus = EquipmentStatus(
                message = "Native service unavailable. No supported AfferFree controller detected.",
                terminalError = true,
            ),
        )
        assertEquals(ChipSeverity.Error, result.overall)
        assertEquals("Bike !", result.bikeLabel)
        assertEquals(ChipSeverity.Error, result.bikeSeverity)
    }

    @Test
    fun `waiting bike keeps overall Waiting even if a receiver is linked`() {
        val result = snapshot(
            equipmentStatus = EquipmentStatus("Connecting to Affernet…", provider = EquipmentProvider.Affernet),
            bleStatus = BleTransportStatus(BleTransportState.Advertising, clientCount = 1),
        )
        assertEquals(ChipSeverity.Waiting, result.overall)
        assertEquals("Bike…", result.bikeLabel)
        assertEquals(1, result.connectedCount)
    }

    @Test
    fun `starting or stopped transports on startup show Waiting rather than Error`() {
        val result = snapshot(
            bleStatus = BleTransportStatus(BleTransportState.Stopped, 0),
            dirConStatus = DirConStatus.Starting,
            antSupported = true,
            antEnabled = true,
            antStatus = AntPlusStatus.Starting,
        )
        assertEquals(ChipSeverity.Waiting, result.overall)
        assertTrue(result.radios.all { it.severity == ChipSeverity.Waiting })
    }

    @Test
    fun `missing BT permissions or failed Wi-Fi or unavailable ANT escalate to Error`() {
        assertEquals(ChipSeverity.Error, snapshot(hasBlePermissions = false).overall)
        assertEquals(
            StatusChipRadio(StatusChipIcon.Bluetooth, "BT", ChipSeverity.Error),
            snapshot(hasBlePermissions = false).radios.first { it.icon == StatusChipIcon.Bluetooth },
        )
        assertEquals(ChipSeverity.Error, snapshot(dirConStatus = DirConStatus.Failed).overall)
        assertEquals(
            ChipSeverity.Error,
            snapshot(antSupported = true, antEnabled = true, antStatus = AntPlusStatus.Unavailable).overall,
        )
    }

    @Test
    fun `unworn saved HR strap stays Waiting without forcing overall G to Waiting or Connected`() {
        val result = snapshot(hrHasSavedDevices = true, hrManuallyDisconnected = false)
        assertEquals(ChipSeverity.Ready, result.overall)
        assertEquals(StatusChipHeartRate(bpm = null, severity = ChipSeverity.Waiting), result.heartRate)
    }

    @Test
    fun `chest strap alone never turns the G green when zero receivers are connected`() {
        val result = snapshot(hrBpm = 135, hrConnected = true)
        assertEquals(ChipSeverity.Ready, result.overall)
        assertEquals(0, result.connectedCount)
        assertEquals(StatusChipHeartRate(bpm = 135, severity = ChipSeverity.Connected), result.heartRate)
    }

    @Test
    fun `manually disconnected HR is omitted from chip`() {
        val result = snapshot(hrHasSavedDevices = true, hrManuallyDisconnected = true)
        assertNull(result.heartRate)
        assertEquals(ChipSeverity.Ready, result.overall)
    }

    @Test
    fun `HR permission error escalates overall status to Error`() {
        val result = snapshot(hrPermissionRequired = true)
        assertEquals(ChipSeverity.Error, result.overall)
        assertEquals(StatusChipHeartRate(bpm = null, severity = ChipSeverity.Error), result.heartRate)
    }

    @Test
    fun `tread hardware uses Tread label and disabled transports are omitted`() {
        val result = snapshot(
            isTread = true,
            bleEnabled = true,
            dirConEnabled = false,
            antSupported = true,
            antEnabled = false,
        )
        assertEquals(StatusChipIcon.Tread, result.bikeIcon)
        assertEquals("Tread ✓", result.bikeLabel)
        assertEquals(ChipSeverity.Connected, result.bikeSeverity)
        assertEquals(listOf(StatusChipIcon.Bluetooth), result.radios.map { it.icon })
        assertEquals(ChipSeverity.Ready, result.overall)
    }

    @Test
    fun `enabled ANT+ broadcasts as Ready without faking a connected client count`() {
        val result = snapshot(
            bleEnabled = false,
            dirConEnabled = false,
            antSupported = true,
            antEnabled = true,
            antStatus = AntPlusStatus.Broadcasting,
        )
        assertEquals(0, result.connectedCount)
        assertEquals(listOf(StatusChipRadio(StatusChipIcon.AntPlus, "ANT+", ChipSeverity.Ready)), result.radios)
        assertEquals(ChipSeverity.Ready, result.overall)
    }
}
