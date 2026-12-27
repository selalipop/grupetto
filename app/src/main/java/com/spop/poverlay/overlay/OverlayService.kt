package com.spop.poverlay.overlay

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.WindowManager.LayoutParams
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.spop.poverlay.ConfigurationRepository
import com.spop.poverlay.GrupettoApplication
import com.spop.poverlay.sensor.heartrate.HeartRateManager
import com.spop.poverlay.MainActivity
import com.spop.poverlay.R

import com.spop.poverlay.sensor.CadenceWatchdog
import com.spop.poverlay.sensor.DeadSensorDetector
import com.spop.poverlay.ui.theme.LocalAppearance
import com.spop.poverlay.util.LifecycleEnabledService
import com.spop.poverlay.util.disableAnimations
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.minutes
import timber.log.Timber
import kotlin.math.roundToInt


class OverlayService : LifecycleEnabledService() {
    companion object {
        private const val DefaultOverlayFlags = (LayoutParams.FLAG_NOT_TOUCH_MODAL
                or LayoutParams.FLAG_NOT_FOCUSABLE
                or LayoutParams.FLAG_LAYOUT_NO_LIMITS)


        private const val OverlayServiceId = 2032
        private const val LegacyOverlayNotificationChannelId = "grupetto_overlay_service"
        private const val OverlayNotificationChannelId = "grupetto_overlay_service_silent"
        private const val WakeLockTimeoutMs = 15 * 60 * 1000L
        private const val WakeLockRenewIntervalMs = 10 * 60 * 1000L

        val OverlayHeightDp = 110.dp

        //Increases the size of the touch target during the hidden state
        const val HiddenTouchTargetMarginPx = 40

        //The percentage up or down a vertical drag must go before the overlay is relocated
        //Defined relative to the height of the screen
        const val VerticalMoveDragThreshold = .5f

        private val mutableIsRunning = MutableStateFlow(false)
        val isRunning = mutableIsRunning.asStateFlow()
        internal val configurationVisible = MutableStateFlow(false)
        internal val reportVisible = MutableStateFlow(false)

        /** Synchronously marks the overlay stopping so OutboundTransportService can take over without racing onDestroy. */
        internal fun markStopping() {
            mutableIsRunning.value = false
        }
    }

    private var wakeLock: PowerManager.WakeLock? = null
    private var wakeLockRefreshJob: Job? = null
    private var overlayView: View? = null
    private var touchTargetView: View? = null
    private var windowManager: WindowManager? = null
    private var dialog: OverlayDialogViewModel? = null
    private var shifterWindows: FixedShifterWindows? = null
    private val bleServer by lazy { (application as GrupettoApplication).bleServer }
    private val antPlusServer by lazy { (application as GrupettoApplication).antPlusServer }
    private val blePermissionsGranted = mutableStateOf(false)

    override fun onCreate() {
        super.onCreate()
        if ((application as GrupettoApplication).sensorInterface.diagnosticsOnly) {
            stopSelf()
            return
        }
        mutableIsRunning.value = true
        // OverlayService owns foreground priority and the wake lock while active; stop any
        // headless transport service so there is only one persistent notification.
        stopService(Intent(this, com.spop.poverlay.OutboundTransportService::class.java))
        val notification = prepareNotification(NotificationManagerCompat.from(this))
        val locationType = if (hasBackgroundLocationAccess()) ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION else 0
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                OverlayServiceId,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or
                        locationType
            )
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                OverlayServiceId,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or
                        locationType
            )
        } else {
            startForeground(OverlayServiceId, notification)
        }
        if ((application as GrupettoApplication).emulatedModel == null) HeartRateManager.start(this)
        if ((application as GrupettoApplication).emulatedModel == null)
            (application as GrupettoApplication).powerMeterManager.start()
        syncBackgroundExecutionGuards()
        buildDialog()
    }

    override fun onBind(intent: Intent?): IBinder? {
        return null
    }


    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if ((application as GrupettoApplication).sensorInterface.diagnosticsOnly) return START_NOT_STICKY
        Timber.i("overlay service received intent")
        syncBackgroundExecutionGuards()
        return START_STICKY
    }

    override fun onDestroy() {
        mutableIsRunning.value = false
        removeOverlayViews()
        releaseWakeLock()
        dialog = null
        super.onDestroy()
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        dialog?.onScreenSizeChanged(screenSize())
        shifterWindows?.refresh()
    }

    private fun screenSize() = Size(
        resources.displayMetrics.widthPixels.toFloat(),
        resources.displayMetrics.heightPixels.toFloat()
    )

    private fun buildDialog() {
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        windowManager = wm

        // Shared, Application-scoped sensor interface (also used by bleServer/antPlusServer) -
        // do not .stop() it here, its lifetime is the process lifetime.
        val app = application as GrupettoApplication
        val sensorInterface = app.sensorInterface
        val configurationRepository = ConfigurationRepository(applicationContext, this, app.configurationPreferencesName)

        val timerViewModel = OverlayTimerViewModel(
            configurationRepository,
            sensorInterface.power,
            this.coroutineContext,
        )

        val sensorViewModel = OverlaySensorViewModel(
            application,
            sensorInterface,
            DeadSensorDetector(sensorInterface, this.coroutineContext),
            timerViewModel,
            this.coroutineContext,
        )
        // Wire up timer to auto-start/pause based on movement
        timerViewModel.observeMovement(sensorViewModel.isMoving, sensorViewModel.sessionReset)

        val dialogViewModel = OverlayDialogViewModel(
            screenSize(),
            configurationRepository.overlayMinimized,
            configurationRepository.overlayHorizontalOffset,
            configurationRepository.overlayLocation,
            configurationRepository.overlaySideOffset
        )
        dialog = dialogViewModel

        // Initialize and start watchdog (always enabled)
        val watchdogThreshold = 30.minutes
        val watchdog = CadenceWatchdog(sensorInterface, this.coroutineContext, watchdogThreshold)
        watchdog.start()
        
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onDestroy(owner: LifecycleOwner) {
                watchdog.stop()
            }
        })
        
        // Handle watchdog restart trigger
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                watchdog.restartTriggered.collect {
                    Timber.w(
                        "Watchdog triggered restart - no movement detected for ${watchdogThreshold.inWholeMinutes} minutes"
                    )
                    restartToOverlay()
                }
            }
        }

        val layoutFlag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            LayoutParams.TYPE_SYSTEM_ALERT
        }


        val overlayParams = LayoutParams(
            LayoutParams.WRAP_CONTENT,
            LayoutParams.WRAP_CONTENT,
            layoutFlag,
            DefaultOverlayFlags,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = dialogViewModel.dialogLocation.value.gravity
            x = dialogViewModel.dialogOrigin.value.x.roundToInt()
            y = dialogViewModel.dialogOrigin.value.y.roundToInt()
            disableAnimations()
        }

        val touchTargetParams = LayoutParams().apply {
            copyFrom(overlayParams)
            disableAnimations()
        }

        val finishDrag = {
            dialogViewModel.onDragFinished()
            configurationRepository.setOverlayPosition(
                dialogViewModel.dialogOrigin.value.x,
                dialogViewModel.dialogLocation.value,
                dialogViewModel.sideOffset.takeIf { dialogViewModel.dialogLocation.value.isSide }
            )
        }
        touchTargetView = ComposeView(this).apply {
            lifecycleViaService()
            visibility = View.GONE
            setContent {
                Box(Modifier.fillMaxSize()
                    .then(overlayDragModifier(dialogViewModel, finishDrag))
                    .clickable(onClickLabel = "Expand") { configurationRepository.setOverlayMinimized(false) })
            }
        }

        overlayView = ComposeView(this).apply {
            lifecycleViaService()
            setViewCompositionStrategy(
                ViewCompositionStrategy
                    .DisposeOnLifecycleDestroyed(this@OverlayService)
            )
            setContent {
                val appearance = configurationRepository.appearance.collectAsState()
                CompositionLocalProvider(LocalAppearance provides appearance.value) {
                    Overlay(
                        sensorViewModel,
                        timerViewModel,
                        configurationRepository.overlayMinimized,
                        { configurationRepository.setOverlayMinimized(!configurationRepository.overlayMinimized.value) },
                        OverlayHeightDp,
                        dialogViewModel.dialogLocation.collectAsState(),
                        overlayDragModifier(dialogViewModel, finishDrag),
                        dialogViewModel::processHideProgress,
                        dialogViewModel::onOverlayLayout,
                        dialogViewModel::onTimerOverlayLayout,
                        ftpWattsFlow = configurationRepository.ftpWatts,
                        showPowerZonesWhenExpandedFlow = configurationRepository.showPowerZonesWhenExpanded,
                        statusChip = { bpm, hrConnected ->
                            if (!reportVisible.collectAsState().value) {
                                StatusChip(app, configurationRepository, blePermissionsGranted.value, bpm, hrConnected)
                            }
                        },
                    )
                }
            }
            isFocusable = false
            clipToPadding = false
            clipChildren = false
            clipToOutline = false
        }
        val overlay = overlayView!!
        val touchTarget = touchTargetView!!
        wm.addView(overlay, overlayParams)
        disableClipOnParents(overlay)

        wm.addView(touchTarget, touchTargetParams)
        if (sensorInterface.bikeControl?.supported == true) {
            shifterWindows = FixedShifterWindows(this, this, this, onShift = sensorViewModel::shift)
            lifecycleScope.launch {
                repeatOnLifecycle(Lifecycle.State.RESUMED) {
                    combine(sensorViewModel.bikeControlState, configurationRepository.showShifters,
                        configurationRepository.shifterInset, configurationVisible, configurationRepository.appearance
                    ) { control, enabled, inset, configuring, appearance ->
                        shifterWindows?.update(showRideShifters(control.connected, enabled, configuring), inset,
                            control.mode == com.spop.poverlay.control.ControlMode.Erg, appearance)
                    }.collect {}
                }
            }
        }
        //touchTarget.clipToPadding = false
        //Subscribe to Dialog view model and update views
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                combine(
                    dialogViewModel.dialogOrigin,
                    dialogViewModel.windowLayout,
                    dialogViewModel.partialOverlayFlags,
                    combine(dialogViewModel.touchTargetHeight, reportVisible) { height, hidden ->
                        height to hidden
                    },
                    dialogViewModel.minimizedDialogSizeParams
                ) { origin, layout, overlayFlags, (touchTargetHeight, hidden), (mWidth, mHeight) ->
                    if (layout.location != dialogViewModel.dialogLocation.value) return@combine
                    val gravity = layout.location.gravity
                    overlayParams.x = origin.x.roundToInt()
                    overlayParams.y = origin.y.roundToInt()
                    overlayParams.flags = DefaultOverlayFlags or overlayFlags
                    overlayParams.gravity = gravity
                    overlayParams.width = layout.width
                    touchTargetParams.x = origin.x.roundToInt()
                    touchTargetParams.y = origin.y.roundToInt()
                    touchTargetParams.gravity = gravity
                    touchTargetParams.width = mWidth
                    touchTargetParams.height = maxOf(touchTargetHeight.roundToInt(), mHeight)
                    val currentOverlay = overlayView
                    val currentTouchTarget = touchTargetView
                    if (currentOverlay == null || currentTouchTarget == null) {
                        Timber.d("Overlay views cleared before update; skipping layout application")
                        return@combine
                    }
                    currentOverlay.visibility = if (hidden) View.INVISIBLE else View.VISIBLE
                    currentTouchTarget.visibility = if (!hidden && touchTargetHeight > 0f){
                        View.VISIBLE
                    }else{
                        View.GONE
                    }
                    wm.updateViewLayout(currentOverlay, overlayParams)
                    if (touchTargetHeight > 0f) wm.updateViewLayout(currentTouchTarget, touchTargetParams)
                }.collect {}
            }
        }
    }

    private fun disableClipOnParents(v: View) {
        if (v.parent == null) {
            return
        }
        if (v is ViewGroup) {
            v.clipChildren = false
        }
        if (v.parent is View) {
            disableClipOnParents(v.parent as View)
        }
    }

    private fun restartToOverlay() {
        Timber.i("Restarting Grupetto to overlay due to watchdog trigger")
        
        // Stop the current service
        stopSelf()
        
        // Start the overlay service again
        val restartIntent = Intent(this, OverlayService::class.java)
        ContextCompat.startForegroundService(this, restartIntent)
        
        // Exit the process to ensure clean restart
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            Runtime.getRuntime().exit(0)
        }, 500)
    }

    private fun prepareNotification(notificationManager: NotificationManagerCompat): Notification {
        val channelId = OverlayNotificationChannelId

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            // Migrate existing installs off the legacy IMPORTANCE_DEFAULT channel so starting
            // the overlay never plays a notification sound or ducks media audio.
            runCatching { notificationManager.deleteNotificationChannel(LegacyOverlayNotificationChannelId) }
            if (notificationManager.getNotificationChannel(channelId) == null) {
                val name: CharSequence = getString(R.string.overlay_notification)
                val channel = NotificationChannel(
                    channelId,
                    name,
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    setSound(null, null)
                    enableVibration(false)
                }
                notificationManager.createNotificationChannel(channel)
            }
        }
        val notificationIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
        }

        val intentFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            notificationIntent,
            intentFlags
        )

        val notificationBuilder: NotificationCompat.Builder =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                NotificationCompat.Builder(this, channelId)
            } else {
                @Suppress("DEPRECATION")
                NotificationCompat.Builder(this)
            }

        notificationBuilder
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(getString(R.string.overlay_notification))
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setAutoCancel(true)
            .setContentIntent(pendingIntent)
        notificationBuilder.setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
        return notificationBuilder.build()
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = ContextCompat.getSystemService(this, PowerManager::class.java) ?: return
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Grupetto:OverlayWakelock").apply {
            setReferenceCounted(false)
            acquire(WakeLockTimeoutMs)
        }
        wakeLockRefreshJob?.cancel()
        wakeLockRefreshJob = lifecycleScope.launch {
            while (isActive) {
                delay(WakeLockRenewIntervalMs)
                wakeLock?.let {
                    if (it.isHeld) {
                        it.acquire(WakeLockTimeoutMs)
                    }
                }
            }
        }
    }

    private fun releaseWakeLock() {
        wakeLockRefreshJob?.cancel()
        wakeLockRefreshJob = null
        wakeLock?.let {
            if (it.isHeld) {
                it.release()
            }
        }
        wakeLock = null
    }

    private fun syncBackgroundExecutionGuards() {
        if ((application as GrupettoApplication).emulatedModel != null) return
        val bleEnabled = isBleTxEnabled()
        val dirConEnabled = isDirConEnabled()
        blePermissionsGranted.value = hasBleRuntimePermissions()
        val shouldRunBle = bleEnabled && blePermissionsGranted.value

        bleServer.syncTransports(bleEnabled = shouldRunBle, dirConEnabled = dirConEnabled)

        val antEnabled = antPlusServer.isSupported && getSharedPreferences(
            ConfigurationRepository.SharedPrefsName, MODE_PRIVATE
        ).getBoolean(ConfigurationRepository.Preferences.AntPlusTxEnabled.key, false)
        if (antEnabled) antPlusServer.start() else antPlusServer.stop()

        if (shouldRunBle || dirConEnabled || antEnabled) {
            acquireWakeLock()
        } else {
            releaseWakeLock()
        }
    }

    private fun hasBackgroundLocationAccess(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
        val granted = PackageManager.PERMISSION_GRANTED
        return ContextCompat.checkSelfPermission(this, android.Manifest.permission.ACCESS_FINE_LOCATION) == granted &&
            ContextCompat.checkSelfPermission(this, android.Manifest.permission.ACCESS_BACKGROUND_LOCATION) == granted &&
            androidx.core.location.LocationManagerCompat.isLocationEnabled(
                getSystemService(LOCATION_SERVICE) as android.location.LocationManager
            )
    }

    private fun isBleTxEnabled(): Boolean {
        val prefs = getSharedPreferences(ConfigurationRepository.SharedPrefsName, MODE_PRIVATE)
        return prefs.getBoolean(ConfigurationRepository.Preferences.BleTxEnabled.key, true)
    }

    private fun isDirConEnabled(): Boolean {
        val prefs = getSharedPreferences(ConfigurationRepository.SharedPrefsName, MODE_PRIVATE)
        return prefs.getBoolean(ConfigurationRepository.Preferences.DirConEnabled.key, true)
    }

    private fun hasBleRuntimePermissions(): Boolean =
        com.spop.poverlay.OutboundTransportService.hasOutboundBlePermissions(this)

    private fun removeOverlayViews() {
        shifterWindows?.close()
        shifterWindows = null
        val wm = windowManager
        val hasViews = overlayView != null || touchTargetView != null
        if (wm != null && hasViews) {
            overlayView?.let {
                runCatching { wm.removeViewImmediate(it) }
                    .onFailure { ex -> Timber.w(ex, "Failed to remove overlay view") }
            }
            touchTargetView?.let {
                runCatching { wm.removeViewImmediate(it) }
                    .onFailure { ex -> Timber.w(ex, "Failed to remove touch target view") }
            }
        } else if (wm == null && hasViews) {
            Timber.e("WindowManager unavailable during cleanup; overlay views may remain attached and leak")
        }
        overlayView = null
        touchTargetView = null
        windowManager = null
    }
}
