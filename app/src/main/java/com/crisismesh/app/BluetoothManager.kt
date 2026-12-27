package com.crisismesh.app

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager as AndroidBluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.AdvertisingSet
import android.bluetooth.le.AdvertisingSetCallback
import android.bluetooth.le.AdvertisingSetParameters
import android.bluetooth.le.BluetoothLeAdvertiser
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.os.SystemClock
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import java.io.ByteArrayOutputStream
import java.util.UUID

/**
 * CrisisMesh peer communication layer.
 *
 * Every phone is BOTH:
 *  1. GATT SERVER -> can receive SOS from another phone.
 *  2. GATT CLIENT -> can scan/connect and send SOS to another phone.
 *
 * We intentionally use a fresh outbound connection for sending instead
 * of depending on the direction of an existing GATT connection. This
 * keeps every phone symmetric:
 *
 *     A <-> B <-> C <-> D
 */
class BluetoothManager(
    private val context: Context,
    private val listener: Listener
) {

    interface Listener {
        fun onStatusChanged(status: String)
        fun onDeviceFound(deviceName: String)
        fun onConnected(deviceName: String)
        fun onDisconnected()
        fun onMessageReceived(packet: MeshPacket)
        fun onError(message: String)
    }

    companion object {

        private const val TAG_RANGE = "CrisisMesh-Range"
        private const val TAG_SOUND = "CRISIS_MESH_SOUND"
        private const val TAG_BLE = "CrisisMesh-BLE"

        val SERVICE_UUID: UUID =
            UUID.fromString(
                "12345678-1234-5678-1234-56789abcdef0"
            )

        val SOS_CHARACTERISTIC_UUID: UUID =
            UUID.fromString(
                "12345678-1234-5678-1234-56789abcdef1"
            )

        private const val DEFAULT_ATT_MTU = 23
        private const val REQUESTED_MTU = 517
        private const val ATT_HEADER_SIZE = 3
        private const val HEADER_SIZE = 4
        private const val MIN_PAYLOAD_SIZE =
            DEFAULT_ATT_MTU - ATT_HEADER_SIZE - HEADER_SIZE // 16 bytes

        private const val MAGIC: Byte = 0x43

        private const val RELAY_DELAY_MS = 600L
        private const val RETRY_SCAN_DELAY_MS = 1200L
        private const val SCAN_TIMEOUT_MS = 3500L
        private const val MTU_FALLBACK_TIMEOUT_MS = 1500L
        private const val INCOMING_TIMEOUT_MS = 30_000L

        private const val MESSAGE_ID_MEMORY_LIMIT = 500
        private const val MAX_CONCURRENT_INCOMING = 16
        private const val MAX_OUTBOUND_QUEUE_SIZE = 50
        private const val MAX_SEND_RETRIES = 3
    }

    private val androidBluetoothManager =
        context.getSystemService(
            Context.BLUETOOTH_SERVICE
        ) as AndroidBluetoothManager

    private val bluetoothAdapter: BluetoothAdapter?
        get() = androidBluetoothManager.adapter

    private val handler =
        Handler(Looper.getMainLooper())

    @Volatile
    private var running = false

    // =========================================================
    // ADAPTIVE RANGE DISCOVERY (PHY ESCALATION)
    // =========================================================

    private enum class RangePhyState {
        PHY_1M,
        PHY_CODED_S2,
        PHY_CODED_S8
    }

    private var currentRangeState = RangePhyState.PHY_1M
    private var activeConnectionRangeState = RangePhyState.PHY_1M
    private var scanTimeoutRunnable: Runnable? = null
    private var manualScanActive = false

    private fun isCodedPhySupported(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                bluetoothAdapter?.isLeCodedPhySupported == true
            } catch (_: Exception) {
                false
            }
        } else {
            false
        }
    }

    private fun isExtendedAdvertisingSupported(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                bluetoothAdapter?.isLeExtendedAdvertisingSupported == true
            } catch (_: Exception) {
                false
            }
        } else {
            false
        }
    }

    private fun escalateRangeState() {
        val hasPendingWork = hasQueuedPackets()

        if (!isCodedPhySupported()) {
            Log.d(TAG_RANGE, "[Range] Coded PHY not supported by this device")
            currentRangeState = RangePhyState.PHY_1M
            if (hasPendingWork) {
                handler.postDelayed({
                    if (running && hasQueuedPackets()) {
                        startRelayScan()
                    }
                }, RETRY_SCAN_DELAY_MS)
            }
            return
        }

        when (currentRangeState) {
            RangePhyState.PHY_1M -> {
                currentRangeState = RangePhyState.PHY_CODED_S2
                Log.d(TAG_RANGE, "[Range] Escalating to Coded S=2")
            }
            RangePhyState.PHY_CODED_S2 -> {
                currentRangeState = RangePhyState.PHY_CODED_S8
                Log.d(TAG_RANGE, "[Range] Escalating to Coded S=8")
            }
            RangePhyState.PHY_CODED_S8 -> {
                currentRangeState = RangePhyState.PHY_1M
                Log.d(TAG_RANGE, "[Range] Maximum range reached (S=8), retrying from 1M")
            }
        }

        if (running && hasPendingWork) {
            startRelayScan()
        } else {
            manualScanActive = false
            listener.onStatusChanged(
                "No CrisisMesh peers found (last PHY: $currentRangeState)"
            )
            currentRangeState = RangePhyState.PHY_1M
        }
    }

    // =========================================================
    // GATT SERVER - RECEIVING SIDE
    // =========================================================

    private var gattServer: BluetoothGattServer? = null
    private var advertiser: BluetoothLeAdvertiser? = null
    private var extendedAdvertisingCallback: AdvertisingSetCallback? = null

    // =========================================================
    // GATT CLIENT - SENDING SIDE
    // =========================================================

    private var bluetoothGatt: BluetoothGatt? = null
    private var remoteSosCharacteristic: BluetoothGattCharacteristic? = null
    private var clientReady = false

    private var negotiatedMtu = DEFAULT_ATT_MTU
    private var servicesDiscoveryStarted = false
    private var mtuFallbackRunnable: Runnable? = null

    private fun currentPayloadSize(): Int {
        return (negotiatedMtu - ATT_HEADER_SIZE - HEADER_SIZE)
            .coerceAtLeast(MIN_PAYLOAD_SIZE)
    }

    // =========================================================
    // SCANNING
    // =========================================================

    private var scanner: BluetoothLeScanner? = null
    private var scanning = false

    // =========================================================
    // MULTI-MESSAGE OUTBOUND QUEUE
    // =========================================================

    private data class QueuedPacket(
        val serialized: String,
        val messageId: String,
        val originDeviceId: String?,
        val excludeAddress: String?,
        val isRelay: Boolean,
        var retries: Int = 0
    )

    private val queueLock = Any()
    private val outboundQueue = ArrayDeque<QueuedPacket>()
    private var activeOutgoing: QueuedPacket? = null

    // =========================================================
    // BLE CHUNKING (OUTGOING)
    // =========================================================

    private var outgoingChunks: List<ByteArray> = emptyList()
    private var outgoingIndex = 0
    private var messageCounter = 0

    // =========================================================
    // PER-PEER INCOMING REASSEMBLY BUFFERS
    // =========================================================

    private data class IncomingKey(
        val sourceAddress: String,
        val wireMessageId: Int
    )

    private data class IncomingMessage(
        val totalPackets: Int,
        val packets: MutableMap<Int, ByteArray>,
        val createdAtMs: Long
    )

    private val incomingLock = Any()
    private val incomingMessages = LinkedHashMap<IncomingKey, IncomingMessage>()

    // =========================================================
    // MESH DEDUPLICATION
    // =========================================================

    private val receivedMeshMessageIds = LinkedHashSet<String>()

    private fun markMessageSeen(messageId: String): Boolean {
        synchronized(receivedMeshMessageIds) {
            if (receivedMeshMessageIds.contains(messageId)) {
                return false
            }

            receivedMeshMessageIds.add(messageId)

            while (receivedMeshMessageIds.size > MESSAGE_ID_MEMORY_LIMIT) {
                val oldest = receivedMeshMessageIds.firstOrNull() ?: break
                receivedMeshMessageIds.remove(oldest)
            }

            return true
        }
    }

    // =========================================================
    // QUEUE HELPERS
    // =========================================================

    private fun hasQueuedPackets(): Boolean {
        synchronized(queueLock) {
            return outboundQueue.isNotEmpty() || activeOutgoing != null
        }
    }

    private fun enqueuePacket(packet: QueuedPacket, atFront: Boolean = false) {
        synchronized(queueLock) {
            if (activeOutgoing?.messageId == packet.messageId) {
                return
            }
            if (outboundQueue.any { it.messageId == packet.messageId }) {
                return
            }

            while (outboundQueue.size >= MAX_OUTBOUND_QUEUE_SIZE) {
                // Prefer evicting the oldest relay packet so locally originated SOS messages survive.
                val relayIndex = outboundQueue.indexOfFirst { it.isRelay }
                if (relayIndex >= 0) {
                    outboundQueue.removeAt(relayIndex)
                } else {
                    outboundQueue.removeFirst()
                }
            }

            if (atFront) {
                outboundQueue.addFirst(packet)
            } else {
                outboundQueue.addLast(packet)
            }
        }
    }

    private fun pollNextQueuedPacket(
        connectedAddress: String?,
        connectedName: String?
    ): QueuedPacket? {
        synchronized(queueLock) {
            val iterator = outboundQueue.iterator()
            while (iterator.hasNext()) {
                val candidate = iterator.next()
                val excludedByAddress =
                    candidate.excludeAddress != null &&
                        connectedAddress != null &&
                        candidate.excludeAddress == connectedAddress
                val excludedByOrigin =
                    isOriginMatch(candidate.originDeviceId, connectedAddress, connectedName)

                if (!excludedByAddress && !excludedByOrigin) {
                    iterator.remove()
                    return candidate
                }
            }
            return null
        }
    }

    private fun isOriginMatch(
        originDeviceId: String?,
        deviceAddress: String?,
        deviceName: String?
    ): Boolean {
        if (originDeviceId.isNullOrBlank()) {
            return false
        }
        if (deviceAddress != null && deviceAddress.equals(originDeviceId, ignoreCase = true)) {
            return true
        }
        if (deviceName != null && deviceName.equals(originDeviceId, ignoreCase = true)) {
            return true
        }
        return false
    }

    // =========================================================
    // PERMISSIONS
    // =========================================================

    private fun hasBluetoothPermissions(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.BLUETOOTH_SCAN
            ) == PackageManager.PERMISSION_GRANTED &&
                ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.BLUETOOTH_ADVERTISE
                ) == PackageManager.PERMISSION_GRANTED &&
                ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.BLUETOOTH_CONNECT
                ) == PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.BLUETOOTH
            ) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun hasScanLocationPermissionIfRequired(): Boolean {
        // Android 10-11 (API 29-30) require location permission to deliver BLE scan results.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            return true
        }
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.ACCESS_COARSE_LOCATION
            ) == PackageManager.PERMISSION_GRANTED
    }

    // =========================================================
    // START
    // =========================================================

    fun isRunning(): Boolean = running

    @SuppressLint("MissingPermission")
    fun start() {
        if (running) {
            listener.onStatusChanged(
                "CrisisMesh node already active — SEND + RECEIVE enabled"
            )
            return
        }

        if (!hasBluetoothPermissions()) {
            listener.onError(
                "Bluetooth permissions not granted"
            )
            return
        }

        val adapter = bluetoothAdapter
        if (adapter == null) {
            listener.onError(
                "Bluetooth not available"
            )
            return
        }

        if (!adapter.isEnabled) {
            listener.onError(
                "Please turn Bluetooth ON"
            )
            return
        }

        running = true

        listener.onStatusChanged(
            "CrisisMesh node active — SEND + RECEIVE enabled"
        )

        startGattServer()
    }

    // =========================================================
    // GATT SERVER
    // =========================================================

    @SuppressLint("MissingPermission")
    private fun startGattServer() {
        gattServer?.close()

        gattServer =
            androidBluetoothManager.openGattServer(
                context,
                gattServerCallback
            )

        if (gattServer == null) {
            running = false
            listener.onError(
                "Could not start GATT server"
            )
            return
        }

        val service =
            BluetoothGattService(
                SERVICE_UUID,
                BluetoothGattService.SERVICE_TYPE_PRIMARY
            )

        val characteristic =
            BluetoothGattCharacteristic(
                SOS_CHARACTERISTIC_UUID,
                BluetoothGattCharacteristic.PROPERTY_WRITE or
                    BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
                BluetoothGattCharacteristic.PERMISSION_WRITE
            )

        service.addCharacteristic(characteristic)

        val success = gattServer?.addService(service) ?: false
        if (!success) {
            running = false
            listener.onError(
                "Could not add CrisisMesh service"
            )
        }
    }

    // =========================================================
    // GATT SERVER CALLBACK
    // =========================================================

    @SuppressLint("MissingPermission")
    private val gattServerCallback =
        object : BluetoothGattServerCallback() {

            override fun onServiceAdded(
                status: Int,
                service: BluetoothGattService
            ) {
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    listener.onStatusChanged("GATT server ready")
                    startAdvertising()
                } else {
                    running = false
                    listener.onError("GATT service failed: $status")
                }
            }

            override fun onConnectionStateChange(
                device: BluetoothDevice,
                status: Int,
                newState: Int
            ) {
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    listener.onStatusChanged(
                        "Peer connected: ${safeDeviceName(device)}"
                    )
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    listener.onStatusChanged("Peer disconnected")
                }
            }

            override fun onCharacteristicWriteRequest(
                device: BluetoothDevice,
                requestId: Int,
                characteristic: BluetoothGattCharacteristic,
                preparedWrite: Boolean,
                responseNeeded: Boolean,
                offset: Int,
                value: ByteArray
            ) {
                if (characteristic.uuid != SOS_CHARACTERISTIC_UUID) {
                    if (responseNeeded) {
                        gattServer?.sendResponse(
                            device,
                            requestId,
                            BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED,
                            offset,
                            null
                        )
                    }
                    return
                }

                if (responseNeeded) {
                    gattServer?.sendResponse(
                        device,
                        requestId,
                        BluetoothGatt.GATT_SUCCESS,
                        offset,
                        null
                    )
                }

                processIncomingPacket(
                    packet = value,
                    sourceAddress = device.address
                )
            }
        }

    // =========================================================
    // RECEIVE / REASSEMBLE BLE CHUNKS (PER-PEER BUFFERS)
    // =========================================================

    private fun processIncomingPacket(
        packet: ByteArray,
        sourceAddress: String
    ) {
        if (packet.size < HEADER_SIZE) {
            return
        }

        if (packet[0] != MAGIC) {
            return
        }

        val wireMessageId = packet[1].toInt() and 0xFF
        val sequence = packet[2].toInt() and 0xFF
        val totalPackets = packet[3].toInt() and 0xFF

        if (totalPackets <= 0 || sequence >= totalPackets) {
            return
        }

        val key = IncomingKey(sourceAddress, wireMessageId)
        val payload = packet.copyOfRange(HEADER_SIZE, packet.size)
        val now = SystemClock.elapsedRealtime()
        var completeBytes: ByteArray? = null
        var receivedCount = 0

        synchronized(incomingLock) {
            pruneExpiredIncomingLocked(now)

            val existing = incomingMessages[key]
            val current =
                if (
                    existing == null ||
                    existing.totalPackets != totalPackets ||
                    (now - existing.createdAtMs) > INCOMING_TIMEOUT_MS
                ) {
                    val fresh = IncomingMessage(
                        totalPackets = totalPackets,
                        packets = mutableMapOf(),
                        createdAtMs = now
                    )
                    while (incomingMessages.size >= MAX_CONCURRENT_INCOMING) {
                        val oldestKey = incomingMessages.entries.firstOrNull()?.key ?: break
                        incomingMessages.remove(oldestKey)
                    }
                    incomingMessages[key] = fresh
                    fresh
                } else {
                    existing
                }

            current.packets[sequence] = payload
            receivedCount = current.packets.size

            if (receivedCount == current.totalPackets) {
                val output = ByteArrayOutputStream()
                var missingChunk = false
                for (index in 0 until current.totalPackets) {
                    val chunk = current.packets[index]
                    if (chunk == null) {
                        missingChunk = true
                        break
                    }
                    output.write(chunk)
                }

                if (!missingChunk) {
                    incomingMessages.remove(key)
                    completeBytes = output.toByteArray()
                }
            }
        }

        listener.onStatusChanged(
            "Receiving SOS $receivedCount/$totalPackets"
        )

        val bytes = completeBytes ?: return
        val completeMessage = bytes.toString(Charsets.UTF_8)

        handleCompleteMeshMessage(
            rawMessage = completeMessage,
            sourceAddress = sourceAddress
        )
    }

    private fun pruneExpiredIncomingLocked(nowMs: Long) {
        val iterator = incomingMessages.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if ((nowMs - entry.value.createdAtMs) > INCOMING_TIMEOUT_MS) {
                iterator.remove()
            }
        }
    }

    // =========================================================
    // HANDLE COMPLETE MESH MESSAGE
    // =========================================================

    private fun handleCompleteMeshMessage(
        rawMessage: String,
        sourceAddress: String
    ) {
        val meshPacket = MeshPacket.parse(rawMessage)

        /*
         * Legacy messages are still displayed so the old
         * A -> B prototype remains compatible.
         */
        if (meshPacket == null) {
            listener.onMessageReceived(
                MeshPacket.create(rawMessage)
            )
            return
        }

        val messageId = meshPacket.messageId

        if (!markMessageSeen(messageId)) {
            listener.onStatusChanged(
                "Duplicate SOS ignored: $messageId"
            )
            Log.d(TAG_SOUND, "Duplicate message, buzzer suppressed: $messageId")
            return
        }

        // Play alert outside the deduplication lock.
        Log.d(TAG_SOUND, "Playing emergency alert for messageId=$messageId")
        EmergencyAlertSound.play()

        listener.onStatusChanged("SOS $messageId received")
        listener.onMessageReceived(meshPacket)

        /*
         * TTL decides whether this node may forward the SOS.
         */
        if (!meshPacket.canRelay()) {
            listener.onStatusChanged(
                "SOS $messageId stopped — TTL exhausted"
            )
            return
        }

        val relayPacket = meshPacket.createRelayPacket()
        if (!relayPacket.canRelay()) {
            listener.onStatusChanged(
                "SOS $messageId stopped — no relay hops remaining"
            )
            return
        }

        enqueuePacket(
            QueuedPacket(
                serialized = relayPacket.serialize(),
                messageId = relayPacket.messageId,
                originDeviceId = meshPacket.originDeviceId,
                excludeAddress = sourceAddress,
                isRelay = true
            )
        )

        listener.onStatusChanged(
            "SOS $messageId queued for automatic relay"
        )

        handler.postDelayed(
            {
                attemptPendingRelay()
            },
            RELAY_DELAY_MS
        )
    }

    // =========================================================
    // ADVERTISING (LEGACY 1M + EXTENDED CODED PHY)
    // =========================================================

    @SuppressLint("MissingPermission")
    private fun startAdvertising() {
        if (!hasBluetoothPermissions()) {
            return
        }

        val adapter = bluetoothAdapter
        if (adapter == null) {
            listener.onError("Bluetooth adapter unavailable")
            return
        }

        if (!adapter.isMultipleAdvertisementSupported) {
            listener.onError("BLE advertising not supported")
            return
        }

        advertiser = adapter.bluetoothLeAdvertiser
        if (advertiser == null) {
            listener.onError("BLE advertiser unavailable")
            return
        }

        startLegacyAdvertising()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            isCodedPhySupported() &&
            isExtendedAdvertisingSupported()
        ) {
            startExtendedCodedAdvertising()
        }
    }

    @SuppressLint("MissingPermission")
    private fun startLegacyAdvertising() {
        val settings =
            AdvertiseSettings.Builder()
                .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
                .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
                .setConnectable(true)
                .build()

        val data =
            AdvertiseData.Builder()
                .setIncludeDeviceName(false)
                .addServiceUuid(ParcelUuid(SERVICE_UUID))
                .build()

        val scanResponse =
            AdvertiseData.Builder()
                .setIncludeDeviceName(true)
                .build()

        try {
            advertiser?.startAdvertising(
                settings,
                data,
                scanResponse,
                advertiseCallback
            )
        } catch (error: Exception) {
            listener.onError("Advertising exception: ${error.message}")
        }
    }

    @RequiresApi(Build.VERSION_CODES.O)
    @SuppressLint("MissingPermission")
    private fun startExtendedCodedAdvertising() {
        val adv = advertiser ?: return

        val params =
            AdvertisingSetParameters.Builder()
                .setLegacyMode(false)
                .setConnectable(true)
                .setScannable(false)
                .setInterval(AdvertisingSetParameters.INTERVAL_LOW)
                .setTxPowerLevel(AdvertisingSetParameters.TX_POWER_HIGH)
                .setPrimaryPhy(BluetoothDevice.PHY_LE_CODED)
                .setSecondaryPhy(BluetoothDevice.PHY_LE_CODED)
                .build()

        val data =
            AdvertiseData.Builder()
                .setIncludeDeviceName(true)
                .addServiceUuid(ParcelUuid(SERVICE_UUID))
                .build()

        val callback = object : AdvertisingSetCallback() {
            override fun onAdvertisingSetStarted(
                advertisingSet: AdvertisingSet?,
                txPower: Int,
                status: Int
            ) {
                if (status == ADVERTISE_SUCCESS) {
                    Log.d(TAG_RANGE, "[Range] Extended Coded PHY advertising started (txPower=$txPower)")
                    listener.onStatusChanged("CrisisMesh advertising (1M + Coded PHY)")
                } else {
                    Log.w(TAG_RANGE, "[Range] Extended Coded PHY advertising failed: $status")
                    extendedAdvertisingCallback = null
                }
            }
        }

        extendedAdvertisingCallback = callback

        try {
            adv.startAdvertisingSet(params, data, null, null, null, callback)
        } catch (error: Exception) {
            extendedAdvertisingCallback = null
            Log.w(TAG_RANGE, "[Range] Extended advertising exception: ${error.message}")
        }
    }

    private val advertiseCallback =
        object : AdvertiseCallback() {
            override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
                listener.onStatusChanged("CrisisMesh advertising")
            }

            override fun onStartFailure(errorCode: Int) {
                listener.onError("Advertising failed: $errorCode")
            }
        }

    // =========================================================
    // MANUAL SCAN
    // =========================================================

    @SuppressLint("MissingPermission")
    fun startScan() {
        manualScanActive = true
        currentRangeState = RangePhyState.PHY_1M
        startScanInternal("Scanning for CrisisMesh peers...")
    }

    // =========================================================
    // AUTOMATIC RELAY / QUEUED SEND
    // =========================================================

    private fun attemptPendingRelay() {
        if (!running) {
            return
        }

        synchronized(queueLock) {
            if (activeOutgoing != null || outboundQueue.isEmpty()) {
                return
            }
        }

        val currentGatt = bluetoothGatt
        if (clientReady && currentGatt != null && remoteSosCharacteristic != null) {
            val next = pollNextQueuedPacket(
                connectedAddress = currentGatt.device.address,
                connectedName = safeDeviceName(currentGatt.device)
            )
            if (next != null) {
                listener.onStatusChanged("Relaying SOS through connected peer...")
                sendMeshPacket(next)
                return
            }
        }

        startRelayScan()
    }

    @SuppressLint("MissingPermission")
    private fun startRelayScan() {
        if (!running || !hasQueuedPackets()) {
            return
        }

        manualScanActive = false

        Log.d(TAG_RANGE, "[Range] Starting SOS peer discovery")
        Log.d(TAG_RANGE, "[Range] Current PHY: $currentRangeState")

        listener.onStatusChanged(
            "Searching for next CrisisMesh peer ($currentRangeState)..."
        )

        startScanInternal("Searching for next relay peer...")
    }

    // =========================================================
    // INTERNAL SCANNER
    // =========================================================

    @SuppressLint("MissingPermission")
    private fun startScanInternal(statusMessage: String) {
        if (!hasBluetoothPermissions()) {
            listener.onError("Bluetooth permissions not granted")
            return
        }

        if (!hasScanLocationPermissionIfRequired()) {
            listener.onError("Location permission required for BLE scanning on this Android version")
            return
        }

        val adapter = bluetoothAdapter
        if (adapter == null || !adapter.isEnabled) {
            listener.onError("Bluetooth is OFF")
            return
        }

        if (scanning) {
            return
        }

        // Don't start a new scan while already connecting to a peer.
        if (bluetoothGatt != null && !clientReady) {
            return
        }

        scanner = adapter.bluetoothLeScanner
        if (scanner == null) {
            listener.onError("BLE scanner unavailable")
            return
        }

        listener.onStatusChanged(statusMessage)

        val filter =
            ScanFilter.Builder()
                .setServiceUuid(ParcelUuid(SERVICE_UUID))
                .build()

        val settings = buildScanSettings()

        scanning = true
        scheduleScanTimeout()

        try {
            scanner?.startScan(
                listOf(filter),
                settings,
                scanCallback
            )
        } catch (error: Exception) {
            cancelScanTimeout()
            scanning = false
            listener.onError("Scan exception: ${error.message}")
        }
    }

    private fun buildScanSettings(): ScanSettings {
        val builder =
            ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && isCodedPhySupported()) {
            try {
                when (currentRangeState) {
                    RangePhyState.PHY_1M -> {
                        Log.d(TAG_RANGE, "[Range] Scanning on PHY: 1M")
                        builder.setLegacy(true)
                        builder.setPhy(BluetoothDevice.PHY_LE_1M)
                    }
                    RangePhyState.PHY_CODED_S2 -> {
                        Log.d(TAG_RANGE, "[Range] Scanning on PHY: Coded S=2")
                        builder.setLegacy(false)
                        builder.setPhy(BluetoothDevice.PHY_LE_CODED)
                    }
                    RangePhyState.PHY_CODED_S8 -> {
                        Log.d(TAG_RANGE, "[Range] Scanning on PHY: Coded S=8")
                        builder.setLegacy(false)
                        builder.setPhy(BluetoothDevice.PHY_LE_CODED)
                    }
                }
            } catch (error: Exception) {
                Log.w(TAG_RANGE, "[Range] Falling back to default scan settings: ${error.message}")
            }
        } else if (!isCodedPhySupported() && currentRangeState != RangePhyState.PHY_1M) {
            Log.d(TAG_RANGE, "[Range] Coded PHY not supported by this device")
            currentRangeState = RangePhyState.PHY_1M
        }

        return builder.build()
    }

    private fun scheduleScanTimeout() {
        cancelScanTimeout()
        val runnable = Runnable {
            if (scanning) {
                Log.d(TAG_RANGE, "[Range] No suitable peer found on $currentRangeState")
                stopScan()
                escalateRangeState()
            }
        }
        scanTimeoutRunnable = runnable
        handler.postDelayed(runnable, SCAN_TIMEOUT_MS)
    }

    private fun cancelScanTimeout() {
        scanTimeoutRunnable?.let { handler.removeCallbacks(it) }
        scanTimeoutRunnable = null
    }

    // =========================================================
    // SCAN CALLBACK
    // =========================================================

    @SuppressLint("MissingPermission")
    private val scanCallback =
        object : ScanCallback() {

            override fun onScanResult(
                callbackType: Int,
                result: ScanResult
            ) {
                val device = result.device
                val address = device.address
                val name = safeDeviceName(device, result.scanRecord?.deviceName)

                // For automatic relay (not manual scan), only accept a peer eligible for at least one queued packet.
                if (!manualScanActive && hasQueuedPackets()) {
                    val hasEligiblePacket = synchronized(queueLock) {
                        outboundQueue.any { candidate ->
                            val excludedByAddress =
                                candidate.excludeAddress != null &&
                                    candidate.excludeAddress == address
                            val excludedByOrigin =
                                isOriginMatch(candidate.originDeviceId, address, name)
                            !excludedByAddress && !excludedByOrigin
                        }
                    }
                    if (!hasEligiblePacket) {
                        return
                    }
                }

                // Capture the PHY state that discovered this peer BEFORE connecting.
                val discoveryRangeState = currentRangeState
                manualScanActive = false

                listener.onDeviceFound(name)
                Log.d(TAG_RANGE, "[Range] Peer discovered: $name (PHY=$discoveryRangeState)")

                stopScan()
                connectToDevice(device, discoveryRangeState)
            }

            override fun onScanFailed(errorCode: Int) {
                cancelScanTimeout()
                scanning = false

                listener.onError("Scan failed: $errorCode")

                if (running && hasQueuedPackets()) {
                    handler.postDelayed(
                        {
                            attemptPendingRelay()
                        },
                        RETRY_SCAN_DELAY_MS
                    )
                }
            }
        }

    // =========================================================
    // STOP SCAN
    // =========================================================

    @SuppressLint("MissingPermission")
    private fun stopScan() {
        cancelScanTimeout()

        if (!scanning) {
            return
        }

        try {
            scanner?.stopScan(scanCallback)
        } catch (_: Exception) {
        }

        scanning = false
    }

    // =========================================================
    // CONNECT OUTBOUND
    // =========================================================

    @SuppressLint("MissingPermission")
    private fun connectToDevice(
        device: BluetoothDevice,
        discoveryRangeState: RangePhyState
    ) {
        cancelMtuFallback()

        try {
            bluetoothGatt?.disconnect()
            bluetoothGatt?.close()
        } catch (_: Exception) {
        }

        bluetoothGatt = null
        remoteSosCharacteristic = null
        clientReady = false
        negotiatedMtu = DEFAULT_ATT_MTU
        servicesDiscoveryStarted = false
        activeConnectionRangeState = discoveryRangeState

        val name = safeDeviceName(device)
        listener.onStatusChanged("Connecting to $name...")

        try {
            bluetoothGatt =
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                    isCodedPhySupported() &&
                    discoveryRangeState != RangePhyState.PHY_1M
                ) {
                    device.connectGatt(
                        context,
                        false,
                        gattCallback,
                        BluetoothDevice.TRANSPORT_LE,
                        BluetoothDevice.PHY_LE_CODED_MASK
                    )
                } else {
                    device.connectGatt(
                        context,
                        false,
                        gattCallback,
                        BluetoothDevice.TRANSPORT_LE
                    )
                }
        } catch (error: Exception) {
            listener.onError("Connection exception: ${error.message}")
            scheduleRelayRetryIfNeeded()
        }
    }

    private fun cancelMtuFallback() {
        mtuFallbackRunnable?.let { handler.removeCallbacks(it) }
        mtuFallbackRunnable = null
    }

    @SuppressLint("MissingPermission")
    private fun beginServiceDiscovery(gatt: BluetoothGatt) {
        if (servicesDiscoveryStarted || bluetoothGatt !== gatt) {
            return
        }
        servicesDiscoveryStarted = true
        cancelMtuFallback()

        try {
            gatt.discoverServices()
        } catch (error: Exception) {
            listener.onError("Service discovery exception: ${error.message}")
        }
    }

    private fun scheduleRelayRetryIfNeeded() {
        if (running && hasQueuedPackets()) {
            handler.postDelayed(
                {
                    attemptPendingRelay()
                },
                RETRY_SCAN_DELAY_MS
            )
        }
    }

    // =========================================================
    // GATT CLIENT CALLBACK
    // =========================================================

    @SuppressLint("MissingPermission")
    private val gattCallback =
        object : BluetoothGattCallback() {

            override fun onConnectionStateChange(
                gatt: BluetoothGatt,
                status: Int,
                newState: Int
            ) {
                if (
                    status == BluetoothGatt.GATT_SUCCESS &&
                    newState == BluetoothProfile.STATE_CONNECTED
                ) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && isCodedPhySupported()) {
                        val phyOption = when (activeConnectionRangeState) {
                            RangePhyState.PHY_CODED_S2 -> BluetoothDevice.PHY_OPTION_S2
                            RangePhyState.PHY_CODED_S8 -> BluetoothDevice.PHY_OPTION_S8
                            RangePhyState.PHY_1M -> BluetoothDevice.PHY_OPTION_NO_PREFERRED
                        }
                        if (phyOption != BluetoothDevice.PHY_OPTION_NO_PREFERRED) {
                            try {
                                Log.d(TAG_RANGE, "[Range] Requesting preferred Coded PHY option for $activeConnectionRangeState")
                                gatt.setPreferredPhy(
                                    BluetoothDevice.PHY_LE_CODED_MASK,
                                    BluetoothDevice.PHY_LE_CODED_MASK,
                                    phyOption
                                )
                            } catch (error: Exception) {
                                Log.w(TAG_RANGE, "[Range] setPreferredPhy failed: ${error.message}")
                            }
                        }
                    }

                    listener.onStatusChanged(
                        "Connected — negotiating MTU..."
                    )

                    val mtuRequested = try {
                        gatt.requestMtu(REQUESTED_MTU)
                    } catch (_: Exception) {
                        false
                    }

                    if (mtuRequested) {
                        // Fall back to service discovery if the peer never replies to MTU request.
                        val fallback = Runnable {
                            Log.d(TAG_BLE, "MTU negotiation timed out; proceeding with MTU=$negotiatedMtu")
                            beginServiceDiscovery(gatt)
                        }
                        mtuFallbackRunnable = fallback
                        handler.postDelayed(fallback, MTU_FALLBACK_TIMEOUT_MS)
                    } else {
                        beginServiceDiscovery(gatt)
                    }
                } else if (
                    newState == BluetoothProfile.STATE_DISCONNECTED ||
                    status != BluetoothGatt.GATT_SUCCESS
                ) {
                    cancelMtuFallback()
                    clientReady = false
                    remoteSosCharacteristic = null
                    negotiatedMtu = DEFAULT_ATT_MTU
                    servicesDiscoveryStarted = false

                    requeueActiveOutgoingOnFailure()

                    listener.onDisconnected()

                    try {
                        gatt.close()
                    } catch (_: Exception) {
                    }

                    if (bluetoothGatt === gatt) {
                        bluetoothGatt = null
                    }

                    if (running && hasQueuedPackets()) {
                        listener.onStatusChanged(
                            "Peer connection lost — retrying relay"
                        )
                        scheduleRelayRetryIfNeeded()
                    }
                }
            }

            override fun onPhyUpdate(
                gatt: BluetoothGatt,
                txPhy: Int,
                rxPhy: Int,
                status: Int
            ) {
                Log.d(TAG_RANGE, "[Range] PHY updated: tx=$txPhy rx=$rxPhy status=$status")
            }

            override fun onMtuChanged(
                gatt: BluetoothGatt,
                mtu: Int,
                status: Int
            ) {
                cancelMtuFallback()

                if (status == BluetoothGatt.GATT_SUCCESS && mtu >= DEFAULT_ATT_MTU) {
                    negotiatedMtu = mtu
                    listener.onStatusChanged(
                        "BLE MTU negotiated: $mtu (payload ${currentPayloadSize()} B)"
                    )
                } else {
                    negotiatedMtu = DEFAULT_ATT_MTU
                }

                beginServiceDiscovery(gatt)
            }

            override fun onServicesDiscovered(
                gatt: BluetoothGatt,
                status: Int
            ) {
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    listener.onError("Service discovery failed: $status")
                    return
                }

                val service = gatt.getService(SERVICE_UUID)
                if (service == null) {
                    listener.onError("CrisisMesh service not found")
                    return
                }

                val characteristic = service.getCharacteristic(SOS_CHARACTERISTIC_UUID)
                if (characteristic == null) {
                    listener.onError("SOS characteristic not found")
                    return
                }

                remoteSosCharacteristic = characteristic
                clientReady = true

                listener.onStatusChanged("CrisisMesh connection ready")
                listener.onConnected(safeDeviceName(gatt.device))

                drainNextQueuedPacket(gatt)
            }

            override fun onCharacteristicWrite(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                status: Int
            ) {
                if (!clientReady || activeOutgoing == null) {
                    return
                }

                if (status != BluetoothGatt.GATT_SUCCESS) {
                    requeueActiveOutgoingOnFailure()
                    listener.onError("SOS packet failed: $status")
                    scheduleRelayRetryIfNeeded()
                    return
                }

                outgoingIndex++

                if (outgoingIndex < outgoingChunks.size) {
                    writeNextChunk()
                } else {
                    val finished = synchronized(queueLock) {
                        val done = activeOutgoing
                        activeOutgoing = null
                        done
                    }
                    clearOutgoingChunks()

                    Log.d(TAG_RANGE, "[Range] SOS transmission acknowledged (${finished?.messageId})")
                    Log.d(TAG_RANGE, "[Range] Returning to normal discovery state")
                    currentRangeState = RangePhyState.PHY_1M

                    listener.onStatusChanged("SOS transmitted successfully")

                    // Immediately drain any additional queued SOS packets.
                    drainNextQueuedPacket(gatt)
                }
            }
        }

    private fun drainNextQueuedPacket(gatt: BluetoothGatt) {
        synchronized(queueLock) {
            if (activeOutgoing != null || outboundQueue.isEmpty()) {
                return
            }
        }

        val next = pollNextQueuedPacket(
            connectedAddress = gatt.device.address,
            connectedName = safeDeviceName(gatt.device)
        )

        if (next != null) {
            listener.onStatusChanged("Sending queued SOS ${next.messageId}...")
            sendMeshPacket(next)
        } else if (hasQueuedPackets()) {
            // Remaining queued packets exclude this peer; search for another peer.
            scheduleRelayRetryIfNeeded()
        }
    }

    private fun requeueActiveOutgoingOnFailure() {
        val failed = synchronized(queueLock) {
            val current = activeOutgoing
            activeOutgoing = null
            current
        }
        clearOutgoingChunks()

        if (failed != null) {
            if (failed.retries < MAX_SEND_RETRIES) {
                failed.retries++
                enqueuePacket(failed, atFront = true)
            } else {
                Log.w(TAG_BLE, "Dropping SOS ${failed.messageId} after $MAX_SEND_RETRIES retries")
            }
        }
    }

    // =========================================================
    // SEND SOS
    // =========================================================

    fun sendSOS(message: String) {
        val meshPacket = MeshPacket.create(message)
        sendSOS(meshPacket)
    }

    fun sendSOS(meshPacket: MeshPacket) {
        markMessageSeen(meshPacket.messageId)

        val queued = QueuedPacket(
            serialized = meshPacket.serialize(),
            messageId = meshPacket.messageId,
            originDeviceId = null,
            excludeAddress = null,
            isRelay = false
        )

        listener.onStatusChanged("Created SOS ${meshPacket.messageId}")

        val currentGatt = bluetoothGatt
        val canSendNow =
            clientReady &&
                currentGatt != null &&
                remoteSosCharacteristic != null &&
                synchronized(queueLock) { activeOutgoing == null }

        if (canSendNow) {
            sendMeshPacket(queued)
            return
        }

        enqueuePacket(queued)
        currentRangeState = RangePhyState.PHY_1M

        listener.onStatusChanged(
            "No outbound peer ready — queued SOS (${queued.messageId}) and searching..."
        )

        if (!scanning && (bluetoothGatt == null || clientReady)) {
            startRelayScan()
        }
    }

    // =========================================================
    // SEND MESH PACKET
    // =========================================================

    @SuppressLint("MissingPermission")
    private fun sendMeshPacket(queued: QueuedPacket) {
        Log.d(TAG_RANGE, "[Range] SOS transmission started (${queued.messageId})")

        val gatt = bluetoothGatt
        val characteristic = remoteSosCharacteristic

        if (gatt == null || characteristic == null || !clientReady) {
            enqueuePacket(queued, atFront = true)
            clearOutgoingChunks()

            listener.onStatusChanged(
                "Outbound connection not ready — searching again..."
            )
            startRelayScan()
            return
        }

        val busy = synchronized(queueLock) {
            if (activeOutgoing != null || outgoingChunks.isNotEmpty()) {
                true
            } else {
                activeOutgoing = queued
                false
            }
        }

        if (busy) {
            enqueuePacket(queued)
            listener.onStatusChanged(
                "Another SOS is transmitting — queued ${queued.messageId}"
            )
            return
        }

        val bytes = queued.serialized.toByteArray(Charsets.UTF_8)
        if (bytes.isEmpty()) {
            synchronized(queueLock) { activeOutgoing = null }
            listener.onError("Mesh packet is empty")
            return
        }

        val payloadSize = currentPayloadSize()
        val totalPackets = (bytes.size + payloadSize - 1) / payloadSize

        if (totalPackets > 255) {
            synchronized(queueLock) { activeOutgoing = null }
            listener.onError("Mesh message is too large")
            return
        }

        val nextCounter = (messageCounter + 1) and 0xFF
        messageCounter = if (nextCounter == 0) 1 else nextCounter

        val chunks = mutableListOf<ByteArray>()
        for (sequence in 0 until totalPackets) {
            val start = sequence * payloadSize
            val end = minOf(start + payloadSize, bytes.size)
            val payload = bytes.copyOfRange(start, end)

            val packet = ByteArray(HEADER_SIZE + payload.size)
            packet[0] = MAGIC
            packet[1] = messageCounter.toByte()
            packet[2] = sequence.toByte()
            packet[3] = totalPackets.toByte()

            System.arraycopy(payload, 0, packet, HEADER_SIZE, payload.size)
            chunks.add(packet)
        }

        outgoingChunks = chunks
        outgoingIndex = 0

        listener.onStatusChanged("Sending SOS 1/$totalPackets (payload ${payloadSize} B)...")
        writeNextChunk()
    }

    // =========================================================
    // WRITE NEXT CHUNK
    // =========================================================

    @SuppressLint("MissingPermission")
    private fun writeNextChunk() {
        if (outgoingIndex >= outgoingChunks.size) {
            return
        }

        val gatt = bluetoothGatt
        val characteristic = remoteSosCharacteristic

        if (gatt == null || characteristic == null || !clientReady) {
            requeueActiveOutgoingOnFailure()
            listener.onError("Connection lost while sending SOS")
            scheduleRelayRetryIfNeeded()
            return
        }

        val packet = outgoingChunks[outgoingIndex]
        val writeType =
            if ((characteristic.properties and BluetoothGattCharacteristic.PROPERTY_WRITE) != 0) {
                BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            } else {
                BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
            }

        listener.onStatusChanged(
            "Sending SOS ${outgoingIndex + 1}/${outgoingChunks.size}..."
        )

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val result = gatt.writeCharacteristic(characteristic, packet, writeType)
            if (result != android.bluetooth.BluetoothStatusCodes.SUCCESS) {
                requeueActiveOutgoingOnFailure()
                listener.onError("Could not send SOS packet: $result")
                scheduleRelayRetryIfNeeded()
            }
        } else {
            @Suppress("DEPRECATION")
            characteristic.value = packet

            @Suppress("DEPRECATION")
            characteristic.writeType = writeType

            @Suppress("DEPRECATION")
            val success = gatt.writeCharacteristic(characteristic)
            if (!success) {
                requeueActiveOutgoingOnFailure()
                listener.onError("Could not send SOS packet")
                scheduleRelayRetryIfNeeded()
            }
        }
    }

    // =========================================================
    // HELPERS
    // =========================================================

    @SuppressLint("MissingPermission")
    private fun safeDeviceName(
        device: BluetoothDevice,
        fallbackName: String? = null
    ): String {
        return try {
            device.name ?: fallbackName ?: "CrisisMesh device"
        } catch (_: SecurityException) {
            fallbackName ?: "CrisisMesh device"
        }
    }

    private fun clearOutgoingChunks() {
        outgoingChunks = emptyList()
        outgoingIndex = 0
    }

    // =========================================================
    // STOP
    // =========================================================

    @SuppressLint("MissingPermission")
    fun stop() {
        running = false
        manualScanActive = false

        stopScan()
        cancelMtuFallback()
        handler.removeCallbacksAndMessages(null)

        try {
            advertiser?.stopAdvertising(advertiseCallback)
        } catch (_: Exception) {
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            extendedAdvertisingCallback?.let { callback ->
                try {
                    advertiser?.stopAdvertisingSet(callback)
                } catch (_: Exception) {
                }
            }
        }
        extendedAdvertisingCallback = null
        advertiser = null

        try {
            bluetoothGatt?.disconnect()
            bluetoothGatt?.close()
        } catch (_: Exception) {
        }

        bluetoothGatt = null
        remoteSosCharacteristic = null
        clientReady = false
        negotiatedMtu = DEFAULT_ATT_MTU
        servicesDiscoveryStarted = false
        currentRangeState = RangePhyState.PHY_1M
        activeConnectionRangeState = RangePhyState.PHY_1M

        try {
            gattServer?.close()
        } catch (_: Exception) {
        }

        gattServer = null
        scanner = null

        synchronized(queueLock) {
            outboundQueue.clear()
            activeOutgoing = null
        }

        synchronized(incomingLock) {
            incomingMessages.clear()
        }

        clearOutgoingChunks()

        synchronized(receivedMeshMessageIds) {
            receivedMeshMessageIds.clear()
        }
    }
}
