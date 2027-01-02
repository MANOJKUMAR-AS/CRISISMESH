package com.crisismesh.app

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager as AndroidBluetoothManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.provider.Settings
import android.text.TextUtils
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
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
import androidx.core.view.WindowInsetsControllerCompat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private var meshService: MeshForegroundService? = null
    private var serviceBound = false
    private var bindRequested = false

    // =========================================================
    // UI THEME PALETTE
    // =========================================================

    private companion object {
        const val COLOR_BG = "#090B10"
        const val COLOR_CARD = "#121620"
        const val COLOR_CARD_BORDER = "#232A38"
        const val COLOR_SURFACE = "#0D1119"
        const val COLOR_CONTROL = "#1A202E"
        const val COLOR_CONTROL_BORDER = "#2D374D"
        const val COLOR_DIVIDER = "#1E2533"

        const val COLOR_TEXT_PRIMARY = "#F8FAFC"
        const val COLOR_TEXT_SECONDARY = "#94A3B8"
        const val COLOR_TEXT_MUTED = "#64748B"

        const val COLOR_GREEN = "#22C55E"
        const val COLOR_GREEN_BG = "#132A1E"
        const val COLOR_GREEN_BORDER = "#1F5135"

        const val COLOR_CYAN = "#38BDF8"
        const val COLOR_AMBER = "#F59E0B"

        const val COLOR_RED_TOP = "#EF4444"
        const val COLOR_RED_BOTTOM = "#B91C1C"
        const val COLOR_RED_BG = "#2A1215"
        const val COLOR_RED_BORDER = "#7F1D1D"
        const val COLOR_RIPPLE_LIGHT = "#33FFFFFF"
    }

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

    // Purely visual status accent views
    private lateinit var bleDot: View
    private lateinit var cloudDot: View
    private lateinit var gpsBadge: TextView
    private lateinit var sosStatusDot: View
    private lateinit var receivedCard: LinearLayout
    private lateinit var receivedBadge: TextView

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
                setDotColor(bleDot, COLOR_AMBER)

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
                updateGpsBadge("DENIED", COLOR_RED_TOP, COLOR_RED_BG, COLOR_RED_BORDER)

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
                setDotColor(bleDot, COLOR_RED_TOP)
            }
        }

    // =========================================================
    // FOREGROUND SERVICE BINDING & LISTENERS
    // =========================================================

    private val uploadListener = object : GatewayUploader.Listener {
        override fun onUploadStatusChanged(message: String) {
            runOnUiThread {
                cloudStatus.text = message
                val color = when {
                    message.contains("upload", ignoreCase = true) ||
                        message.contains("sent", ignoreCase = true) ||
                        message.contains("success", ignoreCase = true) ||
                        message.contains("online", ignoreCase = true) -> COLOR_GREEN
                    message.contains("fail", ignoreCase = true) ||
                        message.contains("error", ignoreCase = true) -> COLOR_RED_TOP
                    else -> COLOR_AMBER
                }
                setDotColor(cloudDot, color)
            }
        }
    }

    private val bluetoothListener = object : BluetoothManager.Listener {

        override fun onStatusChanged(status: String) {
            runOnUiThread {
                bluetoothStatus.text = "Bluetooth: $status"
                applyBleStatusVisual(status)

                if (
                    status.contains("CrisisMesh connection ready", ignoreCase = true) ||
                    status.contains("CrisisMesh ready", ignoreCase = true)
                ) {
                    sendSosButton.isEnabled = true
                    sosStatus.text = "SOS ready — CrisisMesh peer connected"
                    setDotColor(sosStatusDot, COLOR_GREEN)
                    scanButton.text = "CONNECTED TO CRISIS MESH PEER"
                    styleScanButton(connected = true)
                }
            }
        }

        override fun onDeviceFound(deviceName: String) {
            runOnUiThread {
                bluetoothStatus.text = "Bluetooth: Found $deviceName"
                setDotColor(bleDot, COLOR_CYAN)
                scanButton.text = "DEVICE FOUND — CONNECTING..."
                styleScanButton(connected = false)
                sosStatus.text = "Connecting to $deviceName..."
                setDotColor(sosStatusDot, COLOR_CYAN)
            }
        }

        override fun onConnected(deviceName: String) {
            runOnUiThread {
                bluetoothStatus.text = "Bluetooth: Connected to $deviceName"
                setDotColor(bleDot, COLOR_GREEN)
                sosStatus.text = "SOS ready — connected to $deviceName"
                setDotColor(sosStatusDot, COLOR_GREEN)
                sendSosButton.isEnabled = true
                scanButton.text = "CONNECTED TO CRISIS MESH PEER"
                styleScanButton(connected = true)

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
                setDotColor(bleDot, COLOR_AMBER)
                sosStatus.text = "SOS prepared — scan for a nearby device"
                setDotColor(sosStatusDot, COLOR_AMBER)
                sendSosButton.isEnabled = true
                scanButton.text = "SCAN FOR NEARBY DEVICES"
                styleScanButton(connected = false)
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
                setDotColor(bleDot, COLOR_RED_TOP)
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
            applyBleStatusVisual(service.latestStatus)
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
        setDotColor(bleDot, COLOR_RED_TOP)
        sosStatus.text = "🚨 SOS RECEIVED"
        setDotColor(sosStatusDot, COLOR_RED_TOP)

        val time = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())

        receivedMessage.text =
            """
            From: ${packet.originDeviceId}
            SOS ID: ${packet.messageId}
            Hops: ${packet.hopCount}
            Time: $time
            
            ${packet.message}
            """.trimIndent()

        receivedMessage.setTextColor(Color.parseColor(COLOR_TEXT_PRIMARY))
        receivedCard.background = roundedRect(COLOR_CARD, 16, COLOR_RED_TOP, 1.5f)
        receivedBadge.text = "ALERT"
        receivedBadge.setTextColor(Color.parseColor(COLOR_RED_TOP))
        receivedBadge.background = roundedRect(COLOR_RED_BG, 20, COLOR_RED_BORDER, 1f)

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

        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }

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
        val scrollView = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor(COLOR_BG))
            isFillViewport = true
            isVerticalScrollBarEnabled = false
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor(COLOR_BG))
            setPadding(dp(16), dp(14), dp(16), dp(28))
        }

        ViewCompat.setOnApplyWindowInsetsListener(root) { view, windowInsets ->
            val insets = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(
                insets.left + dp(16),
                insets.top + dp(14),
                insets.right + dp(16),
                insets.bottom + dp(28)
            )
            windowInsets
        }

        // =====================================================
        // HEADER
        // =====================================================

        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = matchWrapParams()
        }

        val brandStack = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        val title = TextView(this).apply {
            text = "CRISIS MESH"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 26f)
            setTextColor(Color.parseColor(COLOR_TEXT_PRIMARY))
            typeface = Typeface.create("sans-serif-black", Typeface.BOLD)
            letterSpacing = 0.06f
        }
        brandStack.addView(title)

        val subtitle = TextView(this).apply {
            text = "Offline Emergency Communication"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(Color.parseColor(COLOR_TEXT_SECONDARY))
        }
        brandStack.addView(subtitle)

        headerRow.addView(brandStack)

        val modePill = TextView(this).apply {
            text = "● OFFLINE MESH"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            typeface = Typeface.DEFAULT_BOLD
            letterSpacing = 0.06f
            setTextColor(Color.parseColor(COLOR_GREEN))
            background = roundedRect(COLOR_GREEN_BG, 20, COLOR_GREEN_BORDER, 1f)
            setPadding(dp(10), dp(6), dp(10), dp(6))
        }
        headerRow.addView(modePill)

        root.addView(headerRow)
        addSpace(root, 18)

        // =====================================================
        // SYSTEM STATUS CARD
        // =====================================================

        val statusCard = createCard()
        statusCard.addView(sectionHeader("NETWORK STATUS"))
        addSpace(statusCard, 12)

        val networkStatus = TextView(this).apply {
            text = "Offline Mesh Mode"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor(COLOR_GREEN))
        }
        statusCard.addView(
            createStatusRow(
                label = "MODE",
                dot = createDot(COLOR_GREEN),
                valueView = networkStatus
            )
        )

        addDivider(statusCard)

        cloudDot = createDot(COLOR_AMBER)
        cloudStatus = TextView(this).apply {
            text = "☁️ Server: Waiting..."
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setTextColor(Color.parseColor(COLOR_TEXT_PRIMARY))
        }
        statusCard.addView(
            createStatusRow(
                label = "CLOUD",
                dot = cloudDot,
                valueView = cloudStatus
            )
        )

        addDivider(statusCard)

        bleDot = createDot(COLOR_CYAN)
        bluetoothStatus = TextView(this).apply {
            text = "Bluetooth: Starting..."
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setTextColor(Color.parseColor(COLOR_TEXT_PRIMARY))
        }
        statusCard.addView(
            createStatusRow(
                label = "BLE",
                dot = bleDot,
                valueView = bluetoothStatus
            )
        )

        root.addView(statusCard)
        addSpace(root, 14)

        // =====================================================
        // LOCATION CARD
        // =====================================================

        val locationCard = createCard()

        val locationHeaderRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = matchWrapParams()
        }

        val locationHeaderLabel = sectionHeader("YOUR LOCATION").apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        locationHeaderRow.addView(locationHeaderLabel)

        gpsBadge = TextView(this).apply {
            text = "NO FIX"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            typeface = Typeface.DEFAULT_BOLD
            letterSpacing = 0.06f
            setTextColor(Color.parseColor(COLOR_AMBER))
            background = roundedRect("#261D0D", 20, "#5B4318", 1f)
            setPadding(dp(9), dp(4), dp(9), dp(4))
        }
        locationHeaderRow.addView(gpsBadge)

        locationCard.addView(locationHeaderRow)
        addSpace(locationCard, 12)

        val locationBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedRect(COLOR_SURFACE, 12, COLOR_DIVIDER, 1f)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            layoutParams = matchWrapParams()
        }

        locationStatus = TextView(this).apply {
            text = "Location not acquired"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setTextColor(Color.parseColor(COLOR_TEXT_SECONDARY))
            typeface = Typeface.MONOSPACE
            setLineSpacing(dp(3).toFloat(), 1f)
        }
        locationBox.addView(locationStatus)
        locationCard.addView(locationBox)

        addSpace(locationCard, 12)

        val locationButton = createSecondaryButton("◎   GET LOCATION").apply {
            setOnClickListener {
                requestLocationPermission()
            }
        }
        locationCard.addView(locationButton)

        root.addView(locationCard)
        addSpace(root, 14)

        // =====================================================
        // EMERGENCY SOS CARD
        // =====================================================

        val emergencyCard = createCard()
        emergencyCard.addView(sectionHeader("EMERGENCY DISPATCH"))
        addSpace(emergencyCard, 10)

        // Status pill container
        val sosStatusRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundedRect(COLOR_SURFACE, 12, COLOR_DIVIDER, 1f)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = matchWrapParams()
        }

        sosStatusDot = createDot(COLOR_AMBER)
        sosStatusRow.addView(
            sosStatusDot,
            LinearLayout.LayoutParams(dp(8), dp(8)).apply {
                marginEnd = dp(10)
            }
        )

        sosStatus = TextView(this).apply {
            text = "SOS prepared — scan for a nearby device"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setTextColor(Color.parseColor(COLOR_TEXT_PRIMARY))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        sosStatusRow.addView(sosStatus)
        emergencyCard.addView(sosStatusRow)

        addSpace(emergencyCard, 14)

        val spinnerLabel = TextView(this).apply {
            text = "SELECT MESSAGE"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.DEFAULT_BOLD
            letterSpacing = 0.08f
            setTextColor(Color.parseColor(COLOR_TEXT_MUTED))
        }
        emergencyCard.addView(spinnerLabel)
        addSpace(emergencyCard, 6)

        // Styled dark spinner container with subtle chevron
        val spinnerWrapper = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundedRect(COLOR_CONTROL, 12, COLOR_CONTROL_BORDER, 1f)
            setPadding(dp(4), 0, dp(12), 0)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(50)
            )
        }

        messageSpinner = Spinner(this).apply {
            background = null
            setPopupBackgroundDrawable(roundedRect(COLOR_CARD, 12, COLOR_CONTROL_BORDER, 1f))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
        }

        val adapter = object : ArrayAdapter<String>(
            this,
            android.R.layout.simple_spinner_item,
            predefinedMessages
        ) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val view = (convertView as? TextView) ?: TextView(context)
                view.text = getItem(position)
                view.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
                view.setTextColor(
                    Color.parseColor(
                        if (position == 0) COLOR_TEXT_SECONDARY else COLOR_TEXT_PRIMARY
                    )
                )
                view.gravity = Gravity.CENTER_VERTICAL
                view.maxLines = 1
                view.ellipsize = TextUtils.TruncateAt.END
                view.setPadding(dp(12), dp(12), dp(6), dp(12))
                return view
            }

            override fun getDropDownView(position: Int, convertView: View?, parent: ViewGroup): View {
                val view = (convertView as? TextView) ?: TextView(context)
                view.text = getItem(position)
                view.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
                view.setTextColor(
                    Color.parseColor(
                        if (position == 0) COLOR_TEXT_MUTED else COLOR_TEXT_PRIMARY
                    )
                )
                view.setBackgroundColor(Color.TRANSPARENT)
                view.setPadding(dp(16), dp(13), dp(16), dp(13))
                return view
            }
        }
        messageSpinner.adapter = adapter
        spinnerWrapper.addView(messageSpinner)

        val chevron = TextView(this).apply {
            text = "▾"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTextColor(Color.parseColor(COLOR_TEXT_SECONDARY))
        }
        spinnerWrapper.addView(chevron)
        emergencyCard.addView(spinnerWrapper)

        // Custom message input
        customMessageInput = EditText(this).apply {
            hint = "Type your custom message here..."
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            setTextColor(Color.parseColor(COLOR_TEXT_PRIMARY))
            setHintTextColor(Color.parseColor(COLOR_TEXT_MUTED))
            background = roundedRect(COLOR_SURFACE, 12, COLOR_CONTROL_BORDER, 1f)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            minLines = 2
            maxLines = 4
            gravity = Gravity.TOP or Gravity.START
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(10)
            }
        }
        emergencyCard.addView(customMessageInput)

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

        addSpace(emergencyCard, 16)

        // Hero SEND SOS Button
        sendSosButton = Button(this).apply {
            text = "🚨   SEND SOS"
            isEnabled = true
            isAllCaps = false
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            typeface = Typeface.create("sans-serif-black", Typeface.BOLD)
            letterSpacing = 0.06f
            setTextColor(Color.WHITE)
            elevation = dp(4).toFloat()
            stateListAnimator = null
            background = createGradientRippleButton(COLOR_RED_TOP, COLOR_RED_BOTTOM, 14)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(58)
            )
            setOnClickListener {
                sendSOS()
            }
        }
        emergencyCard.addView(sendSosButton)

        addSpace(emergencyCard, 10)

        // Side-by-side secondary action row: SCAN PEERS | OFFLINE MAP
        val actionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = matchWrapParams()
        }

        scanButton = createSecondaryButton("SCAN PEERS").apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(10), dp(6), dp(10), dp(6))
            layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f).apply {
                marginEnd = dp(6)
            }
            setOnClickListener {
                sendSosButton.isEnabled = true

                val service = meshService
                if (service == null) {
                    sosStatus.text = "Starting mesh service..."
                    setDotColor(sosStatusDot, COLOR_AMBER)
                    startCrisisMesh()
                    return@setOnClickListener
                }

                sosStatus.text = "Searching for nearby CrisisMesh devices..."
                setDotColor(sosStatusDot, COLOR_CYAN)
                service.startScan()
            }
        }
        actionRow.addView(scanButton)

        viewMapButton = createSecondaryButton("OFFLINE MAP").apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f).apply {
                marginStart = dp(6)
            }
            setOnClickListener {
                val intent = Intent(this@MainActivity, OfflineMapActivity::class.java)
                startActivity(intent)
            }
        }
        actionRow.addView(viewMapButton)

        emergencyCard.addView(actionRow)
        root.addView(emergencyCard)

        addSpace(root, 14)

        // =====================================================
        // LAST RECEIVED EMERGENCY CARD
        // =====================================================

        receivedCard = createCard()

        val receivedHeaderRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = matchWrapParams()
        }

        val receivedTitle = sectionHeader("LAST RECEIVED EMERGENCY").apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        receivedHeaderRow.addView(receivedTitle)

        receivedBadge = TextView(this).apply {
            text = "STANDBY"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            typeface = Typeface.DEFAULT_BOLD
            letterSpacing = 0.06f
            setTextColor(Color.parseColor(COLOR_TEXT_MUTED))
            background = roundedRect(COLOR_CONTROL, 20, COLOR_CONTROL_BORDER, 1f)
            setPadding(dp(9), dp(4), dp(9), dp(4))
        }
        receivedHeaderRow.addView(receivedBadge)

        receivedCard.addView(receivedHeaderRow)
        addSpace(receivedCard, 12)

        receivedMessage = TextView(this).apply {
            text = "No SOS messages received yet."
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setTextColor(Color.parseColor(COLOR_TEXT_SECONDARY))
            setLineSpacing(dp(3).toFloat(), 1f)
            background = roundedRect(COLOR_SURFACE, 12, COLOR_DIVIDER, 1f)
            setPadding(dp(14), dp(14), dp(14), dp(14))
            layoutParams = matchWrapParams()
        }
        receivedCard.addView(receivedMessage)

        viewSenderMapButton = Button(this).apply {
            text = "📍   VIEW SENDER LOCATION ON MAP"
            isAllCaps = false
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            letterSpacing = 0.03f
            setTextColor(Color.parseColor(COLOR_TEXT_PRIMARY))
            stateListAnimator = null
            background = createRippleButton(COLOR_RED_BG, COLOR_RED_BORDER, 12)
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(46)
            ).apply {
                topMargin = dp(12)
            }
            setOnClickListener {
                val pkt = latestReceivedPacket
                if (pkt != null) {
                    val loc = MeshLocationUtils.extractLocation(pkt.message)
                    val intent = Intent(this@MainActivity, OfflineMapActivity::class.java)
                    if (loc != null) {
                        intent.putExtra("EXTRA_LAT", loc.latitude)
                        intent.putExtra("EXTRA_LON", loc.longitude)
                    }
                    startActivity(intent)
                } else {
                    Toast.makeText(this@MainActivity, "No SOS message received yet", Toast.LENGTH_SHORT).show()
                }
            }
        }
        receivedCard.addView(viewSenderMapButton)

        root.addView(receivedCard)
        addSpace(root, 18)

        // Subtle footer caption
        val footer = TextView(this).apply {
            text = "Store • Carry • Forward  —  BLE Peer Mesh"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setTextColor(Color.parseColor(COLOR_TEXT_MUTED))
            gravity = Gravity.CENTER
            layoutParams = matchWrapParams()
        }
        root.addView(footer)

        scrollView.addView(root)
        setContentView(scrollView)
    }

    // =========================================================
    // UI HELPERS (PURELY VISUAL)
    // =========================================================

    private fun dp(value: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics
        ).toInt()
    }

    private fun matchWrapParams(): LinearLayout.LayoutParams {
        return LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
    }

    private fun createCard(): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedRect(COLOR_CARD, 16, COLOR_CARD_BORDER, 1f)
            setPadding(dp(16), dp(16), dp(16), dp(16))
            layoutParams = matchWrapParams()
        }
    }

    private fun sectionHeader(text: String): TextView {
        return TextView(this).apply {
            this.text = text
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.DEFAULT_BOLD
            letterSpacing = 0.1f
            setTextColor(Color.parseColor(COLOR_TEXT_SECONDARY))
        }
    }

    private fun createDot(colorHex: String): View {
        return View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor(colorHex))
            }
        }
    }

    private fun setDotColor(dot: View, colorHex: String) {
        if (!::bleDot.isInitialized) return
        dot.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.parseColor(colorHex))
        }
    }

    private fun createStatusRow(label: String, dot: View, valueView: TextView): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = matchWrapParams()
            setPadding(0, dp(2), 0, dp(2))

            addView(
                dot,
                LinearLayout.LayoutParams(dp(8), dp(8)).apply {
                    marginEnd = dp(10)
                }
            )

            addView(
                TextView(this@MainActivity).apply {
                    text = label
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                    typeface = Typeface.DEFAULT_BOLD
                    letterSpacing = 0.06f
                    setTextColor(Color.parseColor(COLOR_TEXT_MUTED))
                    layoutParams = LinearLayout.LayoutParams(dp(50), ViewGroup.LayoutParams.WRAP_CONTENT)
                }
            )

            valueView.layoutParams = LinearLayout.LayoutParams(
                0,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                1f
            )
            addView(valueView)
        }
    }

    private fun addDivider(parent: LinearLayout) {
        parent.addView(
            View(this).apply {
                setBackgroundColor(Color.parseColor(COLOR_DIVIDER))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    dp(1)
                ).apply {
                    topMargin = dp(10)
                    bottomMargin = dp(10)
                }
            }
        )
    }

    private fun createSecondaryButton(label: String): Button {
        return Button(this).apply {
            text = label
            isAllCaps = false
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            letterSpacing = 0.04f
            setTextColor(Color.parseColor(COLOR_TEXT_PRIMARY))
            stateListAnimator = null
            background = createRippleButton(COLOR_CONTROL, COLOR_CONTROL_BORDER, 12)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(46)
            )
        }
    }

    private fun roundedRect(
        fillHex: String,
        radiusDp: Int,
        strokeHex: String? = null,
        strokeWidthDp: Float = 0f
    ): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(Color.parseColor(fillHex))
            if (strokeHex != null && strokeWidthDp > 0f) {
                setStroke(
                    TypedValue.applyDimension(
                        TypedValue.COMPLEX_UNIT_DIP,
                        strokeWidthDp,
                        resources.displayMetrics
                    ).toInt().coerceAtLeast(1),
                    Color.parseColor(strokeHex)
                )
            }
        }
    }

    private fun createRippleButton(fillHex: String, strokeHex: String, radiusDp: Int): RippleDrawable {
        val content = roundedRect(fillHex, radiusDp, strokeHex, 1f)
        val mask = roundedRect("#FFFFFF", radiusDp)
        return RippleDrawable(
            ColorStateList.valueOf(Color.parseColor(COLOR_RIPPLE_LIGHT)),
            content,
            mask
        )
    }

    private fun createGradientRippleButton(topHex: String, bottomHex: String, radiusDp: Int): RippleDrawable {
        val content = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(Color.parseColor(topHex), Color.parseColor(bottomHex))
        ).apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setStroke(dp(1), Color.parseColor("#F87171"))
        }
        val mask = roundedRect("#FFFFFF", radiusDp)
        return RippleDrawable(
            ColorStateList.valueOf(Color.parseColor(COLOR_RIPPLE_LIGHT)),
            content,
            mask
        )
    }

    private fun styleScanButton(connected: Boolean) {
        if (!::scanButton.isInitialized) return
        if (connected) {
            scanButton.background = createRippleButton(COLOR_GREEN_BG, COLOR_GREEN_BORDER, 12)
            scanButton.setTextColor(Color.parseColor(COLOR_GREEN))
        } else {
            scanButton.background = createRippleButton(COLOR_CONTROL, COLOR_CONTROL_BORDER, 12)
            scanButton.setTextColor(Color.parseColor(COLOR_TEXT_PRIMARY))
        }
    }

    private fun applyBleStatusVisual(status: String) {
        if (!::bleDot.isInitialized) return
        val color = when {
            status.contains("error", ignoreCase = true) ||
                status.contains("failed", ignoreCase = true) ||
                status.contains("OFF", ignoreCase = true) ||
                status.contains("Stopped", ignoreCase = true) -> COLOR_RED_TOP
            status.contains("connected", ignoreCase = true) ||
                status.contains("ready", ignoreCase = true) ||
                status.contains("transmitted", ignoreCase = true) ||
                status.contains("advertising", ignoreCase = true) -> COLOR_GREEN
            status.contains("received", ignoreCase = true) -> COLOR_RED_TOP
            status.contains("search", ignoreCase = true) ||
                status.contains("scan", ignoreCase = true) ||
                status.contains("found", ignoreCase = true) ||
                status.contains("connecting", ignoreCase = true) -> COLOR_CYAN
            else -> COLOR_AMBER
        }
        setDotColor(bleDot, color)
    }

    private fun updateGpsBadge(label: String, textHex: String, bgHex: String, borderHex: String) {
        if (!::gpsBadge.isInitialized) return
        gpsBadge.text = label
        gpsBadge.setTextColor(Color.parseColor(textHex))
        gpsBadge.background = roundedRect(bgHex, 20, borderHex, 1f)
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
            updateGpsBadge("NO PERM", COLOR_RED_TOP, COLOR_RED_BG, COLOR_RED_BORDER)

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
            updateGpsBadge("OFF", COLOR_RED_TOP, COLOR_RED_BG, COLOR_RED_BORDER)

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
        updateGpsBadge("SCANNING", COLOR_CYAN, "#0F2433", "#1E4B6B")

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
                                updateGpsBadge("NO FIX", COLOR_AMBER, "#261D0D", "#5B4318")
                            }
                        }
                    }

                    return

                } catch (
                    e: SecurityException
                ) {

                    locationStatus.text =
                        "Location permission error"
                    updateGpsBadge("ERROR", COLOR_RED_TOP, COLOR_RED_BG, COLOR_RED_BORDER)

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
                updateGpsBadge("NO FIX", COLOR_AMBER, "#261D0D", "#5B4318")
            }

        } else {

            /*
             * Android versions below API 30.
             */
            if (cached == null) {

                locationStatus.text =
                    "Unable to acquire location"
                updateGpsBadge("NO FIX", COLOR_AMBER, "#261D0D", "#5B4318")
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
                        updateGpsBadge("NO FIX", COLOR_AMBER, "#261D0D", "#5B4318")
                    }
                }
            }

        } catch (
            e: SecurityException
        ) {

            locationStatus.text =
                "Location permission error"
            updateGpsBadge("ERROR", COLOR_RED_TOP, COLOR_RED_BG, COLOR_RED_BORDER)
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
        locationStatus.setTextColor(Color.parseColor(COLOR_TEXT_PRIMARY))
        updateGpsBadge("GPS LOCKED", COLOR_GREEN, COLOR_GREEN_BG, COLOR_GREEN_BORDER)

        LocationHub.updateLocation(location)

        sosStatus.text =
            "GPS acquired — SOS ready"
        setDotColor(sosStatusDot, COLOR_GREEN)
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
        setDotColor(sosStatusDot, COLOR_RED_TOP)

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
            setDotColor(bleDot, COLOR_RED_TOP)
            return
        }

        bindMeshService()

        sendSosButton.isEnabled = true
        sosStatus.text = "SOS ready — press SEND SOS"
        setDotColor(sosStatusDot, COLOR_GREEN)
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
        heightDp: Int = 12
    ) {
        val space = Space(this)
        space.layoutParams =
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(heightDp)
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
