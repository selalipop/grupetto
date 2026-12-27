package com.spop.poverlay.sensor.discovery

import android.app.Activity
import android.content.ActivityNotFoundException
import android.os.Build
import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import com.spop.poverlay.sensor.interfaces.EquipmentProvider
import com.spop.poverlay.sensor.interfaces.EquipmentStatus
import com.spop.poverlay.ui.components.SensorPickerScanEffect
import com.spop.poverlay.ui.theme.greyscale
import org.afferfree.AuroraAdjustments
import org.afferfree.ControllerProbe
import org.afferfree.Machine
import org.afferfree.client.AfferFree

private val secondary = Color(0xFFBAC6D3)
private val connected = Color(0xFF6EE7B7)
private val inset = Color(0xFF111C27)
private val actionSize = Modifier.widthIn(min = 164.dp).heightIn(min = 48.dp)

@Composable
internal fun BikeDiscoveryPanel(
    discovery: State<BikeDiscoveryState>, equipment: State<EquipmentStatus?>, preview: Boolean, isTread: Boolean,
    changing: Boolean, onChoose: (BikeServiceChoice) -> Unit, onRequestAccess: () -> Unit,
    onScan: () -> Unit, onCancel: () -> Unit, onExport: () -> Unit,
) {
    val state by discovery
    val status by equipment
    val enabled = !preview && !changing && !state.scanning
    val controller = status?.controller
    if (!preview && controller?.diagnosticsOnly() == true) {
        Text(status?.message ?: EquipmentStatus.diagnostics(controller).message, fontWeight = FontWeight.Bold)
        when (controller) {
            Machine.AURORA -> {
                if (status?.provider != null) {
                    if (status?.treadMetrics == true) {
                        Text("Compare readings with the console. Values marked raw have no units.")
                        Text("Controls unavailable. Tread Lock and the safety key cannot be verified.")
                    } else if (status?.connected == true) {
                        Text("* Speed in mph is provisional. Check the console units. Power is estimated.")
                        status?.auroraUsbStatus?.let { Text(it) }
                        if (status?.provider == EquipmentProvider.Installed && status?.auroraUsbStatus != null) {
                            val context = LocalContext.current
                            OutlinedButton({
                                // Open the owning app's launcher. Never send an action, PIN or target over Binder.
                                val launched = try {
                                    val pkg = requireNotNull(AfferFree.intent().`package`)
                                    val launch = context.packageManager.getLaunchIntentForPackage(pkg)
                                    if (launch != null) context.startActivity(launch)
                                    launch != null
                                } catch (_: ActivityNotFoundException) {
                                    false
                                } catch (_: SecurityException) {
                                    false
                                }
                                if (!launched) Toast.makeText(context, "Open AfferFree on the tablet.", Toast.LENGTH_LONG).show()
                            }, actionSize, enabled = enabled) {
                                Text("Open AfferFree for PIN and controls")
                            }
                        } else if (status?.provider == EquipmentProvider.BuiltIn && status?.auroraUsbStatus != null
                            && status?.localAuroraSteps == true) {
                            val screen = LocalContext.current as? Activity
                            if (screen != null) OutlinedButton({ AuroraAdjustments.showUsb(screen) }, actionSize, enabled = enabled) {
                                Text("Tread+ PIN and controls")
                            }
                        } else if (status?.provider == EquipmentProvider.Affernet && status?.localAuroraSteps == true) {
                            val screen = LocalContext.current as? Activity
                            if (screen != null) OutlinedButton({ AuroraAdjustments.show(screen) }, actionSize, enabled = enabled) {
                                Text("Adjust speed or incline")
                            }
                        }
                    }
                    Text("Keep the belt stopped during setup. The first USB takeover can request a stop. Generate Report includes raw readings.")
                    val choice = if (state.useAfferFree) BikeServiceChoice.Automatic else BikeServiceChoice.AfferFree
                    var confirm by remember { mutableStateOf(false) }
                    OutlinedButton({ confirm = true }, actionSize, enabled = enabled) {
                        Text(if (state.useAfferFree) "Use automatic" else "Prefer AfferFree")
                    }
                    if (confirm) ConfirmServiceChange(choice, state.saved, onCancel = { confirm = false },
                        aurora = true) { confirm = false; onChoose(choice) }
                    return
                }
                Text("Keep the belt stopped and the deck clear during setup.")
                Text("Generate Report checks stock services and includes raw speed and incline when available.")
            }
            Machine.CAESAR, Machine.PHOENIX -> {
                val action = ControllerProbe.action(controller).substringAfterLast('.')
                Text("Generate Report checks one $action callback. Leave USB permissions and Peloton services unchanged.")
            }
            else -> Text("Generate Report checks installed services and USB access. No equipment commands are sent.")
        }
        if (state.useAfferFree) {
            Detail("Prefer AfferFree is saved. Both selections use the same read-only check.")
            var confirm by remember { mutableStateOf(false) }
            OutlinedButton({ confirm = true }, actionSize, enabled = enabled) { Text("Use automatic") }
            if (confirm) ConfirmServiceChange(BikeServiceChoice.Automatic, state.saved, onCancel = { confirm = false },
                diagnostic = true) { confirm = false; onChoose(BikeServiceChoice.Automatic) }
        }
        return
    }
    val afferFree = state.useAfferFree || status?.provider?.afferFree == true
    val pausedFor = if (afferFree) "AfferFree" else status?.provider?.takeIf {
        it == EquipmentProvider.SensorData || it == EquipmentProvider.Metrics
    }?.label
    val dedicatedReader = isTread || controller == Machine.FLATIRON
    val scansPaused = preview || pausedFor != null || dedicatedReader
    var pending by remember(enabled, afferFree) { mutableStateOf<BikeServiceChoice?>(null) }
    var details by remember(state.scanning) { mutableStateOf(false) }
    val verified = remember(state.results) { state.results.filter { it.profile != null } }

    // Scan once per visit, including when a previous visit is still finishing cancellation.
    // Resuming from the document picker and updating live telemetry are not new visits.
    var requested by remember { mutableStateOf(false) }
    SensorPickerScanEffect(!scansPaused && !changing && (requested || !state.scanning)) { visible ->
        if (visible && !requested) {
            requested = true
            onScan()
        } else if (!visible && requested && state.scanning) {
            onCancel()
        }
    }

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (controller == Machine.FLATIRON) {
            Text("FlatIron · read-only", fontWeight = FontWeight.Bold)
            Text("Cadence, power and resistance are available. Brake and power meter calibration are disabled.")
        }
        CurrentService(state, status, preview, changing, enabled, afferFree) { pending = it }
        if (!preview && status?.usbPermissionFor != null) {
            ServiceRow("USB access needed", "Grant access only to your equipment or its dedicated Bike adapter.") {
                Button(onRequestAccess, actionSize, enabled = enabled) { Text("Request USB access") }
            }
        }

        ServiceRow("AfferFree", "An open-source alternative to Affernet, Peloton’s service for bike data.") {
            if (!state.useAfferFree) {
                OutlinedButton({ pending = BikeServiceChoice.AfferFree }, actionSize, enabled = enabled) {
                    Text(if (afferFree) "Prefer AfferFree" else "Use AfferFree")
                }
            }
        }
        if (!preview && state.useAfferFree && !dedicatedReader) state.saved?.let { saved ->
            ServiceRow("Saved service", "${saved.protocol.label}  ·  ${saved.endpoint.packageName}") {
                OutlinedButton({ pending = BikeServiceChoice.RestoreSaved }, actionSize, enabled = enabled) {
                    Text("Restore saved service")
                }
            }
        }
        Divider()

        val summary = when {
            preview -> "Exit model emulation to change services or scan."
            isTread -> "Tread uses a dedicated reader. Bike service scans are disabled."
            controller == Machine.FLATIRON -> "FlatIron uses a dedicated reader. Bike service scans are disabled."
            pausedFor != null -> "Service scans are paused while $pausedFor is in use."
            else -> state.message.ifBlank { "Checking installed services…" }
        }
        ServiceRow("Bike services", summary) {
            if (state.scanning) {
                OutlinedButton(onCancel, actionSize) { Text("Cancel scan") }
            } else if (!dedicatedReader && state.reportAvailable) {
                OutlinedButton(onExport, actionSize, enabled = !changing) {
                    Text(if (scansPaused) "Export last report" else "Export report")
                }
            }
        }
        if (state.scanning) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (!scansPaused && verified.isNotEmpty()) {
            Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(10.dp), color = inset) {
                Column(Modifier.padding(vertical = 4.dp)) {
                    verified.forEachIndexed { index, result ->
                        if (index > 0) Divider(Modifier.padding(horizontal = 12.dp))
                        val duplicate = verified.any { other ->
                            other !== result && other.protocol == result.protocol && other.endpoint.packageName == result.endpoint.packageName
                        }
                        VerifiedService(result, duplicate, status, enabled) { pending = BikeServiceChoice.Verified(result) }
                    }
                }
            }
        }

        val hasDetails = !dedicatedReader && !state.scanning &&
            (state.serviceCount > 0 || state.results.isNotEmpty() || state.notes.isNotEmpty())
        Row(Modifier.fillMaxWidth().padding(end = 12.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (hasDetails) {
                TextButton({ details = !details }) {
                    Text(if (details) "Hide scan details" else "Scan details")
                    Icon(if (details) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown, null)
                }
            }
            Spacer(Modifier.weight(1f))
            Detail("${if (isTread) "Tread" else "Bike"}  ·  Model ${Build.MODEL}  ·  Android ${Build.VERSION.RELEASE}")
        }
        if (hasDetails && details) ScanDetails(state)
    }

    pending?.let { choice ->
        ConfirmServiceChange(choice, state.saved, onCancel = { pending = null }) {
            pending = null
            onChoose(choice)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CurrentService(
    state: BikeDiscoveryState, status: EquipmentStatus?, preview: Boolean, changing: Boolean,
    enabled: Boolean, afferFree: Boolean, onChoose: (BikeServiceChoice) -> Unit,
) {
    val mode = when {
        preview -> "Model emulation"
        state.useAfferFree -> "AfferFree only"
        state.selected != null -> "Manual selection · Readings only"
        else -> "Automatic selection"
    }
    val live = !preview && !changing && status?.connected == true
    val name = when {
        changing -> "Restarting Grupetto…"
        preview -> "Simulated data"
        else -> status?.provider?.label ?: state.selected?.protocol?.label ?: "No service connected"
    }
    Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(10.dp), color = inset) {
        ServiceLine(Modifier.padding(horizontal = 12.dp, vertical = 8.dp), info = {
            Detail("Current service  ·  $mode")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(name, fontSize = 21.sp, lineHeight = 27.sp, fontWeight = FontWeight.Bold)
                if (live) Row(Modifier.align(Alignment.CenterVertically), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Icon(Icons.Default.CheckCircle, null, tint = connected, modifier = Modifier.size(18.dp))
                    Text("Connected", color = connected, fontWeight = FontWeight.SemiBold)
                }
            }
            if (!preview && !changing) {
                state.selected?.let { Detail(it.endpoint.packageName) }
                if (!live && status != null) Detail(status.message.removePrefix("$name · "))
            }
        }) {
            if (!preview && (state.selected != null || afferFree)) {
                Button({ onChoose(BikeServiceChoice.Automatic) }, actionSize, enabled = enabled) {
                    Text(if (afferFree && !state.useAfferFree) "Retry automatic" else "Use automatic")
                }
            }
        }
    }
}

@Composable
private fun ServiceRow(title: String, description: String, action: @Composable () -> Unit) {
    ServiceLine(Modifier.padding(horizontal = 12.dp).heightIn(min = 48.dp), info = {
        Text(title, fontWeight = FontWeight.SemiBold)
        Detail(description)
    }, action = action)
}

@Composable
private fun ServiceLine(modifier: Modifier, info: @Composable () -> Unit, action: @Composable () -> Unit) {
    BoxWithConstraints(modifier.fillMaxWidth()) {
        if (maxWidth < 460.dp * LocalDensity.current.fontScale) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) { info(); action() }
        } else {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Column(Modifier.weight(1f)) { info() }
                action()
            }
        }
    }
}

@Composable
private fun Detail(text: String) {
    Text(text, color = secondary, fontSize = 14.sp, lineHeight = 19.sp)
}

@Composable
private fun VerifiedService(
    result: BikeProbeResult, duplicate: Boolean, status: EquipmentStatus?, enabled: Boolean, onUse: () -> Unit,
) {
    val sample = result.sample ?: return
    val endpoint = result.endpoint
    val identity = if (duplicate) endpoint.description() else endpoint.packageName
    val label = "${result.protocol?.label}  ·  $identity"
    val current = status?.connected == true && endpoint.sameBindingAs(status.profile?.endpoint)
    fun Float.display() = toString().removeSuffix(".0")
    ServiceRow(label, "${sample.watts.display()} W  ·  ${sample.rpm.display()} rpm  ·  ${sample.resistance.display()}% resistance") {
        if (current) Box(actionSize, contentAlignment = Alignment.Center) {
            Text("In use", color = connected, fontWeight = FontWeight.SemiBold)
        } else TextButton(onUse, actionSize.semantics { contentDescription = "Use $label" }, enabled = enabled) {
            Text("Use service")
        }
    }
}

private fun BikeServiceEndpoint.description() =
    listOfNotNull(packageName, className.substringAfterLast('.'), action?.takeUnless { action ->
        BikeProtocol.entries.any { it.action == action }
    }).joinToString(" · ")

@Composable
private fun ScanDetails(state: BikeDiscoveryState) {
    Divider()
    Detail("${state.serviceCount} installed services · ${state.results.size} connections checked")
    state.results.forEach { result ->
        Column {
            Text(result.endpoint.component, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
            result.endpoint.action?.let { Detail(it) }
            Detail(result.outcome)
        }
    }
    state.notes.forEach { Detail(it) }
}

@Composable
private fun ConfirmServiceChange(
    choice: BikeServiceChoice, saved: BikeServiceProfile?, onCancel: () -> Unit, diagnostic: Boolean = false,
    aurora: Boolean = false, onConfirm: () -> Unit,
) {
    val profile = when (choice) {
        is BikeServiceChoice.Verified -> choice.result.profile
        BikeServiceChoice.RestoreSaved -> saved
        else -> null
    }
    AlertDialog(
        onDismissRequest = onCancel, modifier = Modifier.widthIn(max = 520.dp).greyscale(),
        properties = DialogProperties(usePlatformDefaultWidth = false),
        title = { Text(when (choice) {
            BikeServiceChoice.Automatic -> "Use automatic selection?"
            BikeServiceChoice.AfferFree -> "Use AfferFree?"
            else -> "Use ${profile?.protocol?.label}?"
        }) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                when (choice) {
                    BikeServiceChoice.Automatic -> Text(if (aurora) "Grupetto can use Tread+ USB, Affernet, MetricsService or installed AfferFree. Keep the belt stopped during setup."
                        else if (diagnostic) "Grupetto will clear your saved reader preference. Diagnostics will stay available."
                        else if (saved == null) "Grupetto will try Peloton’s services first."
                        else "Grupetto will forget your saved service and try Peloton’s services first.")
                    BikeServiceChoice.AfferFree -> Text(if (aurora)
                        "Grupetto will try the installed app first. On a G700, USB takeover can stop Affernet and request zero belt speed."
                        else "Grupetto will try installed AfferFree, then the built-in version. On the original Bike, it may stop Affernet if sensor readings time out.")
                    else -> {
                        profile?.let { Text(it.endpoint.description()) }
                        Text("This service provides readings only. Trainer control and calibration are unavailable.")
                    }
                }
                Text(if (profile == null) "Grupetto will restart, stopping the overlay and trainer control."
                    else "Grupetto will stop the overlay and restart.")
            }
        },
        dismissButton = { TextButton(onCancel) { Text("Cancel") } },
        confirmButton = { Button(onConfirm) { Text("Switch & restart") } },
    )
}
