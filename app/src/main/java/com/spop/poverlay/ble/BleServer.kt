package com.spop.poverlay.ble
import android.os.Build
import android.bluetooth.*
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.ParcelUuid
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import com.spop.poverlay.BuildConfig
import com.spop.poverlay.GrupettoApplication
import com.spop.poverlay.dircon.DirConGattBridge
import com.spop.poverlay.dircon.DirConServer
import com.spop.poverlay.dircon.toDirConService
import com.spop.poverlay.sensor.heartrate.HeartRateManager
import com.spop.poverlay.sensor.interfaces.SensorInterface
import com.spop.poverlay.sensor.interfaces.DeviceType
import java.util.LinkedList
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import timber.log.Timber
import kotlin.math.abs

interface TimeProvider {
    fun elapsedRealtime(): Long
}

class SystemTimeProvider : TimeProvider {
    override fun elapsedRealtime() = android.os.SystemClock.elapsedRealtime()
}

// These characteristics support notifications only. FTMS control indications and controller
// ownership belong to the current connection and must never be restored with bike measurements.
private val restorableNotificationUuids = setOf(
    CyclingPowerConstants.MeasurementUUID,
    CyclingSpeedAndCadenceConstants.MeasurementUUID,
    FitnessMachineConstants.IndoorBikeDataUUID,
    HeartRateInputConstants.RideLifecycleUUID
)

private fun BluetoothGattDescriptor.isRestorableCccd() =
    uuid == FitnessMachineConstants.ClientCharacteristicConfigurationUUID &&
        characteristic.uuid in restorableNotificationUuids

// Base class for all BLE services
abstract class BaseBleService(val server: BleServer) {
    abstract val service: BluetoothGattService
    abstract fun onSensorDataUpdated(cadence: Float, power: Float, speed: Float, resistance: Float, incline: Float)
    protected val connectedDevices = java.util.concurrent.CopyOnWriteArraySet<BluetoothDevice>()

    fun hasConnectedDevices(): Boolean = connectedDevices.isNotEmpty()

    open fun onConnected(device: BluetoothDevice) {
        connectedDevices.add(device)
    }

    open fun onDisconnected(device: BluetoothDevice) {
        connectedDevices.remove(device)
    }

    open fun onCharacteristicWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray?
    ) {
        if (responseNeeded) {
            server.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value)
        }
    }

    @Suppress("DEPRECATION")
    open fun onDescriptorWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray?
    ) {
        // BleServer already validated and recorded these CCCDs separately for each client.
        if (!descriptor.isRestorableCccd()) descriptor.value = value
        if (responseNeeded) {
            server.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value)
        }
    }

    @Suppress("DEPRECATION")
    open fun onDescriptorReadRequest(
            device: BluetoothDevice,
            requestId: Int,
            offset: Int,
            descriptor: BluetoothGattDescriptor
    ) {
        if (!descriptor.isRestorableCccd()) {
            server.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, descriptor.value)
            return
        }
        val subscribed = server.isClientSubscribed(device, descriptor.characteristic.uuid)
        val config = if (subscribed) byteArrayOf(1, 0) else byteArrayOf(0, 0)
        if (offset !in 0..config.size) {
            server.sendResponse(device, requestId, BluetoothGatt.GATT_INVALID_OFFSET, offset, null)
        } else {
            server.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset,
                config.copyOfRange(offset, config.size))
        }
    }
}

enum class BleTransportState { Stopped, Starting, Advertising, Unavailable }

data class BleTransportStatus(
    val state: BleTransportState = BleTransportState.Stopped,
    val clientCount: Int = 0,
)

class BleServer(
        private val context: Context,
        private val bluetoothManager: BluetoothManager,
        private val sensorInterface: SensorInterface,
        private val timeProvider: TimeProvider = SystemTimeProvider()
) : BluetoothGattServerCallback(), CoroutineScope {

    override val coroutineContext = SupervisorJob() + Dispatchers.IO
    private var sensorDataJob: Job? = null
    private var watchdogJob: Job? = null
    private var heartRateServiceWatcherJob: Job? = null
    private var rideLifecycleChannel: Channel<Pair<RideLifecycleState, Int>>? = null
    private var rideLifecycleJob: Job? = null
    private var rideLifecycleGeneration = 0L

    private var gattServer: BluetoothGattServer? = null
    private var advertiser: BluetoothLeAdvertiser? = null
    private val registeredServices = mutableListOf<BaseBleService>()
    // Keep one transport owner across BLE-only/DirCon-only transitions. Notifications and
    // accepted clients must always refer to the same server, including after a failed bind.
    private val dirConDelegate: Lazy<DirConServer> = lazy {
        DirConServer(context, dirConBridge, { serialNumber() })
    }
    private val dirConServer: DirConServer by dirConDelegate
    val dirConStatus get() = dirConServer.status
    val dirConClientCount: StateFlow<Int> get() = dirConServer.clientCount
    private val mutableBleClientCount = MutableStateFlow(0)
    private val mutableTransportStatus = MutableStateFlow(BleTransportStatus())
    val transportStatus: StateFlow<BleTransportStatus> = mutableTransportStatus.asStateFlow()
    /** Apps connected over Bluetooth or the network (DirCon), whether or not they control the bike. */
    val connectedAppCount: kotlinx.coroutines.flow.Flow<Int>
        get() = combine(mutableBleClientCount, dirConServer.clientCount) { ble, net -> ble + net }
    // Counted by telemetry or ride-lifecycle subscriptions, not GATT connections: Android also
    // reports Grupetto's own client links (heart-rate strap, power meter) to the server callback.
    // Keep RideLifecycleUUID out of telemetryUuids so lifecycle transitions are never coalesced.
    // Synchronized on BleServer (outer lock, matching syncBondedSubscriptionsLoop) so
    // concurrent GATT callbacks can never publish stale counts out of order.
    @Synchronized
    private fun publishBleClientCount() {
        mutableBleClientCount.value = synchronized(notificationSubscriptions) {
            notificationSubscriptions.values.count { uuids ->
                uuids.any { it in telemetryUuids || it == HeartRateInputConstants.RideLifecycleUUID }
            }
        }
        publishTransportStatus()
    }

    @Synchronized
    private fun publishTransportStatus(unavailable: Boolean = false) {
        val state = when {
            unavailable -> BleTransportState.Unavailable
            !isServerStarted -> BleTransportState.Stopped
            bluetoothSuspended || !isBluetoothReady() -> BleTransportState.Unavailable
            isAdvertising -> BleTransportState.Advertising
            lastAdvertisingFailureCode != null -> BleTransportState.Unavailable
            else -> BleTransportState.Starting
        }
        val next = BleTransportStatus(state, mutableBleClientCount.value)
        if (mutableTransportStatus.value != next) {
            mutableTransportStatus.value = next
        }
    }
    private var dirConTransportEnabled = true
    private var isDirConOnlyStarted = false
    private val servicesToRegister = LinkedList<BaseBleService>()
    private var currentlyRegisteringService: BaseBleService? = null
    private var serviceAddTimeoutJob: Job? = null
    private var gattServerGeneration = 0L

    // Advertising state tracking
    @Volatile private var isAdvertising = false
    private var lastAdvertisingStartTime = 0L
    @Volatile private var lastAdvertisingFailureCode: Int? = null
    @Volatile private var isServerStarted = false
    private var heartRateServiceEnabled = false
    @Volatile private var bluetoothSuspended = false
    private var advertisingCallback: AdvertiseCallback? = null
    private var advertisingRestartJob: Job? = null

    private data class PendingNotification(
        val device: BluetoothDevice,
        val characteristic: BluetoothGattCharacteristic,
        val confirm: Boolean,
        val value: ByteArray,
        val coalescible: Boolean
    )

    // All queue operations use the BleServer monitor, including generation-scoped callbacks.
    private val pendingNotifications = mutableListOf<PendingNotification>()
    private var notificationInFlight: PendingNotification? = null
    private var notificationTimeoutJob: Job? = null
    private val connectedDevices = mutableSetOf<BluetoothDevice>()
    private val telemetryUuids = setOf(
        FitnessMachineConstants.IndoorBikeDataUUID,
        FitnessMachineConstants.TreadmillDataUUID,
        CyclingPowerConstants.MeasurementUUID,
        CyclingSpeedAndCadenceConstants.MeasurementUUID,
        HeartRateConstants.MeasurementUUID
    )

    // Track notification subscriptions: Device Address -> Set of Characteristic UUIDs
    private val notificationSubscriptions = mutableMapOf<String, MutableSet<UUID>>()
    // GATT requires CCCD state to persist across reconnects and BLE restarts for bonded clients.
    // Guarded by notificationSubscriptions; load and save run through one serialized worker so
    // initial reconciliation always precedes writes and concurrent mutations persist in order.
    private val bondedSubscriptions = mutableSetOf<String>()
    private val removedBeforeLoad = mutableSetOf<String>()
    private var bondedSubscribersLoaded = false
    private var bondedSubscribersRevision = 0L
    private var persistedBondedSubscribersRevision = 0L
    private var bondedSubscribersSyncJob: Job? = null
    
    // Watchdog configuration
    companion object {
        private const val WATCHDOG_INITIAL_DELAY_MS = 60_000L // 1 minute
        private const val WATCHDOG_CHECK_INTERVAL_MS = 120_000L // 2 minutes
        private const val SERVICE_ADD_TIMEOUT_MS = 2_000L
        private const val MAX_PENDING_NOTIFICATIONS = 64
        private const val MAX_PENDING_RIDE_LIFECYCLE_EVENTS = 64
        private const val NOTIFICATION_TIMEOUT_MS = 5_000L
        private const val PREF_BONDED_SUBSCRIPTIONS = "ble_bonded_ride_lifecycle_subscribers"
        
        // Standard BLE sensors typically update at 1Hz. 
        // We use a slight offset to avoid aliasing with sensor sampling rates.
        private const val SENSOR_UPDATE_INTERVAL_MS = 1_000L
    }
    
    // Bluetooth adapter state receiver
    private val bluetoothStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == BluetoothAdapter.ACTION_STATE_CHANGED) {
                val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
                handleBluetoothStateChange(state)
            }
        }
    }
    
    private fun rideLifecyclePermission(): String =
        "${context.packageName}${HeartRateInputConstants.PERMISSION_PUBLISH_RIDE_LIFECYCLE_SUFFIX}"

    internal fun isClientSubscribed(device: BluetoothDevice, characteristicUuid: UUID): Boolean =
        synchronized(notificationSubscriptions) {
            notificationSubscriptions[device.address]?.contains(characteristicUuid) == true
        }

    // Both the server and subscription locks are held by the caller. An in-flight packet still
    // owns its completion callback, but no queued packets should follow it after a disable.
    private fun disableNotificationLocked(device: BluetoothDevice, uuid: UUID) {
        pendingNotifications.removeAll { it.device == device && it.characteristic.uuid == uuid }
        val active = notificationSubscriptions[device.address] ?: return
        active.remove(uuid)
        if (active.isEmpty()) notificationSubscriptions.remove(device.address)
    }

    private fun isDeviceBonded(device: BluetoothDevice): Boolean = try {
        device.bondState == BluetoothDevice.BOND_BONDED
    } catch (_: SecurityException) {
        false
    }

    // Keep existing ride lifecycle entries (bare addresses) readable across upgrades.
    private fun subscriptionKey(address: String, uuid: UUID): String =
        if (uuid == HeartRateInputConstants.RideLifecycleUUID) address else "$address|$uuid"

    private fun setBondedSubscriptionLocked(address: String, uuid: UUID, enabled: Boolean) {
        val key = subscriptionKey(address, uuid)
        val changed = if (enabled) {
            removedBeforeLoad.remove(key)
            bondedSubscriptions.add(key)
        } else {
            if (!bondedSubscribersLoaded) removedBeforeLoad.add(key)
            bondedSubscriptions.remove(key)
        }
        if (changed) bondedSubscribersRevision++
    }

    private fun restoreBondedSubscriptionsLocked(device: BluetoothDevice): Boolean {
        if (!isDeviceBonded(device)) return false
        val address = device.address
        var restored = false
        for (uuid in restorableNotificationUuids) {
            if (subscriptionKey(address, uuid) !in bondedSubscriptions) continue
            val active = notificationSubscriptions.getOrPut(address) { mutableSetOf() }
            if (active.add(uuid)) restored = true
        }
        return restored
    }

    private fun scheduleBondedSubscriptionsSync() {
        val jobToStart = synchronized(notificationSubscriptions) {
            if (bondedSubscribersLoaded &&
                persistedBondedSubscribersRevision == bondedSubscribersRevision
            ) {
                return@synchronized null
            }
            val existing = bondedSubscribersSyncJob
            if (existing != null && !existing.isCompleted) {
                null
            } else {
                launch(start = CoroutineStart.LAZY) {
                    syncBondedSubscriptionsLoop()
                }.also { job ->
                    if (!job.isCompleted) {
                        bondedSubscribersSyncJob = job
                    }
                }
            }
        }
        jobToStart?.start()
    }

    private suspend fun syncBondedSubscriptionsLoop() {
        val currentJob = currentCoroutineContext()[Job]
        try {
            while (true) {
                val needsLoad = synchronized(notificationSubscriptions) {
                    !bondedSubscribersLoaded
                }
                if (needsLoad) {
                    val saved = try {
                        val prefs = context.getSharedPreferences(
                            com.spop.poverlay.ConfigurationRepository.SharedPrefsName,
                            Context.MODE_PRIVATE
                        )
                        prefs.getStringSet(PREF_BONDED_SUBSCRIPTIONS, emptySet())
                            ?.toSet()
                            .orEmpty()
                    } catch (e: RuntimeException) {
                        Timber.w(e, "Failed to load bonded BLE subscriptions")
                        return
                    }
                    var restoredConnected = false
                    synchronized(this@BleServer) {
                        synchronized(notificationSubscriptions) {
                            bondedSubscribersLoaded = true
                            var reconciledDiffersFromSaved = false
                            for (key in saved) {
                                if (key !in removedBeforeLoad) {
                                    bondedSubscriptions.add(key)
                                } else {
                                    reconciledDiffersFromSaved = true
                                }
                            }
                            removedBeforeLoad.clear()
                            if (reconciledDiffersFromSaved) {
                                bondedSubscribersRevision++
                            }
                            for (device in connectedDevices) {
                                if (restoreBondedSubscriptionsLocked(device)) restoredConnected = true
                            }
                        }
                    }
                    if (restoredConnected) publishBleClientCount()
                }

                val nextSave = synchronized(notificationSubscriptions) {
                    if (persistedBondedSubscribersRevision >= bondedSubscribersRevision) {
                        if (bondedSubscribersSyncJob === currentJob) {
                            bondedSubscribersSyncJob = null
                        }
                        null
                    } else {
                        bondedSubscribersRevision to bondedSubscriptions.toSet()
                    }
                } ?: return

                val (targetRevision, snapshot) = nextSave
                try {
                    val prefs = context.getSharedPreferences(
                        com.spop.poverlay.ConfigurationRepository.SharedPrefsName,
                        Context.MODE_PRIVATE
                    )
                    prefs.edit {
                        putStringSet(PREF_BONDED_SUBSCRIPTIONS, snapshot)
                    }
                } catch (e: RuntimeException) {
                    Timber.w(e, "Failed to persist bonded BLE subscriptions")
                    return
                }
                synchronized(notificationSubscriptions) {
                    persistedBondedSubscribersRevision =
                        maxOf(persistedBondedSubscribersRevision, targetRevision)
                }
            }
        } finally {
            synchronized(notificationSubscriptions) {
                if (bondedSubscribersSyncJob === currentJob) {
                    bondedSubscribersSyncJob = null
                }
            }
        }
    }

    // Companion ride-app lifecycle receiver (e.g., OpenRide start/pause/finish broadcasts).
    // Dispatches onto an ordered background channel so broadcast handling never blocks the main
    // thread on the BleServer monitor or Bluetooth IPC.
    private val rideLifecycleReceiver = object : BroadcastReceiver() {
        @Suppress("DEPRECATION")
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != HeartRateInputConstants.ACTION_RIDE_LIFECYCLE) return
            val (state, rideId) = try {
                val parsed = RideLifecycleState.parse(
                    intent.getStringExtra(HeartRateInputConstants.EXTRA_STATE)
                ) ?: return
                val extras = intent.extras
                val hasRideId = extras?.containsKey(HeartRateInputConstants.EXTRA_RIDE_ID) == true
                val rawRideId = if (hasRideId) extras?.get(HeartRateInputConstants.EXTRA_RIDE_ID) else null
                val validatedRideId = parseRideLifecycleIdExtra(hasRideId, rawRideId) ?: return
                parsed to validatedRideId
            } catch (e: RuntimeException) {
                Timber.w(e, "Ignoring malformed ride lifecycle broadcast")
                return
            }
            rideLifecycleChannel?.trySend(state to rideId)
        }
    }

    private fun startRideLifecycleDispatcher() {
        stopRideLifecycleDispatcher()
        val generation = ++rideLifecycleGeneration
        val channel = Channel<Pair<RideLifecycleState, Int>>(
            capacity = MAX_PENDING_RIDE_LIFECYCLE_EVENTS,
            onBufferOverflow = BufferOverflow.DROP_OLDEST
        )
        rideLifecycleChannel = channel
        rideLifecycleJob = launch {
            for ((state, rideId) in channel) {
                handleRideLifecycleEvent(state, rideId, expectedGeneration = generation)
            }
        }
    }

    private fun stopRideLifecycleDispatcher() {
        rideLifecycleGeneration++
        rideLifecycleChannel?.close()
        rideLifecycleChannel = null
        rideLifecycleJob?.cancel()
        rideLifecycleJob = null
    }

    internal fun handleRideLifecycleEvent(
        state: RideLifecycleState,
        rideId: Int,
        expectedGeneration: Long? = null
    ) {
        synchronized(this) {
            if (!isServerStarted) return
            if (expectedGeneration != null && expectedGeneration != rideLifecycleGeneration) return
            val payload = RideLifecycleSnapshotStore.record(state, rideId)
            Timber.d("Ride lifecycle update: state=%s rideId=%d", state.name, rideId)
            registeredServices
                .filterIsInstance<HeartRateInputService>()
                .forEach { it.publishRideLifecyclePayload(payload) }
        }
    }

    // A client can enable notifications before pairing completes. Unbonding must also
    // forget subscriptions still waiting to load from disk.
    private val bondStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == BluetoothDevice.ACTION_BOND_STATE_CHANGED) {
                val device = getBluetoothDeviceExtra(intent) ?: return
                val state = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.BOND_NONE)
                val prev = intent.getIntExtra(BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE, BluetoothDevice.BOND_NONE)
                val name = try {
                    device.name
                } catch (e: SecurityException) {
                    "Unknown"
                }
                Timber.d("Bond state changed: ${device.address} $name $prev -> $state")
                if (state != BluetoothDevice.BOND_NONE && state != BluetoothDevice.BOND_BONDED) return
                updateBondedSubscriptions(device, state, prev)
            }
        }
    }

    @Synchronized
    private fun updateBondedSubscriptions(device: BluetoothDevice, state: Int, previous: Int) {
        val bonded = state == BluetoothDevice.BOND_BONDED
        val lostBond = !bonded && previous == BluetoothDevice.BOND_BONDED
        val address = device.address
        synchronized(notificationSubscriptions) {
            for (uuid in restorableNotificationUuids) {
                if (lostBond) disableNotificationLocked(device, uuid)
                if (!bonded || notificationSubscriptions[address]?.contains(uuid) == true) {
                    setBondedSubscriptionLocked(address, uuid, bonded)
                }
            }
        }
        if (lostBond) publishBleClientCount()
        scheduleBondedSubscriptionsSync()
    }

    private fun getBluetoothDeviceExtra(intent: Intent): BluetoothDevice? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
        }
    }

    @Suppress("DEPRECATION")
    private fun characteristicValue(characteristic: BluetoothGattCharacteristic): ByteArray {
        return characteristic.value ?: ByteArray(0)
    }

    private fun toHex(value: ByteArray?): String {
        if (value == null || value.isEmpty()) return "<empty>"
        return value.joinToString(" ") { b -> "%02X".format(b.toInt() and 0xFF) }
    }

    fun logBleDebug(message: String) {
        Timber.d(message)
    }

    fun logBleWarn(message: String, throwable: Throwable? = null) {
        if (throwable == null) Timber.w(message) else Timber.w(throwable, message)
    }

    fun logBleError(message: String, throwable: Throwable? = null) {
        if (throwable == null) Timber.e(message) else Timber.e(throwable, message)
    }

    //ADD OR EDIT SERVICES HERE
    private fun setupServices() {
        servicesToRegister.addAll(baseServices())
        registerNextService()
    }

    private val dirConBridge = object : DirConGattBridge {
        override fun services() = advertisedServices().map { it.service.toDirConService() }

        override fun readCharacteristic(uuid: UUID): ByteArray? = synchronized(this@BleServer) {
            val characteristic = findDirConCharacteristic(uuid) ?: return@synchronized null
            characteristicValue(characteristic)
        }

        override fun writeCharacteristic(uuid: UUID, value: ByteArray): Boolean = synchronized(this@BleServer) {
            // Control writes require a session identity; the session-aware overload handles them.
            if (uuid == FitnessMachineConstants.ControlPointUUID) return@synchronized false
            val characteristic = findDirConCharacteristic(uuid) ?: return@synchronized false
            val writable = characteristic.properties and
                (BluetoothGattCharacteristic.PROPERTY_WRITE or
                    BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0
            if (!writable) return@synchronized false

            @Suppress("DEPRECATION")
            characteristic.value = value
            true
        }

        override fun writeCharacteristic(client: String, uuid: UUID, value: ByteArray): Boolean {
            if (uuid != FitnessMachineConstants.ControlPointUUID) return writeCharacteristic(uuid, value)
            val service = advertisedServices().filterIsInstance<FitnessMachineService>().firstOrNull() ?: return false
            val response = service.handleControl(client, value)
            if (dirConDelegate.isInitialized()) dirConServer.notifyCharacteristicChanged(uuid, response, client)
            return true
        }

        override fun disconnected(client: String) { sensorInterface.bikeControl?.disconnect(client) }
    }

    private fun baseServices(): List<BaseBleService> {
        return buildList {
            add(FitnessMachineService(this@BleServer, sensorInterface.deviceType, sensorInterface.bikeControl))
            if (sensorInterface.deviceType != DeviceType.Tread) {
                add(CyclingPowerService(this@BleServer))
                add(CyclingSpeedAndCadenceService(this@BleServer))
            }
            add(DeviceInformationService(this@BleServer))
            // Keep the GATT database stable for the lifetime of the server. Rebuilding the
            // database when a heart-rate sensor connects can race Android's asynchronous
            // service deletion, particularly on Android 11 vendor Bluetooth stacks.
            add(HeartRateService(this@BleServer))
            add(HeartRateInputService(this@BleServer))
        }
    }

    private fun advertisedServices(): List<BaseBleService> =
        registeredServices.filter {
            it.service.uuid != HeartRateInputConstants.ServiceUUID &&
                (heartRateServiceEnabled || it.service.uuid != HeartRateConstants.ServiceUUID)
        }

    private fun callbackForGeneration(generation: Long) =
        object : BluetoothGattServerCallback() {
            private fun dispatch(callback: () -> Unit) {
                synchronized(this@BleServer) {
                    if (generation != gattServerGeneration || gattServer == null) {
                        Timber.d("Ignoring callback from stale GATT server generation $generation")
                        return
                    }
                    callback()
                }
            }

            override fun onServiceAdded(status: Int, service: BluetoothGattService) =
                dispatch { this@BleServer.onServiceAdded(status, service) }

            override fun onConnectionStateChange(
                device: BluetoothDevice?,
                status: Int,
                newState: Int
            ) = dispatch { this@BleServer.onConnectionStateChange(device, status, newState) }

            override fun onMtuChanged(device: BluetoothDevice?, mtu: Int) =
                dispatch { this@BleServer.onMtuChanged(device, mtu) }

            override fun onNotificationSent(device: BluetoothDevice, status: Int) =
                dispatch { this@BleServer.onNotificationSent(device, status) }

            override fun onCharacteristicWriteRequest(
                device: BluetoothDevice,
                requestId: Int,
                characteristic: BluetoothGattCharacteristic,
                preparedWrite: Boolean,
                responseNeeded: Boolean,
                offset: Int,
                value: ByteArray?
            ) = dispatch {
                this@BleServer.onCharacteristicWriteRequest(
                    device,
                    requestId,
                    characteristic,
                    preparedWrite,
                    responseNeeded,
                    offset,
                    value
                )
            }

            override fun onCharacteristicReadRequest(
                device: BluetoothDevice,
                requestId: Int,
                offset: Int,
                characteristic: BluetoothGattCharacteristic
            ) = dispatch {
                this@BleServer.onCharacteristicReadRequest(device, requestId, offset, characteristic)
            }

            override fun onDescriptorReadRequest(
                device: BluetoothDevice,
                requestId: Int,
                offset: Int,
                descriptor: BluetoothGattDescriptor
            ) = dispatch {
                this@BleServer.onDescriptorReadRequest(device, requestId, offset, descriptor)
            }

            override fun onDescriptorWriteRequest(
                device: BluetoothDevice,
                requestId: Int,
                descriptor: BluetoothGattDescriptor,
                preparedWrite: Boolean,
                responseNeeded: Boolean,
                offset: Int,
                value: ByteArray?
            ) = dispatch {
                this@BleServer.onDescriptorWriteRequest(
                    device,
                    requestId,
                    descriptor,
                    preparedWrite,
                    responseNeeded,
                    offset,
                    value
                )
            }
        }

    @Synchronized
    fun start() {
        if (sensorInterface.diagnosticsOnly) return
        if (isServerStarted) {
            Timber.d("BLE server already started, ignoring duplicate start()")
            return
        }
        logBleDebug("BLE_DEBUG: App version ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
        val bluetoothAdapter = bluetoothManager.adapter
        if (bluetoothAdapter == null) {
            Timber.e("Bluetooth adapter is null")
            publishTransportStatus(unavailable = true)
            return
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val hasConnectPermission = ContextCompat.checkSelfPermission(
                context,
                android.Manifest.permission.BLUETOOTH_CONNECT
            ) == PackageManager.PERMISSION_GRANTED
            if (!hasConnectPermission) {
                Timber.w("Cannot start BLE server: missing BLUETOOTH_CONNECT permission")
                publishTransportStatus(unavailable = true)
                return
            }
        } else {
            val hasBluetoothPermission = ContextCompat.checkSelfPermission(
                context,
                android.Manifest.permission.BLUETOOTH
            ) == PackageManager.PERMISSION_GRANTED
            if (!hasBluetoothPermission) {
                Timber.w("Cannot start BLE server: missing BLUETOOTH permission")
                publishTransportStatus(unavailable = true)
                return
            }
        }

        bluetoothSuspended = false
        if (!isBluetoothReady()) {
            publishTransportStatus(unavailable = true)
            return
        }

        // setIncludeDeviceName uses the shared adapter name, not our GATT model string.
        // Request the original name before service registration starts advertising.
        try {
            if (bluetoothAdapter.name != "Grupetto") {
                if (bluetoothAdapter.setName("Grupetto")) {
                    Timber.d("Bluetooth adapter name change to Grupetto accepted")
                } else {
                    Timber.w("Bluetooth adapter rejected the Grupetto name; retaining its current name")
                }
            }
        } catch (e: SecurityException) {
            Timber.w(e, "Missing Bluetooth permission to set adapter name")
        } catch (e: Exception) {
            Timber.w(e, "Failed to set Bluetooth adapter name")
        }

        if (!isBluetoothReady()) {
            publishTransportStatus(unavailable = true)
            return
        }
        try {
            advertiser = bluetoothAdapter.bluetoothLeAdvertiser ?: run {
                publishTransportStatus(unavailable = true)
                return
            }
        } catch (e: RuntimeException) {
            Timber.w(e, "Bluetooth became unavailable while getting advertiser")
            publishTransportStatus(unavailable = true)
            return
        }

        try {
            val generation = ++gattServerGeneration
            val server = bluetoothManager.openGattServer(context, callbackForGeneration(generation))
            if (server == null) {
                Timber.e("Failed to open GATT server (returned null)")
                publishTransportStatus(unavailable = true)
                return
            }
            if (isDirConOnlyStarted) {
                stopDirConOnly()
            }
            gattServer = server
            isServerStarted = true
            publishTransportStatus()
            
            // Register Bluetooth state change receiver
            val filter = IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED)
            context.registerReceiver(bluetoothStateReceiver, filter)
            Timber.d("Registered Bluetooth state change receiver")
            
            // Register bond state receiver
            val bondFilter = IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
            context.registerReceiver(bondStateReceiver, bondFilter)

            scheduleBondedSubscriptionsSync()

            // Register companion ride lifecycle receiver (permission-gated cross-app broadcast)
            startRideLifecycleDispatcher()
            val lifecycleFilter = IntentFilter(HeartRateInputConstants.ACTION_RIDE_LIFECYCLE)
            ContextCompat.registerReceiver(
                context,
                rideLifecycleReceiver,
                lifecycleFilter,
                rideLifecyclePermission(),
                null,
                ContextCompat.RECEIVER_EXPORTED
            )
            heartRateServiceEnabled = HeartRateManager.connectedDevice.value != null
            setupServices()
            startWatchdog()
            startHeartRateServiceWatcher()
            
        } catch (e: SecurityException) {
            Timber.e(e, "Failed to open GATT server due to missing Bluetooth permission")
            stop() // Clean up partial initialization
        } catch (e: Exception) {
            Timber.e(e, "Failed to start BLE server")
            stop() // Clean up partial initialization
        }
    }

    @Synchronized
    private fun registerNextService() {
        if (servicesToRegister.isEmpty()) {
            currentlyRegisteringService = null
            serviceAddTimeoutJob?.cancel()
            serviceAddTimeoutJob = null
            startAdvertising()
            startDirCon()
            startSensorDataUpdates()
        } else {
            currentlyRegisteringService = servicesToRegister.pop()
            try {
                val added = gattServer?.addService(currentlyRegisteringService!!.service) == true
                if (!added) {
                    currentlyRegisteringService = null
                    registerNextService()
                    return
                }
                serviceAddTimeoutJob?.cancel()
                val generation = gattServerGeneration
                val service = currentlyRegisteringService
                serviceAddTimeoutJob = launch {
                    delay(SERVICE_ADD_TIMEOUT_MS)
                    synchronized(this@BleServer) {
                        if (generation == gattServerGeneration && currentlyRegisteringService === service) {
                            currentlyRegisteringService = null
                            registerNextService()
                        }
                    }
                }
            } catch (e: SecurityException) {
                Timber.e(e, "Failed to add service ${currentlyRegisteringService!!.service.uuid}")
                currentlyRegisteringService = null
                servicesToRegister.clear()
            }
        }
    }

    @Synchronized
    fun stop() {
        sensorInterface.bikeControl?.disconnectTransport("ble:")
        isServerStarted = false
        isDirConOnlyStarted = false
        gattServerGeneration++
        clearNotificationState()
        advertisingRestartJob?.cancel()
        advertisingRestartJob = null

        // Detach first so no callback or concurrent operation can use a server once teardown starts.
        val serverToClose = gattServer
        gattServer = null
        serviceAddTimeoutJob?.cancel()
        serviceAddTimeoutJob = null
        servicesToRegister.clear()
        currentlyRegisteringService = null

        // Closing the detached registration is the highest-priority teardown operation.
        closeGattServer(serverToClose)

        stopWatchdog()
        stopSensorDataUpdates()
        stopHeartRateServiceWatcher()
        stopDirCon()
        stopAdvertising()
            
        // Unregister Bluetooth state change receiver
        try {
            context.unregisterReceiver(bluetoothStateReceiver)
            Timber.d("Unregistered Bluetooth state change receiver")
        } catch (e: IllegalArgumentException) {
            // Receiver was not registered, this is normal if stop() called without start()
            Timber.d("Bluetooth state receiver was not registered (normal if not started)")
        }
        try {
            context.unregisterReceiver(bondStateReceiver)
        } catch (e: IllegalArgumentException) {
            Timber.d("Bond state receiver was not registered")
        }
        try {
            context.unregisterReceiver(rideLifecycleReceiver)
        } catch (e: IllegalArgumentException) {
            Timber.d("Ride lifecycle receiver was not registered")
        }
        stopRideLifecycleDispatcher()
        // Invalidate any cached ride state once monitoring stops so a later restart never
        // exposes a stale ACTIVE ride that ended while BLE was disabled.
        RideLifecycleSnapshotStore.invalidate()

        registeredServices.clear()
        heartRateServiceEnabled = false
            
        // Reset state tracking
        isAdvertising = false
        lastAdvertisingStartTime = 0L
        lastAdvertisingFailureCode = null
            
        // Reset smoothing and CSC state so a restart begins fresh
        smoothedCadence = null
        smoothedSpeedMph = null
        cscCrankResidual = 0.0
        cscWheelResidual = 0.0
        cscCumulativeWheelRev = 0L
        cscLastWheelEvtTime = 0
        cscCumulativeCrankRev = 0
        cscLastCrankEvtTime = 0
    }

    private fun closeGattServer(server: BluetoothGattServer?) {
        if (server == null) return

        // BluetoothGattServer.close() unregisters the server, and Android's GattService
        // deletes all of its services as part of that operation. Calling clearServices()
        // immediately before close() starts the same asynchronous deletion twice. Some
        // Android 11 vendor stacks then throw ConcurrentModificationException in
        // GattService.deleteServices(), leaving orphaned native services behind.
        try {
            server.close()
        } catch (e: SecurityException) {
            Timber.e(e, "Missing bluetooth permissions while closing GATT server")
        } catch (e: Exception) {
            Timber.e(e, "Failed to close GATT server")
        }
    }

    val hasActiveTransport: Boolean
        get() = synchronized(this) { isServerStarted || isDirConOnlyStarted }

    @Synchronized
    fun syncTransports(bleEnabled: Boolean, dirConEnabled: Boolean) {
        if (bleEnabled) {
            if (isServerStarted) {
                setDirConTransportEnabled(dirConEnabled)
            } else {
                this.dirConTransportEnabled = dirConEnabled
                start()
                if (!isServerStarted && dirConEnabled) {
                    startDirConOnly()
                }
            }
        } else {
            if (isServerStarted) {
                stop()
            }
            setDirConTransportEnabled(dirConEnabled)
        }
    }

    @Synchronized
    fun setDirConTransportEnabled(enabled: Boolean) {
        dirConTransportEnabled = enabled
        if (enabled) {
            if (isServerStarted) {
                startDirCon()
            } else {
                startDirConOnly()
            }
        } else if (isDirConOnlyStarted) {
            stopDirConOnly()
        } else {
            stopDirCon()
        }
    }

    @Synchronized
    fun startDirConOnly() {
        if (sensorInterface.diagnosticsOnly) return
        if (!dirConTransportEnabled || isServerStarted) {
            return
        }
        if (isDirConOnlyStarted) {
            // Retry listener if a previous bind failed; no-op while already listening.
            startDirCon()
            return
        }

        heartRateServiceEnabled = HeartRateManager.connectedDevice.value != null
        registeredServices.clear()
        registeredServices.addAll(baseServices())
        startDirCon()
        startSensorDataUpdates()
        startHeartRateServiceWatcher()
        isDirConOnlyStarted = true
        Timber.i("DIRCON-only transport started")
    }

    @Synchronized
    fun stopDirConOnly() {
        if (!isDirConOnlyStarted) {
            stopDirCon()
            return
        }

        stopDirCon()
        stopSensorDataUpdates()
        stopHeartRateServiceWatcher()
        registeredServices.clear()
        isDirConOnlyStarted = false
        heartRateServiceEnabled = false
        Timber.i("DIRCON-only transport stopped")
    }

    private fun startHeartRateServiceWatcher() {
        heartRateServiceWatcherJob?.cancel()
        heartRateServiceWatcherJob = launch {
            HeartRateManager.connectedDevice
                .collect { connectedDevice ->
                    val shouldEnable = connectedDevice != null
                    if (shouldEnable == heartRateServiceEnabled) {
                        return@collect
                    }
                    if (isServerStarted) {
                        updateHeartRateServiceRegistration(shouldEnable)
                    } else if (isDirConOnlyStarted) {
                        synchronized(this@BleServer) {
                            if (isDirConOnlyStarted) {
                                heartRateServiceEnabled = shouldEnable
                            }
                        }
                    }
                }
        }
    }

    private fun stopHeartRateServiceWatcher() {
        heartRateServiceWatcherJob?.cancel()
        heartRateServiceWatcherJob = null
    }

    @Synchronized
    private fun updateHeartRateServiceRegistration(enable: Boolean) {
        if (!isServerStarted || gattServer == null) return

        heartRateServiceEnabled = enable
        Timber.i("Heart rate BLE service ${if (enable) "enabled" else "disabled"}")

        if (currentlyRegisteringService != null || servicesToRegister.isNotEmpty()) {
            Timber.d("Deferring heart-rate advertisement update until GATT setup completes")
            return
        }

        // The heart-rate GATT service is registered up front. Only its discoverability is
        // changed here, so connecting/disconnecting a sensor never mutates the live GATT
        // database or races the platform's asynchronous service cleanup.
        stopDirCon()
        stopAdvertising()
        startAdvertising()
        startDirCon()
    }

    @Synchronized
    private fun startDirCon() {
        if (!dirConTransportEnabled || registeredServices.isEmpty()) {
            return
        }

        dirConServer.start()
    }

    @Synchronized
    private fun stopDirCon() {
        if (dirConDelegate.isInitialized()) dirConServer.stop()
    }

    @Synchronized
    fun notifyCharacteristicChanged(
            device: BluetoothDevice,
            characteristic: BluetoothGattCharacteristic,
            confirm: Boolean
    ) {
        if (!isServerStarted || gattServer == null || !isBluetoothReady()) return
        // Convention compliance: Only notify if subscribed (handled by tracking CCCD writes)
        if (!isClientSubscribed(device, characteristic.uuid)) {
            logBleDebug("BLE notify skipped (not subscribed) dev=${device.address} ch=${characteristic.uuid}")
            return
        }

        val pending = PendingNotification(device, characteristic, confirm,
            characteristicValue(characteristic).copyOf(), !confirm && characteristic.uuid in telemetryUuids)
        val replaced = if (pending.coalescible) pendingNotifications.indexOfFirst {
            it.coalescible && it.device == device && it.characteristic === characteristic
        } else -1
        if (replaced >= 0) {
            pendingNotifications[replaced] = pending
        } else {
            if (pendingNotifications.size >= MAX_PENDING_NOTIFICATIONS) {
                val obsolete = pendingNotifications.indexOfFirst { it.coalescible }
                if (obsolete >= 0) {
                    pendingNotifications.removeAt(obsolete)
                } else {
                    logBleWarn("BLE notification queue full dev=${device.address} ch=${characteristic.uuid}")
                    // A control response cannot be silently discarded while keeping its session alive.
                    if (!pending.coalescible) disconnectNotificationClient(device)
                    return
                }
            }
            pendingNotifications.add(pending)
        }
        sendNextNotification()
    }

    private fun sendNextNotification() {
        if (notificationInFlight != null || !isServerStarted || !isBluetoothReady()) return
        val server = gattServer ?: return
        while (pendingNotifications.isNotEmpty()) {
            val pending = pendingNotifications.removeAt(0)
            if (notificationSubscriptions[pending.device.address]?.contains(pending.characteristic.uuid) != true) continue
            notificationInFlight = pending
            val accepted = try {
                sendGattNotification(server, pending.device, pending.characteristic, pending.confirm, pending.value)
            } catch (e: RuntimeException) {
                logBleWarn("BLE notification submission failed ch=${pending.characteristic.uuid}", e)
                false
            }
            if (!accepted) {
                notificationInFlight = null
                logBleWarn("BLE notification rejected dev=${pending.device.address} ch=${pending.characteristic.uuid}")
                disconnectNotificationClient(pending.device)
                continue
            }
            val generation = gattServerGeneration
            notificationTimeoutJob = launch {
                delay(NOTIFICATION_TIMEOUT_MS)
                synchronized(this@BleServer) {
                    handleNotificationTimeout(generation, pending)
                }
            }
            return
        }
    }

    private fun handleNotificationTimeout(generation: Long, pending: PendingNotification) {
        if (generation != gattServerGeneration || notificationInFlight !== pending) return
        logBleWarn("BLE notification timed out dev=${pending.device.address} ch=${pending.characteristic.uuid}")
        // Callbacks identify only the device, not the packet. Retire the registration before
        // sending again, otherwise a late callback could release a newer packet for that device.
        restartGattAndAdvertising("notification completion timeout")
    }

    @Synchronized
    override fun onNotificationSent(device: BluetoothDevice, status: Int) {
        val pending = notificationInFlight ?: return
        if (pending.device != device) return
        notificationTimeoutJob?.cancel()
        notificationTimeoutJob = null
        notificationInFlight = null
        if (status != BluetoothGatt.GATT_SUCCESS) {
            logBleWarn("BLE notification failed dev=${device.address} ch=${pending.characteristic.uuid} status=$status")
            disconnectNotificationClient(device)
        }
        sendNextNotification()
    }

    private fun disconnectNotificationClient(device: BluetoothDevice) {
        pendingNotifications.removeAll { it.device == device }
        synchronized(notificationSubscriptions) {
            notificationSubscriptions.remove(device.address)
        }
        publishBleClientCount()
        connectedDevices.remove(device)
        registeredServices.forEach { it.onDisconnected(device) }
        try {
            gattServer?.cancelConnection(device)
        } catch (e: SecurityException) {
            logBleWarn("Missing Bluetooth permission while disconnecting dev=${device.address}", e)
        } catch (e: RuntimeException) {
            logBleWarn("BLE client disconnect failed dev=${device.address}", e)
        }
    }

    private fun clearNotificationState() {
        notificationTimeoutJob?.cancel()
        notificationTimeoutJob = null
        notificationInFlight = null
        pendingNotifications.clear()
        synchronized(notificationSubscriptions) {
            notificationSubscriptions.clear()
        }
        publishBleClientCount()
        connectedDevices.toList().forEach { device ->
            registeredServices.forEach { it.onDisconnected(device) }
        }
        connectedDevices.clear()
    }

    fun notifyDirConCharacteristicChanged(characteristic: BluetoothGattCharacteristic) {
        if (!dirConDelegate.isInitialized()) return
        dirConServer.notifyCharacteristicChanged(
            characteristic.uuid,
            characteristicValue(characteristic)
        )
    }

    fun sendResponse(
            device: BluetoothDevice?,
            requestId: Int,
            status: Int,
            offset: Int,
            value: ByteArray?
    ) {
        try {
            gattServer?.sendResponse(device, requestId, status, offset, value)
        } catch (e: SecurityException) {
            Timber.e(e, "Missing bluetooth permissions")
        }
    }
    
    @Synchronized
    private fun handleBluetoothStateChange(state: Int) {
        when (state) {
            BluetoothAdapter.STATE_OFF, BluetoothAdapter.STATE_TURNING_OFF -> {
                bluetoothSuspended = true
                sensorInterface.bikeControl?.disconnectTransport("ble:")
                advertisingRestartJob?.cancel()
                advertisingRestartJob = null
                stopAdvertising()
                clearNotificationState()
                // Retire the registration but keep the receiver and intent to run on STATE_ON.
                gattServerGeneration++
                val serverToClose = gattServer
                gattServer = null
                serviceAddTimeoutJob?.cancel()
                serviceAddTimeoutJob = null
                currentlyRegisteringService = null
                servicesToRegister.clear()
                closeGattServer(serverToClose)
                publishTransportStatus()
                Timber.i("Bluetooth shutting down; BLE work suspended")
            }
            BluetoothAdapter.STATE_ON -> {
                bluetoothSuspended = false
                Timber.i("Bluetooth turned on, attempting to restart advertising")
                if (isServerStarted) {
                    restartGattAndAdvertising("Bluetooth turned on")
                }
            }
            BluetoothAdapter.STATE_TURNING_ON -> {
                Timber.d("Bluetooth turning on")
            }
        }
    }
    
    private fun isBluetoothReady(): Boolean = try {
        !bluetoothSuspended && bluetoothManager.adapter?.state == BluetoothAdapter.STATE_ON
    } catch (e: SecurityException) {
        Timber.w(e, "Cannot access Bluetooth adapter state")
        false
    }

    private fun startWatchdog() {
        stopWatchdog()
        watchdogJob = launch {
            // Wait a bit before starting watchdog to allow initial setup
            delay(WATCHDOG_INITIAL_DELAY_MS)
            
            while (isActive && isServerStarted) {
                try {
                    checkAndRestartAdvertising()
                } catch (e: Exception) {
                    Timber.e(e, "Error in advertising watchdog")
                }
                // Check every 2 minutes
                delay(WATCHDOG_CHECK_INTERVAL_MS)
            }
        }
        Timber.d("Started advertising watchdog")
    }
    
    private fun stopWatchdog() {
        watchdogJob?.cancel()
        watchdogJob = null
        Timber.d("Stopped advertising watchdog")
    }
    
    private fun hasConnectedDevices(): Boolean {
        return registeredServices.any { it.hasConnectedDevices() }
    }
    
    @Synchronized
    private fun checkAndRestartAdvertising() {
        val bluetoothAdapter = bluetoothManager.adapter
        
        if (bluetoothAdapter == null) {
            Timber.w("Watchdog: Bluetooth adapter is null")
            return
        }
        
        if (!isServerStarted || !isBluetoothReady()) {
            Timber.d("Watchdog: Bluetooth is disabled; skipping auto-enable to avoid interfering with other apps")
            isAdvertising = false
            publishTransportStatus()
            return
        }

        if (gattServer == null) {
            restartGattAndAdvertising("GATT registration unavailable")
            return
        }
        
        // Check if we should be advertising but aren't
        if (!isAdvertising && registeredServices.isNotEmpty()) {
            // With multi-client support, advertising should be active even with connected devices
            // Only skip if we very recently had a connection state change (give it time to restart)
            val timeSinceLastStart = System.currentTimeMillis() - lastAdvertisingStartTime
            
            if (hasConnectedDevices() && timeSinceLastStart < 5000) {
                // Recent connection, advertising is being restarted automatically
                Timber.d("Watchdog: Recent connection detected, waiting for automatic advertising restart")
                return
            }
            
            val reason = if (lastAdvertisingStartTime == 0L) {
                "never started"
            } else if (lastAdvertisingFailureCode != null) {
                "last failed with code $lastAdvertisingFailureCode"
            } else if (hasConnectedDevices()) {
                "stopped despite connected clients (${timeSinceLastStart / 1000}s ago)"
            } else {
                "stopped (${timeSinceLastStart / 1000}s ago)"
            }
            
            Timber.w("Watchdog: Advertising is not active, reason: $reason. Restarting...")
            
            // Retrying advertising does not require rebuilding the GATT database. Rebuilding
            // here can repeatedly exercise buggy vendor teardown paths and orphan services.
            Timber.i("Retrying advertising without rebuilding the GATT server")
            startAdvertising()
        } else if (isAdvertising) {
            val timeSinceStart = System.currentTimeMillis() - lastAdvertisingStartTime
            Timber.d("Watchdog: Advertising active for ${timeSinceStart / 1000}s")
        }
    }
    
    @Synchronized
    private fun restartGattAndAdvertising(reason: String) {
        if (!isServerStarted) {
            Timber.d("Ignoring GATT restart after server was stopped: $reason")
            return
        }

        Timber.i("Restarting GATT and advertising: $reason")
        sensorInterface.bikeControl?.disconnectTransport("ble:")
        
        try {
            // Stop current advertising
            stopAdvertising()
            clearNotificationState()
            stopSensorDataUpdates()
            
            // Close and reopen GATT server
            val serverToClose = gattServer
            gattServer = null
            gattServerGeneration++
            serviceAddTimeoutJob?.cancel()
            serviceAddTimeoutJob = null
            servicesToRegister.clear()
            currentlyRegisteringService = null
            closeGattServer(serverToClose)
            
            val bluetoothAdapter = bluetoothManager.adapter
            if (bluetoothAdapter == null || !isBluetoothReady()) {
                Timber.e("Cannot restart: Bluetooth not available")
                return
            }
            
            advertiser = bluetoothAdapter.bluetoothLeAdvertiser
            if (advertiser == null) {
                Timber.e("Cannot restart: Failed to get advertiser")
                return
            }
            
            val generation = ++gattServerGeneration
            val replacement = bluetoothManager.openGattServer(
                context,
                callbackForGeneration(generation)
            )
            if (replacement == null) {
                Timber.e("Cannot restart: Failed to open GATT server")
                return
            }
            gattServer = replacement
            
            // Re-register all services
            registeredServices.clear()
            servicesToRegister.addAll(baseServices())
            
            registerNextService()
            
        } catch (e: SecurityException) {
            Timber.e(e, "Missing bluetooth permissions during restart")
        } catch (e: Exception) {
            Timber.e(e, "Error during GATT and advertising restart")
        }
    }

    @Synchronized
    private fun startAdvertising() {
        if (!isServerStarted || gattServer == null || !isBluetoothReady() || advertisingCallback != null) {
            return
        }
        val serviceUuids = advertisedServices().map { ParcelUuid(it.service.uuid) }
        if (serviceUuids.isEmpty()) {
            return
        }
        try {
            val settings =
                    AdvertiseSettings.Builder()
                        .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_POWER)
                        .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_LOW)
                            .setConnectable(true)
                            .build()

            // Primary advertising data: keep it lean (just service UUIDs) to avoid 31-byte limit
            val advDataBuilder = AdvertiseData.Builder()
            for (uuid in serviceUuids) {
                advDataBuilder.addServiceUuid(uuid)
            }

            logBleDebug("BLE advertising UUIDs: ${serviceUuids.joinToString { it.uuid.toString() }}")

            // Scan response: include device name and manufacturer specific data
            val scanResponseBuilder = AdvertiseData.Builder()
                .setIncludeDeviceName(true)

            // Manufacturer data (use a test/manufacturer ID; replace with your assigned company ID if available)
            val manufacturerId = 0xFFFF // 16-bit Company Identifier (testing)
            val sn = serialNumber()
            // Keep payload concise to fit scan response size constraints
            val manufacturerData = "GRUP-$sn".toByteArray(Charsets.UTF_8)
            scanResponseBuilder.addManufacturerData(manufacturerId, manufacturerData)
            logBleDebug("BLE scan response manufacturerId=0x${manufacturerId.toString(16)} data=${String(manufacturerData)}")

            val activeAdvertiser = advertiser ?: return
            val callback = newAdvertisingCallback(gattServerGeneration)
            advertisingCallback = callback
            activeAdvertiser.startAdvertising(
                settings,
                advDataBuilder.build(),
                scanResponseBuilder.build(),
                callback
            )
        } catch (e: SecurityException) {
            advertisingCallback = null
            isAdvertising = false
            publishTransportStatus(unavailable = true)
            Timber.e(e, "Missing bluetooth permissions")
        } catch (e: IllegalArgumentException) {
            advertisingCallback = null
            isAdvertising = false
            publishTransportStatus(unavailable = true)
            // Thrown if advertise data exceeds the allowed size
            Timber.e(e, "Invalid advertise data: %s", e.message)
        } catch (e: IllegalStateException) {
            advertisingCallback = null
            isAdvertising = false
            publishTransportStatus(unavailable = true)
            Timber.w(e, "Bluetooth became unavailable while starting advertising")
        }
    }

    @Synchronized
    private fun stopAdvertising() {
        val callback = advertisingCallback
        advertisingCallback = null
        isAdvertising = false
        publishTransportStatus()
        try {
            if (callback != null && isBluetoothReady()) advertiser?.stopAdvertising(callback)
            Timber.d("Stopped advertising")
        } catch (e: SecurityException) {
            Timber.e(e, "Missing bluetooth permissions")
        } catch (e: IllegalStateException) {
            Timber.w(e, "Bluetooth became unavailable while stopping advertising")
        }
    }

    private fun newAdvertisingCallback(generation: Long): AdvertiseCallback =
            object : AdvertiseCallback() {
                override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
                    synchronized(this@BleServer) {
                        if (advertisingCallback !== this || generation != gattServerGeneration ||
                            !isServerStarted || !isBluetoothReady()) return
                        isAdvertising = true
                        lastAdvertisingStartTime = System.currentTimeMillis()
                        lastAdvertisingFailureCode = null
                        publishTransportStatus()
                        logBleDebug("BLE advertising started")
                    }
                }

                override fun onStartFailure(errorCode: Int) {
                    synchronized(this@BleServer) {
                        if (advertisingCallback !== this || generation != gattServerGeneration ||
                            !isServerStarted || !isBluetoothReady()) return
                        advertisingCallback = null
                        isAdvertising = false
                        lastAdvertisingFailureCode = errorCode
                        val errorMessage = when (errorCode) {
                            AdvertiseCallback.ADVERTISE_FAILED_DATA_TOO_LARGE -> "Data too large"
                            AdvertiseCallback.ADVERTISE_FAILED_TOO_MANY_ADVERTISERS -> "Too many advertisers"
                            AdvertiseCallback.ADVERTISE_FAILED_ALREADY_STARTED -> "Already started"
                            AdvertiseCallback.ADVERTISE_FAILED_INTERNAL_ERROR -> "Internal error"
                            AdvertiseCallback.ADVERTISE_FAILED_FEATURE_UNSUPPORTED -> "Feature unsupported"
                            else -> "Unknown error"
                        }
                        logBleError("BLE advertising failed: $errorCode ($errorMessage)")
                        if (errorCode == AdvertiseCallback.ADVERTISE_FAILED_ALREADY_STARTED) {
                            advertisingCallback = this
                            isAdvertising = true
                            lastAdvertisingFailureCode = null
                        }
                        publishTransportStatus()
                    }
                }
            }

    @Synchronized
    override fun onServiceAdded(status: Int, service: BluetoothGattService) {
        serviceAddTimeoutJob?.cancel()
        serviceAddTimeoutJob = null
        if (currentlyRegisteringService?.service?.uuid != service.uuid) {
            Timber.e(
                    "Mismatched service added callback! Expected ${currentlyRegisteringService?.service?.uuid}, got ${service.uuid}"
            )
            servicesToRegister.clear()
            currentlyRegisteringService = null
            return
        }

        if (status == BluetoothGatt.GATT_SUCCESS) {
            Timber.d("Service added ${service.uuid}")
            val addedService = currentlyRegisteringService!!
            if (addedService is HeartRateInputService) {
                addedService.syncRideLifecyclePayload()
            }
            registeredServices.add(addedService)
            connectedDevices.forEach { addedService.onConnected(it) }
        } else {
            Timber.e("Failed to add service ${service.uuid}, status: $status")
        }
        registerNextService()
    }

    @Synchronized
    override fun onConnectionStateChange(device: BluetoothDevice?, status: Int, newState: Int) {
        if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
            device?.let {
                connectedDevices.add(device)
                val restored = synchronized(notificationSubscriptions) {
                    restoreBondedSubscriptionsLocked(device)
                }
                if (restored) publishBleClientCount()
                registeredServices.forEach { it.onConnected(device) }
                logBleDebug("BLE connected: ${device.address}")
                
                // Restart advertising to allow additional clients to connect (support multiple connections)
                if (!isAdvertising && isServerStarted) {
                    Timber.i("Device connected, restarting advertising to allow more clients")
                    scheduleAdvertisingRestart()
                }
            }
        } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
            // Clean up subscriptions
            synchronized(notificationSubscriptions) {
                notificationSubscriptions.remove(device?.address)
            }
            publishBleClientCount()
            device?.let {
                connectedDevices.remove(device)
                pendingNotifications.removeAll { it.device == device }
                // Keep outstanding sends until callback/timeout, even on disconnect.
                registeredServices.forEach { it.onDisconnected(device) }
                logBleDebug("BLE disconnected: ${device.address}")
                
                // Restart advertising if no devices are connected anymore
                if (!hasConnectedDevices() && !isAdvertising && isServerStarted) {
                    Timber.i("Last device disconnected, restarting advertising")
                    scheduleAdvertisingRestart()
                }
            }
        }
    }

    private fun scheduleAdvertisingRestart() {
        advertisingRestartJob?.cancel()
        val generation = gattServerGeneration
        advertisingRestartJob = launch {
            delay(500)
            synchronized(this@BleServer) {
                if (generation == gattServerGeneration) startAdvertising()
            }
        }
    }

    override fun onMtuChanged(device: BluetoothDevice?, mtu: Int) {
        Timber.d("onMtuChanged: $mtu for ${device?.address}")
    }

    private fun findServiceForCharacteristic(uuid: UUID?): BaseBleService? {
        return registeredServices.firstOrNull { it.service.uuid == uuid }
    }

    private fun findDirConCharacteristic(uuid: UUID): BluetoothGattCharacteristic? {
        return advertisedServices()
            .asSequence()
            .flatMap { it.service.characteristics.asSequence() }
            .firstOrNull { it.uuid == uuid }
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
        logBleDebug(
            "BLE write req dev=${device.address} svc=${characteristic.service.uuid} ch=${characteristic.uuid} prepared=$preparedWrite resp=$responseNeeded offset=$offset value=${toHex(value)}"
        )
        findServiceForCharacteristic(characteristic.service.uuid)
                ?.onCharacteristicWriteRequest(
                        device,
                        requestId,
                        characteristic,
                        preparedWrite,
                        responseNeeded,
                        offset,
                        value
                )
    }

    override fun onCharacteristicReadRequest(
            device: BluetoothDevice,
            requestId: Int,
            offset: Int,
            characteristic: BluetoothGattCharacteristic
    ) {
        val service = findServiceForCharacteristic(characteristic.service.uuid)
        if (service == null) {
            logBleWarn("BLE read req failed (service missing) dev=${device.address} svc=${characteristic.service.uuid} ch=${characteristic.uuid}")
            sendResponse(device, requestId, BluetoothGatt.GATT_FAILURE, offset, null)
            return
        }
        val value = characteristicValue(characteristic)
        if (offset < 0 || offset > value.size) {
            logBleWarn("BLE read req invalid offset dev=${device.address} ch=${characteristic.uuid} offset=$offset len=${value.size}")
            sendResponse(device, requestId, BluetoothGatt.GATT_INVALID_OFFSET, offset, null)
            return
        }
        val slice = if (offset == 0) value else value.copyOfRange(offset, value.size)
        logBleDebug("BLE read req dev=${device.address} svc=${characteristic.service.uuid} ch=${characteristic.uuid} offset=$offset value=${toHex(slice)}")
        sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, slice)
    }

    override fun onDescriptorReadRequest(
        device: BluetoothDevice,
        requestId: Int,
        offset: Int,
        descriptor: BluetoothGattDescriptor
    ) {
        findServiceForCharacteristic(descriptor.characteristic.service.uuid)
            ?.onDescriptorReadRequest(device, requestId, offset, descriptor)
    }

    @Synchronized
    override fun onDescriptorWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray?
    ) {
        logBleDebug(
            "BLE desc write req dev=${device.address} svc=${descriptor.characteristic.service.uuid} ch=${descriptor.characteristic.uuid} desc=${descriptor.uuid} value=${toHex(value)}"
        )
        // Convention compliance: Validate and track CCCD state before forwarding
        if (descriptor.uuid == FitnessMachineConstants.ClientCharacteristicConfigurationUUID) {
            if (preparedWrite || offset != 0) {
                if (responseNeeded) {
                    sendResponse(device, requestId, BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED, offset, null)
                }
                return
            }
            if (value == null || value.size != 2) {
                if (responseNeeded) {
                    sendResponse(device, requestId, BluetoothGatt.GATT_INVALID_ATTRIBUTE_LENGTH, offset, null)
                }
                return
            }
            // CCCD is a little-endian uint16: 0 disables, 1 notifies, 2 indicates.
            val configuration = if (value[1] == 0.toByte()) value[0].toInt() and 0xFF else -1
            val props = descriptor.characteristic.properties
            val isDisabled = configuration == 0
            val isNotifyValid = configuration == 1 &&
                (props and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0
            val isIndicateValid = configuration == 2 &&
                (props and BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0
            if (!isDisabled && !isNotifyValid && !isIndicateValid) {
                if (responseNeeded) {
                    sendResponse(device, requestId, BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED, offset, null)
                }
                return
            }

            val uuid = descriptor.characteristic.uuid
            val remember: Boolean
            synchronized(notificationSubscriptions) {
                val deviceAddress = device.address
                if (isNotifyValid || isIndicateValid) {
                    notificationSubscriptions.getOrPut(deviceAddress) { mutableSetOf() }.add(uuid)
                    logBleDebug("BLE CCCD enabled ch=$uuid dev=$deviceAddress")
                } else {
                    disableNotificationLocked(device, uuid)
                    logBleDebug("BLE CCCD disabled ch=$uuid dev=$deviceAddress")
                }
                // Check bonding under the same lock as bondStateReceiver so a pairing change
                // cannot fall between checking the bond and recording the active subscription.
                remember = uuid in restorableNotificationUuids && (isDisabled || isDeviceBonded(device))
                if (remember) setBondedSubscriptionLocked(deviceAddress, uuid, isNotifyValid)
            }
            if (remember) scheduleBondedSubscriptionsSync()
            publishBleClientCount()
        }

        findServiceForCharacteristic(descriptor.characteristic.service.uuid)
                ?.onDescriptorWriteRequest(
                        device,
                        requestId,
                        descriptor,
                        preparedWrite,
                        responseNeeded,
                        offset,
                        value
                )
    }

    private data class SensorData(
            val cadence: List<Float>,
            val power: List<Float>,
            val speed: List<Float>,
            val resistance: List<Float>,
            val incline: List<Float>
    )

    private data class TransmittedMetrics(
        val cadence: Float, val power: Float, val speedMph: Float, val resistance: Float, val incline: Float
    )

    private fun startSensorDataUpdates() {
        sensorDataJob?.cancel()
        sensorDataJob = launch {
            sensorInterface.bikeControl?.takeIf { it.supported }?.let { control ->
                launch {
                    control.state.collect { state ->
                        synchronized(this@BleServer) {
                            if (!isActive) return@collect
                            registeredServices.filterIsInstance<FitnessMachineService>()
                                .forEach { it.onControlStateChanged(state) }
                        }
                    }
                }
            }
            val mutex = Mutex()
            val cadenceBuffer = mutableListOf<Float>()
            val powerBuffer = mutableListOf<Float>()
            val speedBuffer = mutableListOf<Float>()
            val resistanceBuffer = mutableListOf<Float>()
            val inclineBuffer = mutableListOf<Float>()

            launch {
                combine(
                                sensorInterface.cadence,
                                sensorInterface.power,
                                sensorInterface.speed,
                                sensorInterface.resistance,
                                sensorInterface.incline
                        ) { cadence, power, speed, resistance, incline ->
                            mutex.withLock {
                                cadenceBuffer.add(cadence)
                                powerBuffer.add(power)
                                speedBuffer.add(speed)
                                resistanceBuffer.add(resistance)
                                inclineBuffer.add(incline)
                            }
                        }
                        .collect()
            }

            launch {
                // This cache belongs to this transmitter session only. Repeating the selected
                // values keeps both BLE and Direct Connect ticking without feeding the sensor.
                var held: TransmittedMetrics? = null
                var previousTickMs = timeProvider.elapsedRealtime()
                while (isActive) {
                    delay(SENSOR_UPDATE_INTERVAL_MS)
                    
                    val buffers =
                            mutex.withLock {
                                if (cadenceBuffer.isEmpty()) null
                                else
                                        SensorData(
                                                cadenceBuffer.toList(),
                                                powerBuffer.toList(),
                                                speedBuffer.toList(),
                                                resistanceBuffer.toList(),
                                                inclineBuffer.toList()
                                        )
                                                .also {
                                                    cadenceBuffer.clear()
                                                    powerBuffer.clear()
                                                    speedBuffer.clear()
                                                    resistanceBuffer.clear()
                                                    inclineBuffer.clear()
                                                }
                            }
                    val now = timeProvider.elapsedRealtime()
                    val canHold = sensorInterface.holdReadingsUntilMs > now
                    // On the first SensorData update or after expiry, count only this interval.
                    // Applying the recovered cadence to the entire outage invents revolutions.
                    val starting = canHold && held == null
                    if (starting) cscLastUpdateMs = previousTickMs
                    previousTickMs = now
                    val metrics = if (buffers != null) {
                        // Never blend a stop into the first measured rate on recovery or vice versa.
                        val serial = canHold || held != null
                        val cadence = if (starting || (serial && buffers.cadence.last() == 0f))
                            smoothCadence(buffers.cadence.last(), 1f)
                            else smoothCadence(robustAverage(buffers.cadence))
                        val speed = if (starting || (serial && buffers.speed.last() == 0f))
                            smoothSpeed(buffers.speed.last(), 1f)
                            else smoothSpeed(robustAverage(buffers.speed))
                        // Power is already selected/averaged with the overlay. Never filter it a second time.
                        val power = buffers.power.lastOrNull { it.isFinite() } ?: 0f
                        // Resistance is a discrete setting, already spike-filtered by the sensor.
                        val resistance = buffers.resistance.lastOrNull { it.isFinite() } ?: 0f
                        val incline = buffers.incline.lastOrNull { it.isFinite() } ?: 0f
                        TransmittedMetrics(cadence, power, speed, resistance, incline)
                    } else if (canHold) held else null
                    held = if (canHold) metrics else null
                    if (metrics == null) continue

                    // CSC estimates use elapsed time once per tick, including a short held interval.
                    updateWheelAndCrankRev(metrics.speedMph * 1.60934f, metrics.cadence)
                    synchronized(this@BleServer) {
                        if (isActive) registeredServices.forEach {
                            it.onSensorDataUpdated(metrics.cadence, metrics.power, metrics.speedMph,
                                metrics.resistance, metrics.incline)
                        }
                    }
                }
            }
        }
    }

    private fun stopSensorDataUpdates() {
        sensorDataJob?.cancel()
    }

    // --- Robust filtering and smoothing helpers ---
    // Median of a non-empty Float list
    private fun medianOf(values: List<Float>): Float {
        val sorted = values.sorted()
        val n = sorted.size
        return if (n % 2 == 1) sorted[n / 2] else ((sorted[n / 2 - 1] + sorted[n / 2]) / 2f)
    }

    // Compute a robust average by removing outliers using a MAD-based threshold
    private fun robustAverage(values: List<Float>): Float {
        val finite = values.filter { it.isFinite() }
        if (finite.isEmpty()) return 0f
        if (finite.size < 3) return finite.average().toFloat()

        val med = medianOf(finite)
        val deviations = finite.map { abs(it - med) }
        val mad = medianOf(deviations)

        // If MAD is ~0 (stable), fall back to light trimming of extremes
        if (mad == 0f) {
            val sorted = finite.sorted()
            return when {
                sorted.size >= 5 -> sorted.subList(1, sorted.size - 1).average().toFloat()
                else -> sorted.average().toFloat()
            }
        }

        // 3-sigma rule on MAD with consistency constant
        val threshold = 3.0f * 1.4826f * mad
        val inliers = finite.filter { abs(it - med) <= threshold }
        return if (inliers.isNotEmpty()) inliers.average().toFloat() else med
    }

    // Exponential smoothing states and helpers
    private var smoothedCadence: Float? = null
    private var smoothedSpeedMph: Float? = null

    private fun smooth(prev: Float?, value: Float, alpha: Float): Float =
        if (prev == null) value else (alpha * value + (1f - alpha) * prev)

    // With 1Hz updates, we increase alpha (reduce smoothing) to maintain responsiveness.
    // The previous 1-second buffering already provides significant noise reduction.
    private fun smoothCadence(v: Float, alpha: Float = 0.7f): Float {
        smoothedCadence = smooth(smoothedCadence, v, alpha)
        return smoothedCadence!!
    }

    private fun smoothSpeed(vMph: Float, alpha: Float = 0.7f): Float {
        smoothedSpeedMph = smooth(smoothedSpeedMph, vMph, alpha)
        return smoothedSpeedMph!!
    }

    // CSC shared state (used by multiple services)
    // Wheel values: cumulative (uint32) and last event time (uint16, 1/1024s). Only updated if
    // speed provided.
    var cscCumulativeWheelRev: Long = 0L
        private set
    var cscLastWheelEvtTime: Int = 0 // uint16 ticks (wrap at 65536)
        private set
    // Crank values: cumulative (uint16) and last event time (uint16, 1/1024s)
    var cscCumulativeCrankRev: Int = 0
        private set
    var cscLastCrankEvtTime: Int = 0 // uint16 ticks (wrap at 65536)
        private set

    // Update CSC wheel and crank revolutions using the C++ algorithm
    // speedKmh: if provided, wheel data will be updated; cadenceRpm always used for crank
    private var cscLastUpdateMs: Long = timeProvider.elapsedRealtime()
    private var cscCrankResidual: Double = 0.0
    private var cscWheelResidual: Double = 0.0
    fun updateWheelAndCrankRev(speedKmh: Float?, cadenceRpm: Float) {
        val now = timeProvider.elapsedRealtime()
        val deltaMs = (now - cscLastUpdateMs).coerceAtLeast(0)
        cscLastUpdateMs = now

        // Wheel
        val wheelSizeMeters = 2.127f // 700c x 28, typical
        // speedKmh must be in km/h; convert to m/s for wheel RPM calculation
        val speedMps = speedKmh?.let { it / 3.6f }
        if (speedMps != null && speedMps > 0f) {

            val wheelRpm = (speedMps / wheelSizeMeters) * 60f
            if (wheelRpm > 0f) {
                val wheelRevPeriodTicks = (60.0 * 1024.0) / wheelRpm
                val wheelRevsDelta = wheelRpm * (deltaMs / 60000.0)
                cscWheelResidual += wheelRevsDelta
                    val toAdd = kotlin.math.floor(cscWheelResidual).toInt()
                    if (toAdd > 0) {
                        cscWheelResidual -= toAdd
                        cscCumulativeWheelRev = (cscCumulativeWheelRev + toAdd) and 0xFFFF_FFFFL
                        val ticksAdd = (wheelRevPeriodTicks * toAdd).toInt().coerceAtLeast(1)
                        cscLastWheelEvtTime = (cscLastWheelEvtTime + ticksAdd) and 0xFFFF
                    }
                }
            }

        // Crank
        if (cadenceRpm > 0f) {
            val crankRevPeriodTicks = (60.0 * 1024.0) / cadenceRpm
            val crankRevsDelta = cadenceRpm * (deltaMs / 60000.0)
            cscCrankResidual += crankRevsDelta
            val toAdd = kotlin.math.floor(cscCrankResidual).toInt()
            if (toAdd > 0) {
                cscCrankResidual -= toAdd
                cscCumulativeCrankRev = (cscCumulativeCrankRev + toAdd) and 0xFFFF
                val ticksAdd = (crankRevPeriodTicks * toAdd).toInt().coerceAtLeast(1)
                cscLastCrankEvtTime = (cscLastCrankEvtTime + ticksAdd) and 0xFFFF
            }
        }
    }


    /** Machine name for Device Information Model Number; see [com.spop.poverlay.util.machineModelNumber]. */
    val modelNumber: String by lazy {
        // Advertise the same machine we selected at startup, even if the setting changes later.
        val platform = if (context is GrupettoApplication) context.platform
            else com.spop.poverlay.util.readPelotonPlatform(context)
        com.spop.poverlay.util.machineModelNumber(
            com.spop.poverlay.util.IsRunningOnPeloton,
            android.os.Build.MODEL ?: "",
            platform, (context as? GrupettoApplication)?.directController
        )
    }

    //Function checks userprefs to see if serial number has been generated on previous ones, and if not, It creates one.
    fun serialNumber(): String {
        // Use the same shared preferences as ConfigurationRepository
        val prefs = context.getSharedPreferences(
            com.spop.poverlay.ConfigurationRepository.SharedPrefsName,
            Context.MODE_PRIVATE
        )
        val key = com.spop.poverlay.ConfigurationRepository.Preferences.SerialNumber.key
        var existing = prefs.getString(key, null)
        if (existing.isNullOrEmpty()) {
            existing = com.spop.poverlay.util.DeviceSerial.generate(context)
            prefs.edit { putString(key, existing) }
        }
        return existing
    }
    
}
