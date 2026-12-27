package com.spop.poverlay.sensor.discovery

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.UserManager
import com.spop.poverlay.BuildConfig
import com.spop.poverlay.GrupettoApplication
import com.spop.poverlay.sensor.SensorSelection
import com.spop.poverlay.sensor.interfaces.EquipmentProvider
import com.spop.poverlay.sensor.interfaces.EquipmentStatus
import com.spop.poverlay.sensor.interfaces.directMachine
import com.spop.poverlay.sensor.interfaces.installedAfferFree
import com.spop.poverlay.sensor.metrics.WorkoutMetrics
import com.spop.poverlay.sensor.metrics.TreadMetricsResult
import com.spop.poverlay.sensor.metrics.diagnoseTreadMetrics
import com.spop.poverlay.sensor.recentBikeMessages
import com.spop.poverlay.sensor.safeBikeReason
import com.spop.poverlay.sensor.tread.SERVICE_ACTION as PRISM_ACTION
import com.spop.poverlay.sensor.v1new.V1BikeService
import com.spop.poverlay.sensor.v1new.V1ServiceCandidate
import com.spop.poverlay.sensor.v1new.discoverV1BikeServices
import com.spop.poverlay.sensor.v1new.selectV1BikeServices
import com.spop.poverlay.util.readPelotonPlatform
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.runInterruptible
import org.afferfree.ControllerProbe
import org.afferfree.Machine
import org.afferfree.attachedMachine
import org.afferfree.sensorDataAvailable

/** Frozen at the button press. The photo shows the most relevant services and latest events.
 * Copy includes the remaining rows and unabridged service identifiers. */
internal data class BikeReport(
    val time: String,
    val status: String,
    val connected: Boolean,
    val device: List<Pair<String, String>>,
    val checks: List<Pair<String, String>>,
    val services: List<String>,
    val messages: List<String>,
    val details: String,
    val treadPlus: Boolean = false,
    val controller: Machine? = null,
) {
    val machine get() = controller?.label ?: if (treadPlus) "Tread+" else "Bike"
    val logTitle get() = if (treadPlus || controller?.diagnosticsOnly() == true) "Read-only checks" else "Recent sensor log"
    val version get() = "Grupetto ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) · ${BuildConfig.BUILD_TYPE}"

    fun text() = buildString {
        appendLine("$version · $time")
        appendLine(status)
        for ((label, value) in device + checks) appendLine("$label: $value")
        appendLine("$machine services")
        services.forEach { appendLine(it) }
        appendLine(logTitle)
        messages.forEach { appendLine(it) }
        append(details)
    }
}

private const val SENSOR_PACKAGE = "com.peloton.service.SensorData"
private const val AFFERNET_PACKAGE = "com.onepeloton.affernetservice"
private const val AURORA_ACTION = "$AFFERNET_PACKAGE.IAuroraInterface"
private const val STANDALONE = "org.afferfree"
private val bikeNames = Regex("affernet|afferfree|sensor|metric|bike|cycling|cadence|workout|serial|titan|prism", RegexOption.IGNORE_CASE)
private val invalidChars = Regex("[^a-zA-Z0-9_.$/: +-]")
private fun String.identifier() = take(180).replace(invalidChars, "?")
private fun String.pelotonPackage() = startsWith("com.peloton.") || startsWith("com.onepeloton.")

private fun InstalledBikeService.contracts() = BikeProtocol.entries.filter { protocol ->
    actions.any { it.name == protocol.action }
}

private fun InstalledBikeService.isWorkoutMetrics() = packageName == WorkoutMetrics.PACKAGE_NAME &&
    (actions.any { it.name == WorkoutMetrics.ACTION } || className == "com.onepeloton.workoutservices.metrics.MetricsService")

internal fun reportServices(inventory: BikeServiceInventory, state: BikeDiscoveryState): List<InstalledBikeService> {
    val probed = state.results.filter { it.protocol != null }.map { it.endpoint.component }.toSet()
    return inventory.services.filter { service ->
        service.packageName == STANDALONE || service.component in probed ||
            service.component == state.selected?.endpoint?.component || service.contracts().isNotEmpty() ||
            service.packageName.pelotonPackage() &&
                (bikeNames.containsMatchIn(service.component) || service.actions.any { bikeNames.containsMatchIn(it.name) })
    }.sortedWith(compareBy<InstalledBikeService> {
        when {
            it.packageName == SENSOR_PACKAGE && it.className == "com.peloton.sensor.SensorService" -> -1
            it.isWorkoutMetrics() -> 0
            it.component == state.selected?.endpoint?.component || it.component in probed -> 1
            it.contracts().isNotEmpty() || it.packageName == AFFERNET_PACKAGE -> 2
            it.packageName == STANDALONE || bikeNames.containsMatchIn(it.className) -> 3
            it.running -> 4
            else -> 5
        }
    }.thenByDescending { it.accessible }.thenBy { it.component })
}

internal fun InstalledBikeService.reportLine(treadPlus: Boolean = false): String {
    val name = className.substringAfterLast('.').identifier()
    val pkg = packageName.removePrefix("com.onepeloton.").removePrefix("com.peloton.").identifier()
    val labels = if (treadPlus) emptyList() else contracts().map {
        when (it) {
            BikeProtocol.AffernetV1 -> "V1"
            BikeProtocol.AffernetBikePlus -> "Bike+"
            BikeProtocol.SensorData -> if (actions.any { a -> a.name == it.action && SENSOR_DATA_BIKE_CATEGORY in a.categories })
                "BIKE" else "SensorData"
        }
    }
    val flags = buildList {
        if (!enabled) add("disabled")
        if (!exported) add("private")
        if (!permissionGranted) add("denied")
        if (accessible) add("accessible")
        if (running) add("running")
    }
    return listOf("$pkg/$name", flags.joinToString(", "), labels.joinToString("/"), version.substringBefore(" (").identifier())
        .filter { it.isNotEmpty() }.joinToString(" · ")
}

internal fun EquipmentStatus?.summary(diagnostic: Machine? = null): String {
    if (diagnostic != null && !(diagnostic == Machine.AURORA && this?.controller == diagnostic && connected)) {
        return EquipmentStatus.diagnostics(diagnostic).message
    }
    if (this == null) return "No active equipment reader"
    val source = provider?.label ?: profile?.protocol?.label
    return when {
        connected -> message
        message.startsWith("Connecting to ") -> message
        message.startsWith("Selected service unavailable:") -> "Selected service · ${safeBikeReason(message.substringAfter(": "))}"
        else -> listOfNotNull(source, safeBikeReason(message.substringAfter(" · "))).joinToString(" · ")
    }
}

private fun Boolean.yn() = if (this) "yes" else "no"

private fun checked(read: () -> String): String = try {
    read()
} catch (e: Exception) {
    if (e is CancellationException) throw e
    "unknown (${e.javaClass.simpleName})"
}

private fun Context.version(pkg: String) = checked {
    try {
        @Suppress("DEPRECATION")
        packageManager.getPackageInfo(pkg, 0).versionName?.identifier() ?: "installed"
    } catch (_: PackageManager.NameNotFoundException) {
        "not visible"
    }
}

private fun Context.pelotonHome() = checked {
    val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
    val pkg = packageManager.resolveActivity(home, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.packageName
    if (pkg != null && pkg.pelotonPackage()) "${pkg.identifier()} · ${version(pkg)}" else "not detected"
}

private fun Context.usbSummary(treadPlus: Boolean = false) = checked {
    val usb = getSystemService(Context.USB_SERVICE) as? UsbManager ?: return@checked "host unavailable"
    usb.deviceList.values.sortedBy { Machine.usb(it.vendorId, it.productId) == Machine.NONE }.joinToString(", ") {
        val type = Machine.usb(it.vendorId, it.productId)
        val prefix = when {
            treadPlus && it.vendorId == 0x0403 -> "FTDI "
            treadPlus || type == Machine.NONE -> ""
            else -> "${type.label} "
        }
        val id = "%04X:%04X".format(Locale.US, it.vendorId, it.productId)
        "$prefix$id ${if (usb.hasPermission(it)) "granted" else "no grant"}"
    }.ifEmpty { "No devices detected" }
}

private fun Context.grant(permission: String) = checked {
    (packageManager.checkPermission(permission, packageName) == PackageManager.PERMISSION_GRANTED).yn()
}

/** Only the stock package can supply evidence for these two independent interfaces. */
internal fun treadServiceChecks(
    inventory: BikeServiceInventory?,
    metrics: TreadMetricsResult,
    resolve: (String) -> String? = { null },
): List<Pair<String, String>> {
    val stock = inventory?.services.orEmpty().filter { it.packageName == AFFERNET_PACKAGE }
    val unknown = stock.isEmpty() || inventory?.notes?.any {
        it.startsWith("Manifest actions unavailable for $AFFERNET_PACKAGE:") ||
            it.startsWith("Installed-service inventory capped")
    } == true
    fun visibility(action: String): String {
        val matches = stock.filter { it.actions.any { filter -> filter.name == action } }
        return when {
            matches.any { it.accessible } -> "visible · accessible"
            matches.isNotEmpty() -> "visible · blocked"
            unknown -> resolve(action) ?: "unknown"
            else -> "not seen"
        }
    }
    return listOf(
        "IAuroraInterface" to visibility(AURORA_ACTION),
        "ITreadInterface" to visibility(PRISM_ACTION),
        "Observation" to metrics.outcome,
        "Tread map" to if (metrics.fields == null) "not observed" else "metrics_tread_map",
        "speed.current" to (metrics.fields?.speed ?: "—"),
        "incline.current" to (metrics.fields?.incline ?: "—"),
    )
}

/** Package-scoped fallback when the full inventory timed out or the stock manifest was unreadable. */
private fun Context.resolveStockAction(action: String): String? {
    val info = try {
        packageManager.resolveService(Intent(action).setPackage(AFFERNET_PACKAGE), 0)?.serviceInfo
    } catch (_: SecurityException) {
        null
    } ?: return null
    if (info.packageName != AFFERNET_PACKAGE) return null
    val allowed = info.enabled && info.exported && (info.permission == null ||
        packageManager.checkPermission(info.permission, packageName) == PackageManager.PERMISSION_GRANTED)
    return if (allowed) "resolved · accessible" else "resolved · blocked"
}

internal suspend fun GrupettoApplication.generateBikeReport(
    status: EquipmentStatus?, readings: String, selection: SensorSelection = sensorSelection,
): BikeReport {
    val state = bikeServiceDiscovery.state.value
    val paused = bikeServiceDiscovery.scansPaused
    val metricsResult = equipment?.metricsResult ?: "Not tried"
    val captured = if (selection == SensorSelection.TreadPlus && emulatedModel == null) equipment?.auroraSnapshot() else null
    val now = Date()
    return withContext(Dispatchers.IO) {
        val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(now)
        val preview = emulatedModel?.label
        val controller = if (preview != null) null else when (selection) {
            SensorSelection.Tread -> Machine.TREAD
            SensorSelection.FlatIron -> Machine.FLATIRON
            else -> selection.diagnostic
        }
        val diagnostic = controller?.takeIf { it.diagnosticsOnly() }
        val aurora = diagnostic == Machine.AURORA
        val action = when (controller) {
            Machine.TREAD -> PRISM_ACTION
            Machine.FLATIRON -> BikeProtocol.AffernetBikePlus.action
            else -> diagnostic?.let { ControllerProbe.action(it) }
        }
        val mode = when {
            preview != null -> "Preview · $preview"
            state.useAfferFree -> "Prefer AfferFree"
            state.selected != null && selection.acceptsBikeProfile -> "Manual · ${state.selected?.protocol?.label}"
            else -> "Automatic"
        }
        val scan = when {
            preview != null -> "Preview"
            controller != null -> "Dedicated reader"
            state.scanning -> "In progress"
            state.useAfferFree || paused -> "Paused for reader"
            state.message.isEmpty() -> "Not run"
            state.message.startsWith("Scan failed") -> "Failed"
            state.message.startsWith("Scan timed out") -> "Timed out"
            state.message.startsWith("Scan cancelled") -> "Cancelled"
            else -> "Last scan"
        }
        val platformNow = readPelotonPlatform(this@generateBikeReport)
        fun platformName(value: String?) = value?.takeUnless { it.isBlank() } ?: "missing"
        val platformText = if (platform == platformNow) platformName(platform) else
            "${platformName(platform)} at start → ${platformName(platformNow)} now"
        val unlocked = checked {
            if (Build.VERSION.SDK_INT < 24 || getSystemService(UserManager::class.java).isUserUnlocked)
                "unlocked" else "locked"
        }
        val device = listOf(
            "Tablet" to "${Build.BRAND} ${Build.MODEL} · ${Build.DEVICE}",
            "Hardware" to listOf(Build.PRODUCT, Build.HARDWARE, Build.BOARD).distinct().joinToString(" · "),
            "Android" to "${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}) · $unlocked",
            "Build" to listOf(Build.ID, Build.VERSION.INCREMENTAL, Build.DISPLAY).distinct().joinToString(" · "),
            "Peloton UI" to pelotonHome(),
            "Platform" to platformText,
            "Detection" to when {
                aurora -> "Tread+ · Aurora"
                diagnostic == Machine.CAESAR -> "Row · Caesar"
                controller == Machine.FLATIRON -> "FlatIron · read-only"
                controller == Machine.TREAD -> "Tread · Prism"
                else -> selection.name + if (equipment?.probeV1 == true) " · V1 probe" else ""
            },
            "Selection" to mode,
            "Readings" to when {
                status?.treadMetrics == true -> captured?.callback ?: "No verified readings"
                status?.connected == true || preview != null -> readings
                else -> "No verified readings"
            },
        ) + if (diagnostic != null) listOf(
            "Reader" to if (aurora && status?.treadMetrics == true)
                "Read only · " + if (status.provider == EquipmentProvider.Installed) "AfferFree via MetricsService" else "MetricsService"
                else if (aurora && status?.auroraUsbStatus != null) "Tread+ USB · ${status.auroraUsbStatus}"
                else if (aurora && status?.localAuroraSteps == true) "Affernet · local adjustments require safety checks"
                else if (aurora && equipment?.liveAurora == true && status?.connected == true)
                "Read only · ${status.provider?.label ?: mode} · provisional mph · estimated power"
                else if (aurora && equipment?.liveAurora == true) "Waiting for live readings"
                else "Diagnostics only",
            "USB access" to "Grupetto grants shown below",
        ) else listOf(
            "USB" to usbSummary(),
            "Access" to "Sensor ${grant("onepeloton.permission.ACCESS_SENSOR_SERVICE")} · AfferFree ${grant("org.afferfree.permission.BIKE")}",
            "Scan" to if (controller != null || state.results.isEmpty()) scan else "$scan · ${state.results.count { it.profile != null }}/${state.results.size} verified",
        )
        fun lookup(probe: Boolean) = checked { sensorDataAvailable(this@generateBikeReport, probe)?.yn() ?: "n/a" }
        var matches = emptyList<V1ServiceCandidate>()
        val candidates = if (controller != null) "" else checked {
            matches = discoverV1BikeServices(this@generateBikeReport).filterNot { it.packageName == "$packageName.test" }
            val available = selectV1BikeServices(matches)
            val v1 = available.count { it.protocol == V1BikeService.Affernet }
            "$v1 V1 · ${available.size - v1} SensorData"
        }
        val standalone = checked {
            val endpoint = installedAfferFree(this@generateBikeReport)
            when {
                endpoint == null -> "no endpoint"
                aurora && !endpoint.auroraTelemetry -> "no Tread+ support"
                aurora && !endpoint.permissionGranted -> "Tread+ access denied"
                aurora -> "Tread+ capable"
                !endpoint.permissionGranted -> "installed · permission denied (update or reinstall Grupetto)"
                endpoint.managesAffernet -> "manages Affernet"
                else -> "available"
            }
        }
        var failure = "timed out"
        val inventory = try {
            withTimeoutOrNull(6_000) { bikeServiceDiscovery.passiveInventory() }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            failure = e.javaClass.simpleName
            null
        }
        val services = if (controller != null) inventory?.services.orEmpty().filter {
            it.packageName == AFFERNET_PACKAGE || it.isWorkoutMetrics() || it.packageName == STANDALONE
        }.sortedByDescending { it.actions.any { a -> a.name == action || (aurora && a.name == PRISM_ACTION) } }
        else inventory?.let { reportServices(it, state) }.orEmpty()
        val limited = inventory?.notes?.any {
            it.startsWith("Package visibility") || it.startsWith("Installed-service inventory capped")
        } == true
        // A report shares active telemetry, including the installed provider. A separate
        // diagnostic registration is only appropriate when there is no current reader.
        val messages = if (diagnostic != null) buildList {
            add("USB ${usbSummary(treadPlus = true)}")
            if (action != null) {
                val current = readPelotonPlatform(this@generateBikeReport)
                val detected = directMachine(current) { attachedMachine(this@generateBikeReport) }
                val observation = if (detected == diagnostic) runInterruptible {
                    if (captured != null) captured.callback ?: "Waiting for Tread+ readings"
                    else ControllerProbe.inspect(this@generateBikeReport, diagnostic)
                } else "Platform changed · skipped"
                add("Callback $observation")
            }
            captured?.let { add("Affernet ${it.affernet}") }
            captured?.usb?.let { add("Tread+ USB $it") }
            add(if (aurora) "Reader Compare units with the console. Use the physical stop for emergencies."
                else "Reader Diagnostics only. Leave USB permissions and Peloton services unchanged.")
        } else recentBikeMessages()
        val checks = if (controller != null) listOf(
            "Affernet" to version(AFFERNET_PACKAGE),
            "MetricsService" to "${version(WorkoutMetrics.PACKAGE_NAME)} · grant ${grant(WorkoutMetrics.PERMISSION)}",
            "AfferFree app" to "${version(STANDALONE)} · $standalone",
        ) + when {
            aurora -> treadServiceChecks(inventory, captured?.metrics
                ?: diagnoseTreadMetrics(this@generateBikeReport), ::resolveStockAction)
            action != null -> listOf(action.substringAfterLast('.') to (resolveStockAction(action) ?: "not visible"))
            else -> emptyList()
        } else listOf(
            "SensorData" to "${version(SENSOR_PACKAGE)} · component ${lookup(false)} · BIKE filter ${lookup(true)}",
            "Affernet" to "${version(AFFERNET_PACKAGE)} · eligible readers $candidates",
            "MetricsService" to "$metricsResult · grant ${grant(WorkoutMetrics.PERMISSION)} · ${version(WorkoutMetrics.PACKAGE_NAME)}",
            "AfferFree app" to "${version(STANDALONE)} · $standalone",
        )
        val inventoryCheck = listOf(
            "Inventory" to if (inventory == null) "Unavailable ($failure)" else
                "${services.size} related / ${inventory.services.size} ${if (limited) "limited" else "total"} · " +
                    "DUMP ${grant("android.permission.DUMP")} · READ_LOGS ${grant("android.permission.READ_LOGS")}",
        )
        // A failed full package listing must not hide providers Android resolved by intent.
        val rows = services.take(100).map { it.reportLine(controller != null) }.ifEmpty {
            matches.take(100).map {
                "${it.component.identifier()} · ${it.protocol} · ${if (it.accessible) "accessible" else "blocked"}"
            }
        }
        val details = buildString {
            appendLine("Product ${Build.PRODUCT} · hardware ${Build.HARDWARE} · board ${Build.BOARD}")
            if (controller == null) {
                state.selected?.let { appendLine("Selected ${it.endpoint.component.identifier()}") }
                status?.profile?.let { appendLine("Active ${it.endpoint.component.identifier()}") }
                for (result in state.results) {
                    val profile = result.profile ?: continue
                    appendLine("Scan verified ${profile.protocol.label} · ${profile.endpoint.component.identifier()}")
                }
            }
            for (service in services.take(100)) {
                appendLine("${service.component.identifier()} · permission ${service.permission?.identifier() ?: "none"}")
                val actions = if (controller != null) service.actions.sortedByDescending {
                    it.name == action || (aurora && it.name == PRISM_ACTION)
                } else service.actions
                for (entry in actions.take(12)) {
                    appendLine("  ${entry.name.identifier()} ${entry.categories.take(8).joinToString { it.identifier() }}")
                }
                if (length > 32_000) {
                    appendLine("Additional service details omitted")
                    break
                }
            }
        }
        val summary = preview?.let { "Simulated readings · $it" } ?: status.summary(diagnostic)
        BikeReport(time, summary, status?.connected == true, device, checks + inventoryCheck, rows, messages, details,
            aurora, controller)
    }
}
