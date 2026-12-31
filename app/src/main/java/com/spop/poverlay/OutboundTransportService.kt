package com.spop.poverlay

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.spop.poverlay.overlay.OverlayService
import com.spop.poverlay.sensor.heartrate.HeartRateManager
import com.spop.poverlay.util.LifecycleEnabledService
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Foreground service that keeps outbound bike transports (BLE FTMS, DirCon, ANT+) alive when the
 * rider runs Grupetto without showing the metrics overlay.
 *
 * Without a foreground service, Android drops the process into the cached background bucket
 * (adj 900+) once MainActivity leaves foreground and kills it after ~5 minutes for background CPU
 * usage, disconnecting connected watches and training apps. When [OverlayService] is active it
 * already owns foreground priority, the wake lock, and on-screen status, so this service steps
 * aside to avoid duplicate notifications or clutter.
 */
class OutboundTransportService : LifecycleEnabledService() {

    companion object {
        private const val NotificationId = 2034
        private const val ChannelId = "transport"
        private const val WakeLockTimeoutMs = 15 * 60_000L
        private const val WakeLockRenewIntervalMs = 10 * 60_000L

        @Volatile private var isRunning = false

        internal fun shouldRun(
            bleActive: Boolean,
            dirConEnabled: Boolean,
            antActive: Boolean,
            overlayRunning: Boolean,
            isEmulated: Boolean,
            isQuitting: Boolean = false,
        ): Boolean = !isQuitting && !isEmulated && !overlayRunning && (bleActive || dirConEnabled || antActive)

        internal fun notificationText(
            bleActive: Boolean,
            dirConEnabled: Boolean,
            antActive: Boolean,
        ): String {
            val active = buildList {
                if (bleActive) add("BLE")
                if (dirConEnabled) add("DirCon")
                if (antActive) add("ANT+")
            }
            return if (active.isEmpty()) {
                "Broadcasting bike sensors · Tap to open"
            } else {
                "${active.joinToString(" · ")} active · Tap to open"
            }
        }

        /** Permissions needed to advertise/serve outbound BLE GATT (does not require scan). */
        fun hasOutboundBlePermissions(context: Context): Boolean {
            val hasBaseBluetooth = ContextCompat.checkSelfPermission(
                context,
                android.Manifest.permission.BLUETOOTH
            ) == PackageManager.PERMISSION_GRANTED
            val hasBluetoothAdmin = ContextCompat.checkSelfPermission(
                context,
                android.Manifest.permission.BLUETOOTH_ADMIN
            ) == PackageManager.PERMISSION_GRANTED
            val hasFineLocation = ContextCompat.checkSelfPermission(
                context,
                android.Manifest.permission.ACCESS_FINE_LOCATION
            ) == PackageManager.PERMISSION_GRANTED
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val hasAdvertise = ContextCompat.checkSelfPermission(
                    context,
                    android.Manifest.permission.BLUETOOTH_ADVERTISE
                ) == PackageManager.PERMISSION_GRANTED
                val hasConnect = ContextCompat.checkSelfPermission(
                    context,
                    android.Manifest.permission.BLUETOOTH_CONNECT
                ) == PackageManager.PERMISSION_GRANTED
                return hasBaseBluetooth && hasBluetoothAdmin && hasFineLocation && hasAdvertise && hasConnect
            }
            return hasBaseBluetooth && hasBluetoothAdmin && hasFineLocation
        }

        fun sync(
            context: Context,
            bleActive: Boolean,
            dirConEnabled: Boolean,
            antActive: Boolean,
            overlayRunning: Boolean = OverlayService.isRunning.value,
            isEmulated: Boolean = (context.applicationContext as? GrupettoApplication)?.emulatedModel != null,
            isQuitting: Boolean = false,
        ) {
            if (shouldRun(bleActive, dirConEnabled, antActive, overlayRunning, isEmulated, isQuitting)) {
                val appContext = context.applicationContext
                val serviceIntent = Intent(appContext, OutboundTransportService::class.java)
                tryForeground({ logDenial("request", it) }) {
                    ContextCompat.startForegroundService(appContext, serviceIntent)
                }
            } else {
                stopIfRunning(context)
            }
        }

        // Stopping a pending foreground launch before promotion can crash the process.
        // The pending service checks the overlay and preferences in onStartCommand itself.
        internal fun stopIfRunning(context: Context) {
            if (isRunning) context.stopService(Intent(context, OutboundTransportService::class.java))
        }

        // Android can reject either the launch request or the later promotion in the service.
        // ForegroundServiceStartNotAllowedException extends IllegalStateException on API 31+.
        private inline fun tryForeground(onDenied: (RuntimeException) -> Unit, start: () -> Unit): Boolean {
            try {
                start()
                return true
            } catch (e: IllegalStateException) {
                onDenied(e)
            } catch (e: SecurityException) {
                onDenied(e)
            }
            return false
        }

        private fun logDenial(stage: String, error: RuntimeException) {
            // Release builds have no Timber tree. Keep the cause in logcat for device diagnostics.
            Log.e(
                "OutboundTransport",
                "Foreground service $stage denied. Reopen Grupetto to retry background broadcasting.",
                error,
            )
        }
    }

    internal class ForegroundNotification(
        private val post: (String) -> Unit,
        private val onDenied: (RuntimeException) -> Unit,
    ) {
        private var text: String? = null
        private var denied = false

        fun ensure(next: String): Boolean {
            // A queued onStartCommand can still arrive after stopSelf() in onCreate.
            if (denied) return false
            if (next == text) return true
            return tryForeground({
                denied = true
                onDenied(it)
            }) {
                post(next)
                text = next
            }
        }
    }

    private val foreground = ForegroundNotification(::postForegroundNotification) { error ->
        logDenial("promotion", error)
        // The application owns live DirCon sessions. Stop only this foreground service.
        stopSelf()
    }
    private var wakeLock: PowerManager.WakeLock? = null
    private var wakeLockRenewJob: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        if ((application as GrupettoApplication).sensorInterface.diagnosticsOnly) {
            stopSelf()
            return
        }
        val notifications = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            notifications.createNotificationChannel(
                NotificationChannel(ChannelId, "Bike broadcast", NotificationManager.IMPORTANCE_LOW).apply {
                    enableVibration(false)
                }
            )
        }
        if (!foreground.ensure(readDesiredTransportState().text)) return
        isRunning = true
        val app = application as GrupettoApplication
        if (app.emulatedModel == null) {
            // Ensure inbound BLE HR straps and external power meters reconnect if Android
            // restarts this START_STICKY service in a fresh process without MainActivity/OverlayService.
            HeartRateManager.start(this)
            app.powerMeterManager.start()
        }
        acquireWakeLock()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val app = application as GrupettoApplication
        if (app.sensorInterface.diagnosticsOnly) return START_NOT_STICKY
        val state = readDesiredTransportState()
        if (!shouldRun(
                bleActive = state.bleActive,
                dirConEnabled = state.dirConEnabled,
                antActive = state.antActive,
                overlayRunning = OverlayService.isRunning.value,
                isEmulated = app.emulatedModel != null,
            )
        ) {
            stopSelf()
            return START_NOT_STICKY
        }

        if (!foreground.ensure(state.text)) return START_NOT_STICKY

        // Keep transports active if Android restarts this service via START_STICKY without
        // tearing down live DirCon clients when BLE is off or unavailable.
        app.bleServer.syncTransports(bleEnabled = state.bleActive, dirConEnabled = state.dirConEnabled)
        if (state.antActive) app.antPlusServer.start() else app.antPlusServer.stop()

        // Don't hold a foreground service or wake lock if Bluetooth/ANT+ could not actually start.
        if (!app.bleServer.hasActiveTransport && !state.antActive) {
            stopSelf()
            return START_NOT_STICKY
        }

        return START_STICKY
    }

    private fun postForegroundNotification(text: String) {
        val notification = buildNotification(text)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NotificationId,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            )
        } else {
            startForeground(NotificationId, notification)
        }
    }

    override fun onDestroy() {
        isRunning = false
        wakeLockRenewJob?.cancel()
        wakeLockRenewJob = null
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        super.onDestroy()
    }

    private data class DesiredTransportState(
        val bleActive: Boolean,
        val dirConEnabled: Boolean,
        val antActive: Boolean,
    ) {
        val text get() = notificationText(bleActive, dirConEnabled, antActive)
    }

    private fun readDesiredTransportState(): DesiredTransportState {
        val app = application as GrupettoApplication
        val prefs = getSharedPreferences(ConfigurationRepository.SharedPrefsName, MODE_PRIVATE)
        val bleEnabled = prefs.getBoolean(ConfigurationRepository.Preferences.BleTxEnabled.key, true)
        val dirConEnabled = prefs.getBoolean(ConfigurationRepository.Preferences.DirConEnabled.key, true)
        val antEnabled = app.antPlusServer.isSupported &&
            prefs.getBoolean(ConfigurationRepository.Preferences.AntPlusTxEnabled.key, false)
        return DesiredTransportState(
            bleActive = bleEnabled && hasOutboundBlePermissions(this),
            dirConEnabled = dirConEnabled,
            antActive = antEnabled,
        )
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = ContextCompat.getSystemService(this, PowerManager::class.java) ?: return
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Grupetto:TransportWakelock").apply {
            setReferenceCounted(false)
            acquire(WakeLockTimeoutMs)
        }
        wakeLockRenewJob?.cancel()
        wakeLockRenewJob = lifecycleScope.launch {
            while (isActive) {
                delay(WakeLockRenewIntervalMs)
                wakeLock?.let { if (it.isHeld) it.acquire(WakeLockTimeoutMs) }
            }
        }
    }

    private fun buildNotification(text: String): Notification {
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_SINGLE_TOP or
                Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
        }
        val pendingFlags = PendingIntent.FLAG_UPDATE_CURRENT or
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0
        val pending = PendingIntent.getActivity(this, NotificationId, intent, pendingFlags)
        return NotificationCompat.Builder(this, ChannelId)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("${getString(R.string.app_name)} · Sensor bridge")
            .setContentText(text)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setContentIntent(pending)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .build()
    }
}
