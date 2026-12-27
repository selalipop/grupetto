package com.spop.poverlay.sensor.discovery

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.Surface
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import com.spop.poverlay.UiTestDiagnostics
import com.spop.poverlay.sensor.interfaces.EquipmentProvider
import com.spop.poverlay.sensor.interfaces.EquipmentStatus
import com.spop.poverlay.ui.theme.PTONOverlayTheme
import kotlinx.coroutines.flow.MutableStateFlow
import org.afferfree.AuroraAdjustments
import org.afferfree.Machine
import org.afferfree.TreadMetrics
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain

class BikeDiscoveryPanelTest {
    private val compose = createComposeRule()
    @get:Rule val rules: RuleChain = RuleChain.outerRule(compose).around(UiTestDiagnostics(compose))
    private val native = BikeProbeResult(
        BikeServiceEndpoint("com.onepeloton.affernetservice", "com.onepeloton.affernetservice.AffernetService",
            BikeProtocol.AffernetV1.action), protocol = BikeProtocol.AffernetV1,
        sample = BikeTelemetrySample(0f, 0f, 43f), outcome = "Bike telemetry verified")
    private val state = mutableStateOf(BikeDiscoveryState())
    private val status = mutableStateOf(EquipmentStatus("Affernet connected", connected = true,
        provider = EquipmentProvider.Affernet, profile = native.profile))
    private val preview = mutableStateOf(false)
    private val changing = mutableStateOf(false)
    private val visible = mutableStateOf(true)
    private val choices = mutableListOf<BikeServiceChoice>()
    private var scans = 0
    private var cancels = 0
    private var exports = 0
    private var usb = 0

    @Test fun auroraOffersOnlyAnExplicitResetAndNeverScans() {
        status.value = EquipmentStatus.TreadPlus
        showPanel()
        compose.onNodeWithText(EquipmentStatus.TreadPlus.message).assertIsDisplayed()
        compose.onNodeWithText("Use automatic").assertDoesNotExist()
        compose.runOnIdle { state.value = BikeDiscoveryState(useAfferFree = true) }
        compose.onNodeWithText("Use automatic").assertIsDisplayed().performClick()
        compose.onNodeWithText("Use automatic selection?").assertIsDisplayed()
        compose.onNodeWithText("Request USB access").assertDoesNotExist()
        assertEquals(0, usb)
        assertEquals(0, scans)
        assertTrue(choices.isEmpty())
    }

    @Test fun rowAndPhoenixHaveOnlyControllerSpecificChecks() {
        status.value = EquipmentStatus.diagnostics(org.afferfree.Machine.CAESAR)
        showPanel()
        compose.onNodeWithText("Row detected", substring = true).assertIsDisplayed()
        compose.onNodeWithText("ICaesarInterface", substring = true).assertIsDisplayed()
        compose.runOnIdle { status.value = EquipmentStatus.diagnostics(org.afferfree.Machine.PHOENIX) }
        compose.onNodeWithText("Phoenix detected", substring = true).assertIsDisplayed()
        compose.onNodeWithText("IPhoenixInterface", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Request USB access").assertDoesNotExist()
        assertEquals(0, scans)
        assertEquals(0, usb)
    }

    @Test fun liveAuroraCanChangeReaderWithoutAUsbOrBikeScan() {
        status.value = EquipmentStatus("Tread+ read only", connected = true,
            provider = EquipmentProvider.Affernet, controller = Machine.AURORA)
        showPanel(tread = true)
        compose.onNodeWithText("Tread+ read only").assertIsDisplayed()
        compose.onNodeWithText("Speed in mph is provisional", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Adjust speed or incline").assertDoesNotExist()
        compose.onNodeWithText("Request USB access").assertDoesNotExist()
        compose.onNodeWithText("Prefer AfferFree").assertIsDisplayed().performClick()
        compose.onNodeWithText("try the installed app first", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Switch & restart").performClick()
        compose.runOnIdle {
            assertEquals(listOf(BikeServiceChoice.AfferFree), choices)
            assertEquals(0, scans)
            assertEquals(0, usb)
        }
    }

    @Test fun onlyAnEligibleDirectStockReaderCanOfferLocalSteps() {
        status.value = EquipmentStatus("Tread+", connected = true, controller = Machine.AURORA,
            provider = EquipmentProvider.Metrics, treadMetrics = true)
        showPanel(tread = true, metrics = true)
        compose.onNodeWithText("Controls unavailable", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Adjust speed or incline").assertDoesNotExist()
        compose.runOnIdle { status.value = status.value.copy(provider = EquipmentProvider.Installed,
            treadMetrics = false, auroraControls = AuroraAdjustments.Controls(false, true, true, true, true)) }
        compose.onNodeWithText("Adjust speed or incline").assertDoesNotExist()
        compose.runOnIdle { status.value = status.value.copy(provider = EquipmentProvider.Affernet) }
        compose.onNodeWithText("Adjust speed or incline").assertIsDisplayed()
        compose.runOnIdle { status.value = status.value.copy(provider = EquipmentProvider.BuiltIn,
            auroraUsbStatus = "Hardware locked") }
        compose.onNodeWithText("Adjust speed or incline").assertDoesNotExist()
        compose.onNodeWithText("Tread+ PIN and controls").assertIsDisplayed()
        compose.onNodeWithText("Open AfferFree for PIN and controls").assertDoesNotExist()
        compose.runOnIdle { status.value = status.value.copy(provider = EquipmentProvider.Installed) }
        compose.onNodeWithText("Tread+ PIN and controls").assertDoesNotExist()
        compose.onNodeWithText("Open AfferFree for PIN and controls").assertIsDisplayed()
        compose.runOnIdle { status.value = EquipmentStatus.TreadPlus }
        compose.onNodeWithText("Open AfferFree for PIN and controls").assertDoesNotExist()
        compose.onNodeWithText("Adjust speed or incline").assertDoesNotExist()
        assertEquals(0, scans)
        assertEquals(0, usb)
    }

    @Test fun workoutTreadTilesDistinguishRawReadingsFromEstimatesAndClearOnLoss() {
        val current = MutableStateFlow<TreadMetrics?>(TreadMetrics(1.3, 0.0, "", "", 100L, 2L))
        compose.setContent { PTONOverlayTheme { com.spop.poverlay.WorkoutTreadMetrics(current) } }
        compose.onNodeWithText("1.30").assertIsDisplayed()
        compose.onNodeWithText("UPDATES").assertIsDisplayed()
        compose.onAllNodesWithText(" raw").assertCountEquals(2)
        compose.onNodeWithText("EST. POWER").assertDoesNotExist()
        compose.runOnIdle { current.value = null }
        compose.onAllNodesWithText("—").assertCountEquals(3)
        compose.onNodeWithText("1.30").assertDoesNotExist()
        compose.runOnIdle { current.value = TreadMetrics(6.0, 5.0, "mph", "%", 200L, 2L) }
        compose.onNodeWithText("EST. POWER").assertIsDisplayed()
        compose.onNodeWithText("311").assertIsDisplayed()
        compose.onNodeWithText("UPDATES").assertDoesNotExist()
    }

    @Test fun auroraMetricsClearEvenBeforeAStaleUiCollectorSeesTheNextSample() {
        val connected = mutableStateOf(true)
        compose.setContent {
            PTONOverlayTheme {
                com.spop.poverlay.AuroraMetrics(connected.value, 6f, 5f, 311.4f)
            }
        }
        compose.onNodeWithText("EST. POWER").assertIsDisplayed()
        compose.onNodeWithText("311").assertIsDisplayed()
        compose.runOnIdle { connected.value = false }
        compose.onNodeWithText("311").assertDoesNotExist()
        compose.onAllNodesWithText("—").assertCountEquals(3)
    }

    @Test fun prismNeverShowsAPendingBikeScanOrOldBikeReport() {
        state.value = BikeDiscoveryState(reportAvailable = true, results = listOf(native))
        showPanel(tread = true)
        for (prefer in listOf(false, true)) {
            compose.runOnIdle { state.value = state.value.copy(useAfferFree = prefer) }
            compose.onNodeWithText("Tread uses a dedicated reader", substring = true).assertExists()
            compose.onNodeWithText("Checking installed services…").assertDoesNotExist()
            compose.onNodeWithText("Scan details").assertDoesNotExist()
            compose.onNodeWithText("Export report").assertDoesNotExist()
            compose.onNodeWithText("Export last report").assertDoesNotExist()
        }
        assertEquals(0, scans)
        assertEquals(0, cancels)
    }

    private fun showPanel(width: Int = 992, tread: Boolean = false, metrics: Boolean = false) {
        compose.setContent {
            PTONOverlayTheme {
                Surface(Modifier.widthIn(max = width.dp).heightIn(max = 390.dp), color = Color(0xFF19232F),
                    contentColor = Color.White) {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        if (metrics) com.spop.poverlay.AuroraMetrics(status.value.connected, 6f, 5f, 311.4f, status.value)
                        if (visible.value) BikeDiscoveryPanel(state, status, preview.value, tread, changing.value,
                            { choices += it }, { usb++ }, { scans++ }, { cancels++ }, { exports++ })
                    }
                }
            }
        }
    }

    @Test fun stepButtonsFollowLiveLimitsAndDisappearWhenTheReaderChanges() {
        val direct = EquipmentStatus("Tread+", connected = true, controller = Machine.AURORA,
            provider = EquipmentProvider.BuiltIn, auroraUsbStatus = "Hardware locked",
            auroraControls = AuroraAdjustments.Controls(false, false, false, false, false))
        status.value = direct
        compose.setContent {
            PTONOverlayTheme {
                Column { com.spop.poverlay.AuroraMetrics(status.value.connected, 3.5f, 0f, 157f, status.value) }
            }
        }
        val labels = listOf("−0.1", "+0.1", "−0.5", "+0.5")
        labels.forEach { compose.onNodeWithText(it).assertIsDisplayed().assertIsNotEnabled() }
        compose.onNodeWithText("Tread+ PIN and controls").assertIsDisplayed()
        compose.runOnIdle { status.value = direct.copy(auroraUsbStatus = "Hardware unlocked",
            auroraControls = AuroraAdjustments.Controls(false, true, true, false, true)) }
        compose.onNodeWithContentDescription("Increase speed by 0.1 mph").assertIsEnabled()
        compose.onNodeWithText("−0.1").assertIsEnabled()
        compose.onNodeWithText("−0.5").assertIsNotEnabled()
        compose.onNodeWithText("+0.5").assertIsEnabled()
        // Even a stale controls snapshot must not enable another provider or a different machine.
        val other = Machine.values().filter { it != Machine.AURORA }.map { direct.copy(controller = it) }
        for (next in other + listOf(direct.copy(controller = null), direct.copy(connected = false),
            direct.copy(provider = EquipmentProvider.Installed), direct.copy(provider = EquipmentProvider.Metrics),
            direct.copy(treadMetrics = true), direct.copy(auroraUsbStatus = null), direct.copy(auroraControls = null))) {
            compose.runOnIdle { status.value = next }
            labels.forEach { compose.onNodeWithText(it).assertDoesNotExist() }
            compose.onNodeWithText("Tread+ PIN and controls").assertDoesNotExist()
        }
    }

    @Test fun automaticShowsTheLiveReaderAndConfirmsBeforeRestarting() {
        showPanel()
        compose.onNodeWithText("Affernet").assertIsDisplayed()
        compose.onNodeWithText("Automatic selection", substring = true).assertIsDisplayed()
        compose.onNodeWithText("open-source alternative to Affernet", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Scan for services").assertDoesNotExist()
        compose.onNodeWithText("Request USB access").assertDoesNotExist()
        compose.onNodeWithText("Use AfferFree").performClick()
        compose.onNodeWithText("stop Affernet", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Cancel").performClick()
        assertTrue(choices.isEmpty())
        compose.runOnIdle { status.value = EquipmentStatus("SensorData connected", connected = true,
            provider = EquipmentProvider.SensorData) }
        compose.onNodeWithText("SensorData").assertIsDisplayed()
        compose.onNodeWithText("Use AfferFree").performClick()
        compose.onNodeWithText("Switch & restart").performClick()
        assertEquals(listOf(BikeServiceChoice.AfferFree), choices)
        assertEquals(1, scans)
    }

    @Test fun verifiedServicesAreActionableInlineAndOtherOutcomesStayInDetails() {
        // Same component, different action. Only the exact live binding is already in use.
        val alternate = native.copy(endpoint = native.endpoint.copy(action = "vendor.other"),
            sample = BikeTelemetrySample(135.5f, 78f, 32f))
        val silent = native.copy(sample = null, outcome = "Connection timed out")
        val unknown = silent.copy(protocol = null, outcome = "Unknown interface")
        state.value = BikeDiscoveryState(message = "2 compatible services found", serviceCount = 40,
            results = listOf(unknown, native, silent, alternate), notes = listOf("Limited permissions"), reportAvailable = true)
        showPanel()
        compose.onNodeWithText("0 W  ·  0 rpm  ·  43% resistance").assertIsDisplayed()
        compose.onNodeWithText("In use").assertIsDisplayed()
        compose.onNodeWithText("vendor.other", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Unknown interface").assertDoesNotExist()
        compose.onNodeWithText("Use service").performScrollTo().performClick()
        compose.onNodeWithText("readings only", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Switch & restart").performClick()
        assertEquals(listOf(BikeServiceChoice.Verified(alternate)), choices)
        compose.onNodeWithText("Scan details").performScrollTo().performClick()
        for (line in listOf("Connection timed out", "Unknown interface", "Limited permissions")) {
            compose.onNodeWithText(line).performScrollTo().assertIsDisplayed()
        }
        compose.onNodeWithText("Hide scan details").performScrollTo().performClick()
        compose.onNodeWithText("Limited permissions").assertDoesNotExist()
        compose.onNodeWithText("Export report").performScrollTo().performClick()
        assertEquals(1, exports)
    }

    @Test fun sensorDataDoesNotStartACompetingProbe() {
        status.value = EquipmentStatus("SensorData connected", connected = true, provider = EquipmentProvider.SensorData)
        showPanel()
        compose.onNodeWithText("Service scans are paused while SensorData is in use.").performScrollTo().assertIsDisplayed()
        assertEquals(0, scans)
    }

    @Test fun metricsServicePausesScansAndHidesPreviousServiceChoices() {
        state.value = BikeDiscoveryState(results = listOf(native), reportAvailable = true)
        status.value = EquipmentStatus("Connecting to MetricsService…", provider = EquipmentProvider.Metrics)
        showPanel()
        compose.onNodeWithText("MetricsService").assertIsDisplayed()
        compose.onNodeWithText("Service scans are paused while MetricsService is in use.").performScrollTo().assertIsDisplayed()
        compose.runOnIdle { status.value = EquipmentStatus("MetricsService connected", connected = true,
            provider = EquipmentProvider.Metrics) }
        compose.onNodeWithText("Use service").assertDoesNotExist()
        compose.onNodeWithText("Export last report").performScrollTo().performClick()
        assertEquals(1, exports)
        assertEquals(0, scans)
        compose.runOnIdle { status.value = EquipmentStatus("Waiting for equipment") }
        compose.runOnIdle { assertEquals(1, scans) }
    }

    @Test fun automaticFallbackPausesProbesAndCanRequestUsbOrRetry() {
        status.value = EquipmentStatus("Built-in AfferFree · USB access required", usbPermissionFor = Machine.PLUS,
            provider = EquipmentProvider.BuiltIn)
        state.value = BikeDiscoveryState(reportAvailable = true)
        showPanel()
        compose.onNodeWithText("Connected").assertDoesNotExist()
        assertEquals(0, scans)
        compose.onNodeWithText("Request USB access").performScrollTo().performClick()
        assertEquals(1, usb)
        compose.runOnIdle { status.value = EquipmentStatus("Built-in AfferFree connected · USB",
            connected = true, provider = EquipmentProvider.BuiltIn) }
        compose.onNodeWithText("Built-in AfferFree").assertIsDisplayed()
        compose.onNodeWithText("Automatic selection", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Request USB access").assertDoesNotExist()
        compose.onNodeWithText("Export last report").assertIsEnabled()
        compose.onNodeWithText("Retry automatic").performClick()
        compose.onNodeWithText("Switch & restart").performClick()
        assertEquals(listOf(BikeServiceChoice.Automatic), choices)
    }

    @Test fun afferFreeCanRestoreASavedServiceOrReturnToAutomatic() {
        status.value = EquipmentStatus("Installed AfferFree connected", connected = true, provider = EquipmentProvider.Installed)
        state.value = BikeDiscoveryState(saved = native.profile, useAfferFree = true)
        showPanel()
        compose.onNodeWithText("Installed AfferFree").assertIsDisplayed()
        assertEquals(0, scans)
        compose.onNodeWithText("Restore saved service").performClick()
        compose.onNodeWithText("Use Affernet Bike?").assertIsDisplayed()
        compose.onNodeWithText("Switch & restart").performClick()
        compose.onNodeWithText("Use automatic").performClick()
        compose.onNodeWithText("forget your saved service", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Switch & restart").performClick()
        assertEquals(listOf(BikeServiceChoice.RestoreSaved, BikeServiceChoice.Automatic), choices)
    }

    @Test fun aSavedServiceIsNotShownAsConnectedUntilItDeliversData() {
        state.value = BikeDiscoveryState(saved = native.profile)
        status.value = EquipmentStatus("Selected service unavailable")
        showPanel()
        compose.onNodeWithText("Selected service unavailable").assertIsDisplayed()
        compose.onNodeWithText("Connected").assertDoesNotExist()
        compose.onNodeWithText("Use automatic").assertIsEnabled()
        compose.runOnIdle { status.value = EquipmentStatus("Affernet Bike connected", connected = true, profile = native.profile) }
        compose.onNodeWithText("Affernet Bike").assertIsDisplayed()
        compose.onNodeWithText("Connected").assertIsDisplayed()
        compose.onNodeWithText(native.endpoint.packageName).assertIsDisplayed()
    }

    @Test fun noSwitchWhileScanningRestartingOrEmulating() {
        showPanel()
        compose.waitForIdle()
        assertEquals(1, scans)
        compose.runOnIdle { state.value = BikeDiscoveryState(scanning = true, message = "Checking service 1 of 2…",
            results = listOf(native.copy(endpoint = native.endpoint.copy(packageName = "other"))), reportAvailable = true) }
        compose.onNodeWithText("Use AfferFree").assertIsNotEnabled()
        compose.onNodeWithText("Use service").assertIsNotEnabled()
        compose.onNodeWithText("Export report").assertDoesNotExist()
        compose.onNodeWithText("Cancel scan").performClick()
        assertEquals(1, cancels)
        compose.runOnIdle { state.value = BikeDiscoveryState(); changing.value = true }
        compose.onNodeWithText("Use AfferFree").assertIsNotEnabled()
        compose.runOnIdle { changing.value = false; preview.value = true }
        compose.onNodeWithText("Simulated data").assertIsDisplayed()
        compose.onNodeWithText("Affernet").assertDoesNotExist()
        compose.onNodeWithText("Use AfferFree").assertIsNotEnabled()
        assertEquals(1, scans)
        assertTrue(choices.isEmpty())
    }

    @Test fun oneScanPerVisitEvenAfterCancellationExportAndProviderUpdates() {
        showPanel()
        compose.runOnIdle {
            assertEquals(1, scans)
            state.value = BikeDiscoveryState(scanning = true)
        }
        compose.onNodeWithText("Cancel scan").performClick()
        compose.runOnIdle {
            assertEquals(1, cancels)
            state.value = BikeDiscoveryState(message = "Scan cancelled", reportAvailable = true)
        }
        compose.onNodeWithText("Export report").performClick()
        compose.runOnIdle { status.value = EquipmentStatus("Waiting for equipment") }
        compose.runOnIdle {
            assertEquals(1, scans)
            visible.value = false
        }
        compose.runOnIdle { visible.value = true }
        compose.runOnIdle {
            assertEquals(2, scans)
            state.value = BikeDiscoveryState(scanning = true)
        }
        compose.runOnIdle { visible.value = false }
        compose.runOnIdle { assertEquals(2, cancels) }
        // A fast return waits for the partial report to finish writing.
        compose.runOnIdle { visible.value = true }
        compose.runOnIdle {
            assertEquals(2, scans)
            state.value = BikeDiscoveryState(message = "Scan cancelled")
        }
        compose.runOnIdle { assertEquals(3, scans) }
    }

    @Test fun openingDuringEmulationOrRestartDoesNotStartDiscovery() {
        preview.value = true
        showPanel()
        compose.onNodeWithText("Simulated data").assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(0, scans)
            changing.value = true
            preview.value = false
        }
        compose.onNodeWithText("Restarting Grupetto…").assertIsDisplayed()
        assertEquals(0, scans)
    }

    @Test fun narrowPanelKeepsTheCurrentReaderAndActionsReadable() {
        state.value = BikeDiscoveryState(saved = native.profile, reportAvailable = true)
        status.value = EquipmentStatus("Affernet Bike connected", connected = true, profile = native.profile)
        showPanel(width = 340)
        compose.onNodeWithText("Affernet Bike").assertIsDisplayed()
        compose.onNodeWithText("Connected").assertIsDisplayed()
        compose.onNodeWithText("Use automatic").assertIsDisplayed()
        compose.onNodeWithText("Use AfferFree").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Export report").performScrollTo().assertIsDisplayed()
    }
}
