package com.spop.poverlay.dircon

import android.content.Context
import java.io.EOFException
import java.io.IOException
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.Collections
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import timber.log.Timber

enum class DirConStatus { Stopped, Starting, Listening, Failed }

class DirConServer(
    context: Context,
    private val bridge: DirConGattBridge,
    private val serialNumberProvider: () -> String,
    private val port: Int = DirConConstants.TcpPort
) : CoroutineScope {
    override val coroutineContext = SupervisorJob() + Dispatchers.IO

    private val mdnsAdvertiser = DirConMdnsAdvertiser(context.applicationContext)
    private val clients = Collections.synchronizedSet(mutableSetOf<ClientSession>())
    private var serverSocket: ServerSocket? = null
    private var acceptJob: Job? = null
    private val lifecycleLock = Any()
    private var generation = 0L
    private var requested = false
    private val mutableStatus = MutableStateFlow(DirConStatus.Stopped)
    val status = mutableStatus.asStateFlow()
    private val mutableClientCount = MutableStateFlow(0)
    /** Apps connected over the network right now (whether or not they control the bike). */
    val clientCount = mutableClientCount.asStateFlow()
    private fun publishClientCount() { mutableClientCount.value = clients.size }

    fun start() {
        // Read bridge state before taking the lifecycle lock: the bridge may hold BleServer's monitor.
        val serviceUuids = bridge.services()
            .map { it.uuid.toShortUuidString() }
            .toDirConMdnsServiceUuidList()
        val serial = serialNumberProvider()
        val job = synchronized(lifecycleLock) {
            if (requested) return
            requested = true
            val token = ++generation
            mutableStatus.value = DirConStatus.Starting
            launch(start = CoroutineStart.LAZY) { listen(token, serviceUuids, serial) }
                .also { acceptJob = it }
        }
        job.start()
    }

    private suspend fun listen(token: Long, serviceUuids: List<String>, serial: String) = coroutineScope {
        var ownedSocket: ServerSocket? = null
        try {
            // Binding happens on IO. Stop and a newer generation cannot overtake publication/close.
            val socket = synchronized(lifecycleLock) {
                if (!requested || generation != token || !isActive) return@coroutineScope
                ServerSocket(port).also {
                    ownedSocket = it
                    serverSocket = it
                    // Same-device clients connect directly, even on tablets without working mDNS.
                    try {
                        mdnsAdvertiser.start(it.localPort, serviceUuids, serial)
                    } catch (error: RuntimeException) {
                        mdnsAdvertiser.stop()
                        Timber.w(error, "DIRCON mDNS registration failed, TCP remains available")
                    }
                    mutableStatus.value = DirConStatus.Listening
                }
            }
            Timber.i("DIRCON TCP server listening on port ${socket.localPort}")
            while (isActive) {
                val client = socket.accept()
                val session = ClientSession(client)
                val accepted = synchronized(lifecycleLock) {
                    if (!requested || generation != token || !isActive) false
                    else synchronized(clients) { clients.add(session); publishClientCount(); true }
                }
                if (accepted) launch { session.run() } else session.close()
            }
        } catch (error: Exception) {
            val failed = synchronized(lifecycleLock) {
                (requested && generation == token).also { if (it) mutableStatus.value = DirConStatus.Failed }
            }
            if (failed) {
                Timber.e(error, "DIRCON TCP server stopped unexpectedly")
            }
        } finally {
            val abandoned = synchronized(lifecycleLock) {
                runCatching { ownedSocket?.close() }
                if (generation == token) {
                    requested = false
                    acceptJob = null
                    serverSocket = null
                    mdnsAdvertiser.stop()
                    if (mutableStatus.value != DirConStatus.Failed) mutableStatus.value = DirConStatus.Stopped
                    drainClients()
                } else emptyList()
            }
            abandoned.forEach { it.close() }
        }
    }

    private fun drainClients(): List<ClientSession> =
        synchronized(clients) {
            clients.toList().also { clients.clear(); publishClientCount() }
        }

    fun stop() {
        val abandoned = synchronized(lifecycleLock) {
            requested = false
            generation++
            acceptJob?.cancel()
            acceptJob = null
            runCatching { serverSocket?.close() }
            serverSocket = null
            mdnsAdvertiser.stop()
            mutableStatus.value = DirConStatus.Stopped
            drainClients()
        }
        // Disconnect callbacks may acquire BleServer's monitor; never call them under lifecycleLock.
        abandoned.forEach { it.close() }
    }

    internal fun hasClient(id: String) = synchronized(clients) { clients.any { it.id == id } }

    fun notifyCharacteristicChanged(uuid: UUID, value: ByteArray, client: String? = null) {
        val recipients = synchronized(clients) {
            if (clients.isEmpty()) return
            clients.filter { (client == null || client == it.id) && it.isSubscribed(uuid) }
        }
        if (recipients.isEmpty()) return

        val message = DirConMessage(
            identifier = DirConConstants.MessageUnsolicitedCharacteristicNotification,
            sequenceNumber = 0,
            uuid = uuid,
            data = value
        )
        val encoded = DirConCodec.encode(message)

        recipients.forEach { it.write(encoded) }
    }

    private fun handle(message: DirConMessage, session: ClientSession): DirConMessage {
        if (message.version != DirConConstants.ProtocolVersion) {
            return errorResponse(message, DirConConstants.ResponseUnknownProtocol)
        }

        return when (message.identifier) {
            DirConConstants.MessageDiscoverServices -> {
                DirConMessage(
                    identifier = message.identifier,
                    sequenceNumber = message.sequenceNumber,
                    uuids = bridge.services().map { it.uuid }
                )
            }
            DirConConstants.MessageDiscoverCharacteristics -> {
                val serviceUuid = message.uuid
                    ?: return errorResponse(message, DirConConstants.ResponseServiceNotFound)
                val service = bridge.services().firstOrNull { it.uuid == serviceUuid }
                    ?: return errorResponse(message, DirConConstants.ResponseServiceNotFound)
                DirConMessage(
                    identifier = message.identifier,
                    sequenceNumber = message.sequenceNumber,
                    uuid = service.uuid,
                    uuids = service.characteristics.map { it.uuid },
                    properties = service.characteristics.map { it.properties }
                )
            }
            DirConConstants.MessageReadCharacteristic -> {
                val characteristicUuid = message.uuid
                    ?: return errorResponse(message, DirConConstants.ResponseCharacteristicNotFound)
                val value = bridge.readCharacteristic(characteristicUuid)
                    ?: return errorResponse(message, DirConConstants.ResponseCharacteristicNotFound)
                DirConMessage(
                    identifier = message.identifier,
                    sequenceNumber = message.sequenceNumber,
                    uuid = characteristicUuid,
                    data = value
                )
            }
            DirConConstants.MessageWriteCharacteristic -> {
                val characteristicUuid = message.uuid
                    ?: return errorResponse(message, DirConConstants.ResponseCharacteristicNotFound)
                if (!bridge.writeCharacteristic(session.id, characteristicUuid, message.data)) {
                    return errorResponse(message, DirConConstants.ResponseCharacteristicWriteFailed)
                }
                DirConMessage(
                    identifier = message.identifier,
                    sequenceNumber = message.sequenceNumber,
                    uuid = characteristicUuid
                )
            }
            DirConConstants.MessageEnableCharacteristicNotifications -> {
                val characteristicUuid = message.uuid
                    ?: return errorResponse(message, DirConConstants.ResponseCharacteristicNotFound)
                val characteristic = bridge.services().firstNotNullOfOrNull { service ->
                    service.characteristics.firstOrNull { it.uuid == characteristicUuid }
                } ?: return errorResponse(message, DirConConstants.ResponseCharacteristicNotFound)
                if (characteristic.properties and DirConConstants.PropertyNotify == 0) {
                    return errorResponse(message, DirConConstants.ResponseCharacteristicOperationNotSupported)
                }

                val flags = message.data
                when {
                    flags.size == 1 && flags[0].toInt() == 0 -> session.unsubscribe(characteristicUuid)
                    // ROUVY sends 01 01 in place of the standard 01 enable byte.
                    flags.size in 1..2 && flags.all { it.toInt() == 1 } -> session.subscribe(characteristicUuid)
                    else -> return errorResponse(message, DirConConstants.ResponseCharacteristicOperationNotSupported)
                }
                DirConMessage(
                    identifier = message.identifier,
                    sequenceNumber = message.sequenceNumber,
                    uuid = characteristicUuid
                )
            }
            else -> errorResponse(message, DirConConstants.ResponseUnknownMessageType)
        }
    }

    private fun errorResponse(message: DirConMessage, code: Int): DirConMessage =
        DirConMessage(
            identifier = message.identifier,
            sequenceNumber = message.sequenceNumber,
            responseCode = code
        )

    private inner class ClientSession(private val socket: Socket) {
        val id = "dircon:${UUID.randomUUID()}"
        private val subscriptions = Collections.synchronizedSet(mutableSetOf<UUID>())
        // Keep replies and unsolicited frames in order. The shared sensor publisher can be
        // holding the BLE monitor, so it must never wait for TCP send buffer space.
        private val outbound = Channel<ByteArray>(capacity = 64)
        private val closed = AtomicBoolean()

        suspend fun run() = coroutineScope {
            Timber.i("DIRCON client connected from ${socket.remoteSocketAddress}")
            launch {
                try {
                    val output = socket.getOutputStream()
                    for (frame in outbound) output.write(frame)
                } catch (error: IOException) {
                    if (!closed.get()) Timber.d(error, "DIRCON client write failed")
                    close()
                }
            }
            try {
                val input = socket.getInputStream()
                val readBuffer = ByteArray(512)
                var pending = ByteArray(0)

                while (isActive && !socket.isClosed) {
                    val read = input.read(readBuffer)
                    if (read < 0) throw EOFException()
                    pending += readBuffer.copyOf(read)

                    var offset = 0
                    while (offset < pending.size && !socket.isClosed) {
                        // Only incomplete frames can be retried. A malformed frame throws and
                        // ends this session instead of retaining every subsequent TCP read.
                        val decoded = DirConCodec.decode(pending, offset, pending.size - offset) ?: break

                        val response = handle(decoded.message, this@ClientSession)
                        write(DirConCodec.encode(response))
                        offset += decoded.bytesConsumed
                    }
                    pending = pending.copyOfRange(offset, pending.size)
                }
            } catch (_: EOFException) {
                Timber.i("DIRCON client disconnected")
            } catch (_: SocketException) {
                Timber.i("DIRCON client socket closed")
            } catch (error: Exception) {
                Timber.e(error, "DIRCON client failed")
            } finally {
                close()
            }
        }

        fun subscribe(uuid: UUID) {
            subscriptions.add(uuid)
        }

        fun unsubscribe(uuid: UUID) {
            subscriptions.remove(uuid)
        }

        fun isSubscribed(uuid: UUID): Boolean = subscriptions.contains(uuid)

        fun write(bytes: ByteArray) {
            // A stalled client must reconnect and reclaim control. Never silently drop a command.
            if (outbound.trySend(bytes).isFailure) close()
        }

        fun close() {
            if (!closed.compareAndSet(false, true)) return
            synchronized(clients) {
                clients.remove(this)
                publishClientCount()
            }
            outbound.cancel()
            runCatching { socket.close() }
            bridge.disconnected(id)
        }
    }
}

private fun UUID.toShortUuidString(): String {
    val text = toString()
    return if (text.endsWith("-0000-1000-8000-00805f9b34fb", ignoreCase = true)) {
        text.substring(4, 8).lowercase()
    } else {
        text.lowercase()
    }
}

internal fun List<String>.toDirConMdnsServiceUuidList(): List<String> {
    val available = map { it.lowercase() }.toSet()
    val preferred = listOf(
        "1816", // Cycling Speed and Cadence
        "1818", // Cycling Power Service
        "180d", // Heart Rate
        "1826"  // Fitness Machine Service
    )
    return preferred.filter { it in available }
}
