package com.crisismesh.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat

/**
 * Foreground service hosting [BluetoothManager] and [GatewayUploader] so the
 * CrisisMesh node keeps advertising, scanning, relaying, and uploading SOS
 * packets even when [MainActivity] is backgrounded or closed.
 */
class MeshForegroundService : Service() {

    companion object {
        private const val TAG = "CrisisMesh-Service"
        private const val CHANNEL_ID = "crisismesh_mesh_channel"
        private const val NOTIFICATION_ID = 1001

        const val ACTION_START = "com.crisismesh.app.action.START_MESH"
        const val ACTION_STOP = "com.crisismesh.app.action.STOP_MESH"
    }

    inner class LocalBinder : Binder() {
        fun getService(): MeshForegroundService = this@MeshForegroundService
    }

    private val binder = LocalBinder()

    private lateinit var bluetoothManager: BluetoothManager
    private lateinit var gatewayUploader: GatewayUploader

    private var uiBluetoothListener: BluetoothManager.Listener? = null
    private var uiUploadListener: GatewayUploader.Listener? = null

    @Volatile
    var latestStatus: String = "Starting..."
        private set

    @Volatile
    var latestCloudStatus: String = "☁️ Server: Waiting..."
        private set

    @Volatile
    var latestReceivedPacket: MeshPacket? = null
        private set

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()

        gatewayUploader = GatewayUploader(this, object : GatewayUploader.Listener {
            override fun onUploadStatusChanged(message: String) {
                latestCloudStatus = message
                uiUploadListener?.onUploadStatusChanged(message)
            }
        })

        bluetoothManager = BluetoothManager(this, object : BluetoothManager.Listener {
            override fun onStatusChanged(status: String) {
                latestStatus = status
                LocationHub.updateMeshStatus(status)
                updateNotification(status)
                uiBluetoothListener?.onStatusChanged(status)
            }

            override fun onDeviceFound(deviceName: String) {
                uiBluetoothListener?.onDeviceFound(deviceName)
            }

            override fun onConnected(deviceName: String) {
                updateNotification("Connected to $deviceName")
                uiBluetoothListener?.onConnected(deviceName)
            }

            override fun onDisconnected() {
                updateNotification("Mesh active — listening for SOS")
                uiBluetoothListener?.onDisconnected()
            }

            override fun onMessageReceived(packet: MeshPacket) {
                latestReceivedPacket = packet
                LocationHub.addSosPacket(packet)
                gatewayUploader.processPacket(packet)
                updateNotification("🚨 SOS received from ${packet.originDeviceId}")
                uiBluetoothListener?.onMessageReceived(packet)
            }

            override fun onError(message: String) {
                latestStatus = message
                updateNotification("Error: $message")
                uiBluetoothListener?.onError(message)
            }
        })
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            Log.d(TAG, "Stop requested via intent")
            latestStatus = "Stopped"
            uiBluetoothListener?.onStatusChanged(latestStatus)
            stopMesh()
            stopForegroundCompat()
            stopSelf()
            return START_NOT_STICKY
        }

        if (!promoteToForeground("CrisisMesh node active — SEND + RECEIVE enabled")) {
            stopSelf()
            return START_NOT_STICKY
        }

        startMesh()
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder = binder

    fun attachListeners(
        bluetoothListener: BluetoothManager.Listener,
        uploadListener: GatewayUploader.Listener
    ) {
        uiBluetoothListener = bluetoothListener
        uiUploadListener = uploadListener
    }

    fun detachListeners() {
        uiBluetoothListener = null
        uiUploadListener = null
    }

    fun startMesh() {
        if (::bluetoothManager.isInitialized && !bluetoothManager.isRunning()) {
            bluetoothManager.start()
        }
    }

    fun stopMesh() {
        if (::bluetoothManager.isInitialized) {
            bluetoothManager.stop()
        }
    }

    fun startScan() {
        if (::bluetoothManager.isInitialized) {
            bluetoothManager.startScan()
        }
    }

    fun sendSOS(packet: MeshPacket) {
        gatewayUploader.processPacket(packet)
        if (::bluetoothManager.isInitialized) {
            bluetoothManager.sendSOS(packet)
        }
    }

    fun isMeshRunning(): Boolean {
        return ::bluetoothManager.isInitialized && bluetoothManager.isRunning()
    }

    private fun promoteToForeground(contentText: String): Boolean {
        val notification = buildNotification(contentText)
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            true
        } catch (error: Exception) {
            Log.e(TAG, "Unable to start foreground service: ${error.message}")
            uiBluetoothListener?.onError("Could not start background mesh service: ${error.message}")
            false
        }
    }

    private fun stopForegroundCompat() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "CrisisMesh Background Relay",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Keeps BLE SOS advertising, scanning, and relaying active"
                setShowBadge(false)
            }
            val manager = getSystemService(NotificationManager::class.java)
            manager?.createNotificationChannel(channel)
        }
    }

    private fun updateNotification(text: String) {
        val manager = getSystemService(NotificationManager::class.java)
        manager?.notify(NOTIFICATION_ID, buildNotification(text))
    }

    private fun buildNotification(text: String): Notification {
        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPendingIntent = PendingIntent.getActivity(
            this,
            0,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, MeshForegroundService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPendingIntent = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("CrisisMesh Active")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openPendingIntent)
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                "Stop",
                stopPendingIntent
            )
            .build()
    }

    override fun onDestroy() {
        detachListeners()
        stopMesh()
        super.onDestroy()
    }
}
