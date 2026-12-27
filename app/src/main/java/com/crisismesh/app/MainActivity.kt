package com.crisismesh.app

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager as AndroidBluetoothManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Color
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.provider.Settings
import android.util.Log
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Space
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private var meshService: MeshForegroundService? = null
    private var serviceBound = false
    private var bindRequested = false

    // =========================================================
    // UI COMPONENTS
    // =========================================================

    private lateinit var bluetoothStatus: TextView
    private lateinit var locationStatus: TextView
    private lateinit var cloudStatus: TextView
    private lateinit var sosStatus: TextView
    private lateinit var customMessageInput: EditText
    private lateinit var receivedMessage: TextView

    private lateinit var messageSpinner: Spinner
    private lateinit var sendSosButton: Button
    private lateinit var scanButton: Button
    private lateinit var viewMapButton: Button
    private lateinit var viewSenderMapButton: Button

    // =========================================================
    // LOCATION DATA
    // =========================================================

    private var currentLatitude: Double? = null
    private var currentLongitude: Double? = null
    private var currentAccuracy: Float? = null
    private var latestReceivedPacket: MeshPacket? = null

    private val predefinedMessages = arrayOf(
        "Select Emergency Message",
        "🚨 Medical Emergency",
        "🆘 Person Trapped",
        "🔥 Fire Emergency",
        "💧 Need Water",
        "🍱 Need Food",
        "💊 Need Medicine",
        "👥 Need Rescue Team",
        "📍 Need Evacuation",
        "⚠️ General Emergency",
        "📝 Custom Message"
    )

    // =========================================================
    // BLUETOOTH PERMISSION LAUNCHER
    // =========================================================

    private val bluetoothPermissionLauncher =
        registerForActivityResult(
            ActivityResultContracts.RequestMultiplePermissions()
        ) { permissions ->

            val btRequiredGranted =
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    isPermissionGranted(Manifest.permission.BLUETOOTH_SCAN) &&
                        isPermissionGranted(Manifest.permission.BLUETOOTH_ADVERTISE) &&
                        isPermissionGranted(Manifest.permission.BLUETOOTH_CONNECT)
                } else {
                    isPermissionGranted(Manifest.permission.BLUETOOTH) &&
                        isPermissionGranted(Manifest.permission.BLUETOOTH_ADMIN) &&
                        (isPermissionGranted(Manifest.permission.ACCESS_FINE_LOCATION) ||
                            isPermissionGranted(Manifest.permission.ACCESS_COARSE_LOCATION))
                }

            if (btRequiredGranted) {
                startCrisisMesh()
            } else {
                val deniedList = permissions.filterValues { !it }.keys
                Log.w("MainActivity", "Missing required permissions: $deniedList")

                bluetoothStatus.text =
                    "Bluetooth: Nearby device permission required"

                Toast.makeText(
                    this,
                    "Please allow Nearby Devices permission",
                    Toast.LENGTH_LONG
                ).show()
            }
        }

    // =========================================================
    // LOCATION PERMISSION LAUNCHER
    // =========================================================

    private val locationPermissionLauncher =
        registerForActivityResult(
            ActivityResultContracts.RequestMultiplePermissions()
        ) { permissions ->

            val fineGranted =
                permissions[
                    Manifest.permission.ACCESS_FINE_LOCATION
                ] == true

            val coarseGranted =
                permissions[
                    Manifest.permission.ACCESS_COARSE_LOCATION
                ] == true

            if (fineGranted || coarseGranted) {

                fetchCurrentLocation()

            } else {

                locationStatus.text =
                    "Location permission denied"

                Toast.makeText(
                    this,
                    "Location permission is required for SOS coordinates",
                    Toast.LENGTH_LONG
                ).show()
            }
        }

    // =========================================================
    // BLUETOOTH ENABLE LAUNCHER
    // =========================================================

    private val bluetoothEnableLauncher =
        registerForActivityResult(
            ActivityResultContracts.StartActivityForResult()
        ) {

            if (isBluetoothEnabled()) {

                startCrisisMesh()

            } else {

                bluetoothStatus.text =
                    "Bluetooth: OFF"
            }
        }

    // =========================================================
    // FOREGROUND SERVICE BINDING & LISTENERS
    // =========================================================

    private val uploadListener = object : GatewayUploader.Listener {
        override fun onUploadStatusChanged(message: String) {
            runOnUiThread {
                cloudStatus.text = message
            }
        }
    }

    private val bluetoothListener = object : BluetoothManager.Listener {

        override fun onStatusChanged(status: String) {
            runOnUiThread {
                bluetoothStatus.text = "Bluetooth: $status"

                if (
                    status.contains("CrisisMesh connection ready", ignoreCase = true) ||
                    status.contains("CrisisMesh ready", ignoreCase = true)
                ) {
                    sendSosButton.isEnabled = true
                    sosStatus.text = "SOS ready — CrisisMesh peer connected"
                    scanButton.text = "CONNECTED TO CRISIS MESH PEER"
                }
            }
        }

        override fun onDeviceFound(deviceName: String) {
            runOnUiThread {
                bluetoothStatus.text = "Bluetooth: Found $deviceName"
                scanButton.text = "DEVICE FOUND — CONNECTING..."
                sosStatus.text = "Connecting to $deviceName..."
            }
        }

        override fun onConnected(deviceName: String) {
            runOnUiThread {
                bluetoothStatus.text = "Bluetooth: Connected to $deviceName"
                sosStatus.text = "SOS ready — connected to $deviceName"
                sendSosButton.isEnabled = true
                scanButton.text = "CONNECTED TO CRISIS MESH PEER"

                Toast.makeText(
                    this@MainActivity,
                    "CrisisMesh peer connected",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }

        override fun onDisconnected() {
            runOnUiThread {
                bluetoothStatus.text = "Bluetooth: Not connected"
                sosStatus.text = "SOS prepared — scan for a nearby device"
                sendSosButton.isEnabled = true
                scanButton.text = "SCAN FOR NEARBY DEVICES"
            }
        }

        override fun onMessageReceived(packet: MeshPacket) {
            runOnUiThread {
                renderReceivedPacket(packet, showToast = true)
            }
        }

        override fun onError(message: String) {
            runOnUiThread {
                bluetoothStatus.text = "Bluetooth: $message"
                sendSosButton.isEnabled = true
            }
        }
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val service = (binder as? MeshForegroundService.LocalBinder)?.getService() ?: return
            meshService = service
            serviceBound = true
            service.attachListeners(bluetoothListener, uploadListener)

            bluetoothStatus.text = "Bluetooth: ${service.latestStatus}"
            cloudStatus.text = service.latestCloudStatus
            service.latestReceivedPacket?.let { packet ->
                renderReceivedPacket(packet, showToast = false)
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            serviceBound = false
            meshService = null
        }
    }

    private fun renderReceivedPacket(packet: MeshPacket, showToast: Boolean) {
        bluetoothStatus.text = "Bluetooth: SOS received"
        sosStatus.text = "🚨 SOS RECEIVED"

        val time = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())

        receivedMessage.text =
            """
            From: ${packet.originDeviceId}
            SOS ID: ${packet.messageId}
            Hops: ${packet.hopCount}
            Time: $time
            
            ${packet.message}
            """.trimIndent()

        latestReceivedPacket = packet
        viewSenderMapButton.visibility = View.VISIBLE

        if (showToast) {
            Toast.makeText(
                this@MainActivity,
                "🚨 SOS RECEIVED from ${packet.originDeviceId}",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    // =========================================================
    // ON CREATE / START / STOP
    // =========================================================

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        createUI()

        // Start Bluetooth permissions flow & foreground mesh service
        requestBluetoothPermissions()
    }

    private fun bindMeshService() {
        if (bindRequested) {
            return
        }
        val intent = Intent(this, MeshForegroundService::class.java)
        bindRequested = bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
    }

    private fun unbindMeshService() {
        if (bindRequested || serviceBound) {
            try {
                meshService?.detachListeners()
                unbindService(serviceConnection)
            } catch (_: IllegalArgumentException) {
            }
            bindRequested = false
            serviceBound = false
            meshService = null
        }
    }

    override fun onStart() {
        super.onStart()
        bindMeshService()
    }

    override fun onStop() {
        unbindMeshService()
        super.onStop()
    }

    // =========================================================
    // CREATE UI
    // =========================================================

    private fun createUI() {

        val scrollView =
            ScrollView(this)

        val root =
            LinearLayout(this)

        root.orientation =
            LinearLayout.VERTICAL

        root.setPadding(
            32,
            24,
            32,
            40
        )

        root.setBackgroundColor(
            Color.parseColor("#0B0B0B")
        )

        ViewCompat.setOnApplyWindowInsetsListener(root) { view, windowInsets ->
            val insets = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(insets.left + 32, insets.top + 24, insets.right + 32, insets.bottom + 40)
            windowInsets
        }

        // =====================================================
        // TITLE
        // =====================================================

        val title =
            TextView(this)

        title.text =
            "CRISIS MESH"

        title.textSize =
            32f

        title.setTextColor(
            android.graphics.Color.WHITE
        )

        title.setTypeface(
            null,
            android.graphics.Typeface.BOLD
        )

        root.addView(title)

        // =====================================================
        // SUBTITLE
        // =====================================================

        val subtitle =
            TextView(this)

        subtitle.text =
            "Offline Emergency Communication"

        subtitle.textSize =
            18f

        subtitle.setTextColor(
            android.graphics.Color.LTGRAY
        )

        root.addView(subtitle)

        addSpace(
            root,
            25
        )

        // =====================================================
        // NETWORK STATUS
        // =====================================================

        val networkTitle =
            TextView(this)

        networkTitle.text =
            "NETWORK STATUS"

        networkTitle.textSize =
            16f

        networkTitle.setTextColor(
            android.graphics.Color.LTGRAY
        )

        root.addView(networkTitle)

        val networkStatus =
            TextView(this)

        networkStatus.text =
            "●  Offline Mesh Mode"

        networkStatus.textSize =
            20f

        networkStatus.setTextColor(
            android.graphics.Color.rgb(
                70,
                200,
                90
            )
        )

        root.addView(networkStatus)

        // =====================================================
        // CLOUD STATUS
        // =====================================================

        cloudStatus =
            TextView(this)

        cloudStatus.text =
            "☁️ Server: Waiting..."

        cloudStatus.textSize =
            18f

        cloudStatus.setTextColor(
            Color.WHITE
        )

        root.addView(cloudStatus)

        // =====================================================
        // BLUETOOTH
        // =====================================================

        bluetoothStatus =
            TextView(this)

        bluetoothStatus.text =
            "Bluetooth: Starting..."

        bluetoothStatus.textSize =
            18f

        bluetoothStatus.setTextColor(
            android.graphics.Color.WHITE
        )

        root.addView(bluetoothStatus)

        addSpace(
            root,
            25
        )

        // =====================================================
        // LOCATION
        // =====================================================

        val locationTitle =
            TextView(this)

        locationTitle.text =
            "YOUR LOCATION"

        locationTitle.textSize =
            16f

        locationTitle.setTextColor(
            android.graphics.Color.LTGRAY
        )

        root.addView(locationTitle)

        locationStatus =
            TextView(this)

        locationStatus.text =
            "Location not acquired"

        locationStatus.textSize =
            18f

        locationStatus.setTextColor(
            android.graphics.Color.WHITE
        )

        root.addView(locationStatus)

        val locationButton =
            Button(this)

        locationButton.text =
            "GET LOCATION"

        locationButton.setBackgroundColor(Color.parseColor("#262626"))
        locationButton.setTextColor(Color.WHITE)

        locationButton.setOnClickListener {

            requestLocationPermission()
        }

        root.addView(locationButton)

        addSpace(
            root,
            20
        )

        // =====================================================
        // EMERGENCY
        // =====================================================

        val emergencyTitle =
            TextView(this)

        emergencyTitle.text =
            "EMERGENCY"

        emergencyTitle.textSize =
            16f

        emergencyTitle.setTextColor(
            android.graphics.Color.LTGRAY
        )

        root.addView(emergencyTitle)

        sosStatus =
            TextView(this)

        sosStatus.text =
            "SOS prepared — scan for a nearby device"

        sosStatus.textSize =
            18f

        sosStatus.setTextColor(
            android.graphics.Color.WHITE
        )

        root.addView(sosStatus)

        addSpace(
            root,
            12
        )

        // =====================================================
        // PREDEFINED MESSAGES
        // =====================================================

        val spinnerTitle =
            TextView(this)

        spinnerTitle.text =
            "SELECT MESSAGE"

        spinnerTitle.textSize =
            14f

        spinnerTitle.setTextColor(
            Color.LTGRAY
        )

        root.addView(spinnerTitle)

        messageSpinner =
            Spinner(this)

        val adapter =
            ArrayAdapter(
                this,
                android.R.layout.simple_spinner_item,
                predefinedMessages
            )

        adapter.setDropDownViewResource(
            android.R.layout.simple_spinner_dropdown_item
        )

        messageSpinner.adapter =
            adapter

        messageSpinner.setBackgroundColor(
            Color.WHITE
        )

        root.addView(messageSpinner)

        addSpace(
            root,
            12
        )

        // =====================================================
        // CUSTOM MESSAGE INPUT
        // =====================================================

        customMessageInput = EditText(this)
        customMessageInput.hint = "Type your custom message here..."
        customMessageInput.setTextColor(Color.WHITE)
        customMessageInput.setHintTextColor(Color.GRAY)
        customMessageInput.visibility = View.GONE
        root.addView(customMessageInput)

        messageSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (predefinedMessages[position] == "📝 Custom Message") {
                    customMessageInput.visibility = View.VISIBLE
                } else {
                    customMessageInput.visibility = View.GONE
                }
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        addSpace(
            root,
            12
        )

        // =====================================================
        // SEND SOS
        // =====================================================

        sendSosButton =
            Button(this)

        sendSosButton.text =
            "SEND SOS"

        sendSosButton.isEnabled =
            true

        sendSosButton.setBackgroundColor(Color.parseColor("#DC2626"))
        sendSosButton.setTextColor(Color.WHITE)

        sendSosButton.setOnClickListener {

            sendSOS()
        }

        root.addView(sendSosButton)

        addSpace(
            root,
            8
        )

        // =====================================================
        // SCAN
        // =====================================================

        scanButton =
            Button(this)

        scanButton.text =
            "SCAN PEERS"

        scanButton.setBackgroundColor(Color.parseColor("#262626"))
        scanButton.setTextColor(Color.WHITE)

        scanButton.setOnClickListener {
            sendSosButton.isEnabled = true

            val service = meshService
            if (service == null) {
                sosStatus.text = "Starting mesh service..."
                startCrisisMesh()
                return@setOnClickListener
            }

            sosStatus.text =
                "Searching for nearby CrisisMesh devices..."

            service.startScan()
        }

        root.addView(scanButton)

        addSpace(
            root,
            12
        )

        // =====================================================
        // VIEW MAP
        // =====================================================

        viewMapButton =
            Button(this)

        viewMapButton.text =
            "OFFLINE MAP"

        viewMapButton.setBackgroundColor(Color.parseColor("#262626"))
        viewMapButton.setTextColor(Color.WHITE)

        viewMapButton.setOnClickListener {

            val intent =
                Intent(
                    this,
                    OfflineMapActivity::class.java
                )

            startActivity(intent)
        }

        root.addView(viewMapButton)

        addSpace(
            root,
            25
        )

        // =====================================================
        // LAST RECEIVED EMERGENCY
        // =====================================================

        val receivedTitle =
            TextView(this)

        receivedTitle.text =
            "LAST RECEIVED EMERGENCY"

        receivedTitle.textSize =
            14f

        receivedTitle.setTextColor(
            Color.parseColor("#A3A3A3")
        )

        root.addView(receivedTitle)

        addSpace(
            root,
            8
        )

        receivedMessage =
            TextView(this)

        receivedMessage.text =
            "No SOS messages received yet."

        receivedMessage.textSize =
            15f

        receivedMessage.setTextColor(
            android.graphics.Color.WHITE
        )

        receivedMessage.setPadding(
            20,
            20,
            20,
            20
        )

        receivedMessage.setBackgroundColor(
            Color.parseColor("#141414")
        )

        root.addView(receivedMessage)

        addSpace(root, 10)

        viewSenderMapButton = Button(this)
        viewSenderMapButton.text = "VIEW SENDER LOCATION ON MAP"
        viewSenderMapButton.setBackgroundColor(Color.parseColor("#262626"))
        viewSenderMapButton.setTextColor(Color.WHITE)
        viewSenderMapButton.visibility = View.GONE
        viewSenderMapButton.setOnClickListener {
            val pkt = latestReceivedPacket
            if (pkt != null) {
                val loc = MeshLocationUtils.extractLocation(pkt.message)
                val intent = Intent(this, OfflineMapActivity::class.java)
                if (loc != null) {
                    intent.putExtra("EXTRA_LAT", loc.latitude)
                    intent.putExtra("EXTRA_LON", loc.longitude)
                }
                startActivity(intent)
            } else {
                Toast.makeText(this, "No SOS message received yet", Toast.LENGTH_SHORT).show()
            }
        }
        root.addView(viewSenderMapButton)

        // =====================================================
        // SET CONTENT
        // =====================================================

        scrollView.addView(root)

        setContentView(scrollView)
    }

    // =========================================================
    // REQUEST LOCATION PERMISSION
    // =========================================================

    private fun requestLocationPermission() {

        val permissions =
            arrayOf(
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION
            )

        val missing =
            permissions.filter {

                ContextCompat.checkSelfPermission(
                    this,
                    it
                ) != PackageManager.PERMISSION_GRANTED
            }

        if (missing.isNotEmpty()) {

            locationPermissionLauncher.launch(
                missing.toTypedArray()
            )

        } else {

            fetchCurrentLocation()
        }
    }

    // =========================================================
    // FETCH CURRENT LOCATION
    // =========================================================

    private fun fetchCurrentLocation() {

        val fineGranted =
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.ACCESS_FINE_LOCATION
            ) == PackageManager.PERMISSION_GRANTED

        val coarseGranted =
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.ACCESS_COARSE_LOCATION
            ) == PackageManager.PERMISSION_GRANTED

        if (!fineGranted && !coarseGranted) {

            locationStatus.text =
                "Location permission required"

            return
        }

        val locationManager =
            getSystemService(
                LOCATION_SERVICE
            ) as LocationManager

        val gpsEnabled =
            try {
                locationManager.isProviderEnabled(
                    LocationManager.GPS_PROVIDER
                )
            } catch (_: Exception) {
                false
            }

        val networkEnabled =
            try {
                locationManager.isProviderEnabled(
                    LocationManager.NETWORK_PROVIDER
                )
            } catch (_: Exception) {
                false
            }

        if (!gpsEnabled && !networkEnabled) {

            locationStatus.text =
                "Location is OFF"

            Toast.makeText(
                this,
                "Please turn ON Location",
                Toast.LENGTH_LONG
            ).show()

            try {

                startActivity(
                    Intent(
                        Settings.ACTION_LOCATION_SOURCE_SETTINGS
                    )
                )

            } catch (_: Exception) {
            }

            return
        }

        locationStatus.text =
            "Acquiring location..."

        /*
         * First check cached locations.
         *
         * This is especially useful when GPS needs
         * a few seconds to get a fresh fix.
         */
        val cached =
            getBestLastKnownLocation(
                locationManager
            )

        if (cached != null) {

            handleLocation(cached)

            /*
             * Continue requesting a fresh location
             * below.
             */
        }

        if (
            Build.VERSION.SDK_INT >=
            Build.VERSION_CODES.R
        ) {

            /*
             * Try GPS first.
             */
            if (gpsEnabled) {

                try {

                    locationManager.getCurrentLocation(
                        LocationManager.GPS_PROVIDER,
                        null,
                        mainExecutor
                    ) { location ->

                        if (location != null) {

                            handleLocation(
                                location
                            )

                        } else {

                            /*
                             * GPS did not provide a fix.
                             * Try network.
                             */
                            if (networkEnabled) {

                                tryNetworkLocation(
                                    locationManager
                                )
                            } else if (cached == null) {

                                locationStatus.text =
                                    "Unable to acquire location"
                            }
                        }
                    }

                    return

                } catch (
                    e: SecurityException
                ) {

                    locationStatus.text =
                        "Location permission error"

                    return
                }
            }

            /*
             * GPS is unavailable.
             * Try network provider.
             */
            if (networkEnabled) {

                tryNetworkLocation(
                    locationManager
                )

            } else if (cached == null) {

                locationStatus.text =
                    "Unable to acquire location"
            }

        } else {

            /*
             * Android versions below API 30.
             */
            if (cached == null) {

                locationStatus.text =
                    "Unable to acquire location"
            }
        }
    }

    // =========================================================
    // NETWORK LOCATION
    // =========================================================

    private fun tryNetworkLocation(
        locationManager: LocationManager
    ) {

        if (
            Build.VERSION.SDK_INT <
            Build.VERSION_CODES.R
        ) {

            return
        }

        try {

            locationManager.getCurrentLocation(
                LocationManager.NETWORK_PROVIDER,
                null,
                mainExecutor
            ) { location ->

                if (location != null) {

                    handleLocation(
                        location
                    )

                } else {

                    val cached =
                        getBestLastKnownLocation(
                            locationManager
                        )

                    if (cached != null) {

                        handleLocation(
                            cached
                        )

                    } else {

                        locationStatus.text =
                            "Unable to acquire location"
                    }
                }
            }

        } catch (
            e: SecurityException
        ) {

            locationStatus.text =
                "Location permission error"
        }
    }

    // =========================================================
    // BEST CACHED LOCATION
    // =========================================================

    private fun getBestLastKnownLocation(
        locationManager: LocationManager
    ): Location? {

        val locations =
            mutableListOf<Location>()

        try {

            val gpsLocation =
                locationManager.getLastKnownLocation(
                    LocationManager.GPS_PROVIDER
                )

            if (gpsLocation != null) {
                locations.add(gpsLocation)
            }

        } catch (_: SecurityException) {
        }

        try {

            val networkLocation =
                locationManager.getLastKnownLocation(
                    LocationManager.NETWORK_PROVIDER
                )

            if (networkLocation != null) {
                locations.add(networkLocation)
            }

        } catch (_: SecurityException) {
        }

        try {

            val passiveLocation =
                locationManager.getLastKnownLocation(
                    LocationManager.PASSIVE_PROVIDER
                )

            if (passiveLocation != null) {
                locations.add(passiveLocation)
            }

        } catch (_: SecurityException) {
        }

        return locations.maxByOrNull {
            it.time
        }
    }

    // =========================================================
    // HANDLE LOCATION
    // =========================================================

    private fun handleLocation(
        location: Location
    ) {

        currentLatitude =
            location.latitude

        currentLongitude =
            location.longitude

        currentAccuracy =
            location.accuracy

        locationStatus.text =
            """
            Latitude: %.6f
            Longitude: %.6f
            Accuracy: %.1f m
            """.trimIndent().format(
                Locale.US,
                location.latitude,
                location.longitude,
                location.accuracy
            )

        LocationHub.updateLocation(location)

        sosStatus.text =
            "GPS acquired — SOS ready"
    }

    // =========================================================
    // SEND SOS
    // =========================================================

    private fun sendSOS() {
        Log.d("MainActivity", "Send SOS button clicked")

        val latitude = currentLatitude
        val longitude = currentLongitude
        if (latitude == null || longitude == null) {
            Toast.makeText(this, "Acquire GPS location before sending SOS", Toast.LENGTH_SHORT).show()
            return
        }

        val service = meshService
        if (service == null) {
            Toast.makeText(this, "Mesh service starting — please try again", Toast.LENGTH_SHORT).show()
            startCrisisMesh()
            return
        }

        val selectedMessage = messageSpinner.selectedItem.toString()

        val emergencyPrefix =
            if (selectedMessage == "📝 Custom Message") {
                customMessageInput.text.toString().ifBlank { "🚨 CUSTOM SOS" }
            } else if (selectedMessage == predefinedMessages[0]) {
                "🚨 CRISIS MESH SOS"
            } else {
                selectedMessage
            }

        val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date())

        val latitudeText = String.format(Locale.US, "%.6f", latitude)
        val longitudeText = String.format(Locale.US, "%.6f", longitude)
        val accuracyText = currentAccuracy?.let {
            String.format(Locale.US, "%.1f m", it)
        } ?: "UNAVAILABLE"

        val message =
            """
            $emergencyPrefix
            
            Emergency assistance required.
            
            Sender: ${Build.MODEL}
            Device ID: ${Build.ID}
            
            Location:
            Latitude: $latitudeText
            Longitude: $longitudeText
            Accuracy: $accuracyText
            
            Time: $time
            
            Priority: HIGH
            """.trimIndent()

        // Keep button enabled; BluetoothManager queues multiple SOS packets.
        sendSosButton.isEnabled = true
        sosStatus.text = "🚨 SOS QUEUED / TRANSMITTING..."

        val meshPacket = MeshPacket.create(message)
        service.sendSOS(meshPacket)
    }

    // =========================================================
    // BLUETOOTH PERMISSIONS
    // =========================================================

    private fun isPermissionGranted(permission: String): Boolean {
        return ContextCompat.checkSelfPermission(
            this,
            permission
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun requestBluetoothPermissions() {
        val permissions = mutableListOf<String>()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            permissions.add(Manifest.permission.BLUETOOTH_SCAN)
            permissions.add(Manifest.permission.BLUETOOTH_ADVERTISE)
            permissions.add(Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            permissions.add(Manifest.permission.BLUETOOTH)
            permissions.add(Manifest.permission.BLUETOOTH_ADMIN)
            // Required on Android 10-11 to receive BLE scan results.
            permissions.add(Manifest.permission.ACCESS_FINE_LOCATION)
            permissions.add(Manifest.permission.ACCESS_COARSE_LOCATION)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            // Optional notification permission for the foreground mesh status notification.
            permissions.add(Manifest.permission.POST_NOTIFICATIONS)
        }

        val missing = permissions.filter { !isPermissionGranted(it) }

        if (missing.isNotEmpty()) {
            bluetoothPermissionLauncher.launch(missing.toTypedArray())
        } else {
            startCrisisMesh()
        }
    }

    // =========================================================
    // START CRISIS MESH
    // =========================================================

    private fun startCrisisMesh() {
        if (!isBluetoothEnabled()) {
            val intent = Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)
            bluetoothEnableLauncher.launch(intent)
            return
        }

        val serviceIntent = Intent(this, MeshForegroundService::class.java).apply {
            action = MeshForegroundService.ACTION_START
        }

        try {
            ContextCompat.startForegroundService(this, serviceIntent)
        } catch (error: Exception) {
            Log.e("MainActivity", "Failed to start MeshForegroundService: ${error.message}")
            bluetoothStatus.text = "Bluetooth: Unable to start mesh service"
            return
        }

        bindMeshService()

        sendSosButton.isEnabled = true
        sosStatus.text = "SOS ready — press SEND SOS"
    }

    // =========================================================
    // BLUETOOTH ENABLED?
    // =========================================================

    private fun isBluetoothEnabled(): Boolean {
        val manager =
            getSystemService(BLUETOOTH_SERVICE) as AndroidBluetoothManager
        return manager.adapter?.isEnabled == true
    }

    // =========================================================
    // ADD SPACE
    // =========================================================

    private fun addSpace(
        parent: LinearLayout,
        height: Int = 16
    ) {
        val space = Space(this)
        space.layoutParams =
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                height
            )
        parent.addView(space)
    }

    // =========================================================
    // CLEANUP
    // =========================================================

    override fun onDestroy() {
        // MeshForegroundService intentionally stays running in the background
        // so advertising and multi-hop relaying continue. Use the notification's
        // "Stop" action to shut down the mesh node.
        unbindMeshService()
        super.onDestroy()
    }
}
