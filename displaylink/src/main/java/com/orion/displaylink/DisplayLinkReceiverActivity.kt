package com.orion.displaylink

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.util.Locale
import kotlin.math.abs

/**
 * Lightweight, Compose-free Android Activity designed to run cleanly on every Android 5.0+ device
 * (phones, low-RAM tablets, foldables, and Android TV boxes). Discovers Orion hosts over LAN or
 * Phone Hotspot UDP, decodes H.264 + AAC on a SurfaceView, and forwards touch + controller input.
 */
class DisplayLinkReceiverActivity : Activity(), DisplayLinkClient.Listener, SurfaceHolder.Callback {

    private lateinit var client: DisplayLinkClient
    private var multicastLock: WifiManager.MulticastLock? = null

    private lateinit var lobbyContainer: ScrollView
    private lateinit var wifiSection: LinearLayout
    private lateinit var hostsContainer: LinearLayout
    private lateinit var scanningText: TextView
    private lateinit var statusBanner: TextView
    private lateinit var ipInput: EditText
    private lateinit var pinInput: EditText

    private lateinit var playContainer: FrameLayout
    private lateinit var surfaceView: SurfaceView
    private lateinit var casView: CasTextureView
    private lateinit var statsPill: TextView
    private lateinit var controlsBar: LinearLayout
    private lateinit var touchToggleBtn: Button
    private lateinit var padToggleBtn: Button
    private lateinit var muteBtn: Button
    private lateinit var scaleBtn: Button
    private lateinit var sharpBtn: Button
    private lateinit var colorBtn: Button

    private var streamW = 16
    private var streamH = 9
    private var fillScreen = false
    private var sharpMode = CasTextureView.MODE_CAS
    private var colorMode = CasTextureView.COLOR_OFF
    private var touchEnabled = true
    private var padEnabled = true
    private var showPill = true

    // Physical/Bluetooth gamepad snapshot forwarded to phone
    private var gpButtons = 0
    private var gpDpadMask = 0
    private var gpLx = 0f
    private var gpLy = 0f
    private var gpRx = 0f
    private var gpRy = 0f
    private var gpLt = 0f
    private var gpRt = 0f

    private val prefs by lazy { getSharedPreferences("orion_display_link", Context.MODE_PRIVATE) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        sharpMode = prefs.getInt("sharp_mode", CasTextureView.MODE_CAS).coerceIn(CasTextureView.MODE_OFF, CasTextureView.MODE_PIXEL)
        colorMode = prefs.getInt("color_preset", CasTextureView.COLOR_OFF).coerceIn(CasTextureView.COLOR_OFF, CasTextureView.COLOR_COUNT - 1)
        client = DisplayLinkClient(this)
        acquireMulticastLock()

        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#0A0F18"))
        }

        buildLobbyUi(root)
        buildPlayUi(root)
        setContentView(root)
        applyImmersiveUi()

        val autoIp = intent?.getStringExtra(EXTRA_HOST_IP).orEmpty()
        val autoPin = intent?.getStringExtra(EXTRA_PIN).orEmpty()
        if (autoIp.isNotBlank()) {
            ipInput.setText(autoIp)
            pinInput.setText(autoPin)
            startWifiStream(autoIp, DisplayLinkProtocol.DEFAULT_STREAM_PORT, autoPin, null)
        }
    }

    override fun onResume() {
        super.onResume()
        applyImmersiveUi()
        if (needsGlPipeline()) {
            casView.requestFrameRender()
        }
        if (playContainer.visibility != View.VISIBLE) {
            client.startDiscovery()
        }
    }

    override fun onPause() {
        super.onPause()
        client.stopDiscovery()
    }

    override fun onDestroy() {
        client.release()
        runCatching {
            if (multicastLock?.isHeld == true) multicastLock?.release()
        }
        super.onDestroy()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applyImmersiveUi()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyImmersiveUi()
        playContainer.post { updateSurfaceLayout() }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (playContainer.visibility == View.VISIBLE) {
            if (controlsBar.visibility == View.VISIBLE) {
                controlsBar.visibility = View.GONE
            } else {
                disconnectAndReturn()
            }
            return
        }
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (playContainer.visibility == View.VISIBLE && padEnabled && isExternalGamepad(event.device)) {
            if (handleGamepadKey(event)) return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        if (playContainer.visibility == View.VISIBLE && padEnabled && isExternalGamepad(event.device) &&
            (event.source and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK &&
            event.action == MotionEvent.ACTION_MOVE
        ) {
            if (handleGamepadMotion(event)) return true
        }
        return super.onGenericMotionEvent(event)
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        if (!needsGlPipeline()) {
            client.setSurface(holder.surface)
            casView.visibility = View.GONE
        }
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        if (!needsGlPipeline()) {
            client.setSurface(holder.surface)
        }
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        if (!needsGlPipeline()) {
            client.setSurface(null)
        }
    }

    override fun onVideoSizeChanged(width: Int, height: Int) {
        if (width > 0 && height > 0) {
            streamW = width
            streamH = height
            casView.setStreamSize(width, height)
            applyStreamOrientation(width > height)
            playContainer.post { updateSurfaceLayout() }
        }
    }

    override fun onHostsChanged(hosts: List<DisplayLinkProtocol.DiscoveredHost>) {
        hostsContainer.removeAllViews()
        if (hosts.isEmpty()) {
            scanningText.visibility = View.VISIBLE
            return
        }
        scanningText.visibility = View.GONE
        if (statusBanner.visibility == View.VISIBLE && statusBanner.currentTextColor != Color.parseColor("#FCA5A5")) {
            statusBanner.visibility = View.GONE
        }
        for (host in hosts) {
            hostsContainer.addView(buildHostCard(host))
        }
    }

    override fun onStatsChanged(stats: DisplayLinkClient.Stats) {
        when (stats.state) {
            DisplayLinkClient.State.CONNECTING -> {
                statusBanner.visibility = View.VISIBLE
                statusBanner.text = stats.message.ifBlank { "Connecting..." }
                statusBanner.setTextColor(Color.parseColor("#7DD3FC"))
            }

            DisplayLinkClient.State.STREAMING -> {
                statusBanner.visibility = View.GONE
                if (playContainer.visibility != View.VISIBLE) {
                    lobbyContainer.visibility = View.GONE
                    playContainer.visibility = View.VISIBLE
                    client.stopDiscovery()
                    applyStreamOrientation(streamW >= streamH)
                    playContainer.post { updateSurfaceLayout() }
                }
                statsPill.visibility = if (showPill) View.VISIBLE else View.GONE
                val resTag = if (stats.width > 0 && stats.height > 0) "${stats.width}x${stats.height}" else if (stats.height > 0) "${stats.height}p" else ""
                val modeTag = "Wi-Fi"
                val padTag = if (stats.gamepadActive && padEnabled) " · PAD" else ""
                val dropTag = if (stats.droppedFrames > 0) " · drop ${stats.droppedFrames}" else ""
                statsPill.text = String.format(
                    Locale.US,
                    "%s %s · %d FPS · %dms · %.1f Mbps%s%s",
                    modeTag,
                    resTag,
                    stats.fps,
                    stats.pingMs,
                    stats.mbps,
                    padTag,
                    dropTag,
                ).trim()
            }

            DisplayLinkClient.State.ERROR -> {
                playContainer.visibility = View.GONE
                lobbyContainer.visibility = View.VISIBLE
                applyStreamOrientation(false)
                client.startDiscovery()
                statusBanner.visibility = View.VISIBLE
                statusBanner.text = stats.message.ifBlank { "Connection failed" }
                statusBanner.setTextColor(Color.parseColor("#FCA5A5"))
            }

            DisplayLinkClient.State.DISCONNECTED, DisplayLinkClient.State.IDLE -> {
                playContainer.visibility = View.GONE
                lobbyContainer.visibility = View.VISIBLE
                applyStreamOrientation(false)
                client.startDiscovery()
            }
        }
    }

    private fun buildLobbyUi(root: FrameLayout) {
        lobbyContainer = ScrollView(this).apply {
            isFillViewport = true
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(20), dp(24), dp(28))
        }

        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleCol.addView(TextView(this).apply {
            text = "Orion Display Link"
            setTextColor(Color.parseColor("#F1F5F9"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            typeface = Typeface.DEFAULT_BOLD
        })
        titleCol.addView(TextView(this).apply {
            text = "Hardware H.264 second screen + controller bridge"
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        })
        headerRow.addView(titleCol)
        headerRow.addView(pillButton("Close", "#1E293B", "#CBD5E1") { finish() })
        content.addView(headerRow)

        statusBanner = TextView(this).apply {
            visibility = View.GONE
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = roundedBox("#172033", "#334155", 10)
        }
        content.addView(statusBanner, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(12)
            bottomMargin = dp(12)
        })

        // ---------------- Wi-Fi / Hotspot section ----------------
        wifiSection = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val myIps = DisplayLinkProtocol.NetworkUtil.localIpAddresses().joinToString(", ").ifEmpty { "Connect to Wi-Fi or Phone Hotspot" }
        wifiSection.addView(TextView(this).apply {
            text = "Device Wi-Fi: $myIps  ·  No internet data required"
            setTextColor(Color.parseColor("#7DD3FC"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(0, 0, 0, dp(10))
        })

        wifiSection.addView(sectionTitle("NEARBY ORION HOSTS"))
        scanningText = TextView(this).apply {
            text = "Scanning local Wi-Fi & Hotspot… Turn on 'Stream to second screen' inside Orion's pause menu."
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(dp(14), dp(14), dp(14), dp(14))
            background = roundedBox("#111827", "#1F2937", 12)
        }
        wifiSection.addView(scanningText)

        hostsContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        wifiSection.addView(hostsContainer)

        wifiSection.addView(sectionTitle("DIRECT CONNECT (BACKUP)").apply {
            setPadding(0, dp(16), 0, dp(6))
        })
        val manualCard = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = roundedBox("#111827", "#1F2937", 12)
        }
        ipInput = EditText(this).apply {
            hint = "Host IP (e.g. 192.168.43.1)"
            setText(prefs.getString("last_ip", ""))
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#64748B"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setBackgroundColor(Color.TRANSPARENT)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        pinInput = EditText(this).apply {
            hint = "PIN (opt)"
            setText(prefs.getString("last_pin", ""))
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#64748B"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            inputType = InputType.TYPE_CLASS_NUMBER
            setBackgroundColor(Color.TRANSPARENT)
            layoutParams = LinearLayout.LayoutParams(dp(96), LinearLayout.LayoutParams.WRAP_CONTENT)
        }
        val connectBtn = pillButton("Connect", "#0284C7", "#FFFFFF") {
            val raw = ipInput.text.toString().trim()
            if (raw.isBlank()) {
                statusBanner.visibility = View.VISIBLE
                statusBanner.text = "Enter host IP address shown inside Orion Display Link menu"
                statusBanner.setTextColor(Color.parseColor("#FDE68A"))
                return@pillButton
            }
            val parts = raw.split(":")
            val ip = parts[0].trim()
            val port = parts.getOrNull(1)?.toIntOrNull() ?: DisplayLinkProtocol.DEFAULT_STREAM_PORT
            startWifiStream(ip, port, pinInput.text.toString().trim(), null)
        }
        manualCard.addView(ipInput)
        manualCard.addView(pinInput)
        manualCard.addView(connectBtn)
        wifiSection.addView(manualCard)
        wifiSection.addView(TextView(this).apply {
            text = "Tip: Phone Hotspot uses zero mobile data and streams up to 1080p60 even offline. Any Bluetooth/USB controller connected to this device controls your phone game."
            setTextColor(Color.parseColor("#64748B"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(0, dp(12), 0, 0)
        })
        content.addView(wifiSection)

        lobbyContainer.addView(content)
        root.addView(lobbyContainer, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
    }

    private fun buildHostCard(host: DisplayLinkProtocol.DiscoveredHost): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = roundedBox("#131C2E", "#253349", 12)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(8)
            }
        }
        val infoCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        infoCol.addView(TextView(this).apply {
            text = "${host.game} — ${host.name}"
            setTextColor(Color.parseColor("#F8FAFC"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.DEFAULT_BOLD
        })
        infoCol.addView(TextView(this).apply {
            val pinNote = if (host.pinRequired) "PIN required" else "No PIN"
            val audioNote = if (host.audio) "Audio ON" else "Video only"
            text = "${host.address}:${host.port} · ${host.width}x${host.height}@${host.fps} · $audioNote · $pinNote"
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        })
        card.addView(infoCol)
        card.addView(pillButton("Connect", "#0EA5E9", "#081018") {
            if (host.pinRequired) {
                promptPinAndConnect(host)
            } else {
                startWifiStream(host.address, host.port, "", host)
            }
        })
        return card
    }

    private fun promptPinAndConnect(host: DisplayLinkProtocol.DiscoveredHost) {
        val box = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            hint = "4-digit PIN"
            setText(prefs.getString("last_pin", ""))
        }
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Enter PIN for ${host.name}")
            .setView(box)
            .setPositiveButton("Connect") { _, _ ->
                startWifiStream(host.address, host.port, box.text.toString().trim(), host)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun startWifiStream(ip: String, port: Int, pin: String, discovered: DisplayLinkProtocol.DiscoveredHost?) {
        prefs.edit().putString("last_ip", ip).putString("last_pin", pin).apply()
        client.connect(ip, port, pin, discovered)
    }

    private fun buildPlayUi(root: FrameLayout) {
        playContainer = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            visibility = View.GONE
        }

        val touchHandler = View.OnTouchListener { v, ev ->
            if (!touchEnabled) return@OnTouchListener false
            val w = v.width.toFloat()
            val h = v.height.toFloat()
            if (w <= 0f || h <= 0f) return@OnTouchListener false
            val xNorm = (ev.x / w).coerceIn(0f, 1f)
            val yNorm = (ev.y / h).coerceIn(0f, 1f)
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> client.sendTouch(DisplayLinkProtocol.TOUCH_DOWN, xNorm, yNorm)
                MotionEvent.ACTION_MOVE -> client.sendTouch(DisplayLinkProtocol.TOUCH_MOVE, xNorm, yNorm)
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> client.sendTouch(DisplayLinkProtocol.TOUCH_UP, xNorm, yNorm)
            }
            true
        }

        surfaceView = SurfaceView(this).apply {
            holder.addCallback(this@DisplayLinkReceiverActivity)
            setOnTouchListener(touchHandler)
            visibility = if (!needsGlPipeline()) View.VISIBLE else View.GONE
        }
        casView = CasTextureView(
            this,
            onSurfaceReady = { surf ->
                if (needsGlPipeline()) {
                    if (surf != null) {
                        client.setSurface(surf)
                        surfaceView.visibility = View.GONE
                    } else if (playContainer.visibility == View.VISIBLE) {
                        client.setSurface(null)
                    }
                }
            },
            onGlError = {
                if (needsGlPipeline()) {
                    sharpMode = CasTextureView.MODE_OFF
                    colorMode = CasTextureView.COLOR_OFF
                    prefs.edit().putInt("sharp_mode", sharpMode).putInt("color_preset", colorMode).apply()
                    sharpBtn.text = sharpLabel(sharpMode)
                    colorBtn.text = CasTextureView.colorPresetFor(colorMode).label
                    applyDisplayPipeline()
                }
            },
        ).apply {
            setSharpMode(sharpMode)
            setColorMode(colorMode)
            setOnTouchListener(touchHandler)
            visibility = if (needsGlPipeline()) View.VISIBLE else View.GONE
        }
        playContainer.addView(surfaceView, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT, Gravity.CENTER))
        playContainer.addView(casView, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT, Gravity.CENTER))

        statsPill = TextView(this).apply {
            text = "Display Link"
            setTextColor(Color.parseColor("#E2E8F0"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setPadding(dp(10), dp(5), dp(10), dp(5))
            background = roundedBox("#990B1018", "#3394A3B8", 999)
            setOnClickListener {
                controlsBar.visibility = if (controlsBar.visibility == View.VISIBLE) View.GONE else View.VISIBLE
            }
        }
        playContainer.addView(
            statsPill,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.END).apply {
                setMargins(dp(12), dp(10), dp(12), dp(10))
            },
        )

        controlsBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = roundedBox("#E60F172A", "#475569", 14)
        }
        muteBtn = pillButton("Mute", "#1E293B", "#E2E8F0") {
            val m = !client.audioMuted
            client.audioMuted = m
            muteBtn.text = if (m) "Unmute" else "Mute"
        }
        touchToggleBtn = pillButton("Touch: ON", "#1E293B", "#7DD3FC") {
            touchEnabled = !touchEnabled
            touchToggleBtn.text = if (touchEnabled) "Touch: ON" else "Touch: OFF"
        }
        padToggleBtn = pillButton("Pad: ON", "#1E293B", "#7DD3FC") {
            padEnabled = !padEnabled
            padToggleBtn.text = if (padEnabled) "Pad: ON" else "Pad: OFF"
            if (!padEnabled) {
                resetGamepadStateAndNotify()
                client.setGamepadBadgeActive(false)
            }
        }
        scaleBtn = pillButton("Fit", "#1E293B", "#E2E8F0") {
            fillScreen = !fillScreen
            scaleBtn.text = if (fillScreen) "Fill" else "Fit"
            updateSurfaceLayout()
        }
        sharpBtn = pillButton(sharpLabel(sharpMode), "#1E293B", "#7DD3FC") {
            val next = when (sharpMode) {
                CasTextureView.MODE_CAS -> CasTextureView.MODE_FSR1
                CasTextureView.MODE_FSR1 -> CasTextureView.MODE_NIS
                CasTextureView.MODE_NIS -> CasTextureView.MODE_PIXEL
                CasTextureView.MODE_PIXEL -> CasTextureView.MODE_OFF
                else -> CasTextureView.MODE_CAS
            }
            setSharpMode(next)
        }
        colorBtn = pillButton(CasTextureView.colorPresetFor(colorMode).label, "#1E293B", "#C4B5FD") {
            setColorMode((colorMode + 1) % CasTextureView.COLOR_COUNT)
        }
        val syncBtn = pillButton("Sync", "#1E293B", "#E2E8F0") {
            client.requestKeyframe()
            controlsBar.visibility = View.GONE
        }
        val pillBtn = pillButton("Stats", "#1E293B", "#E2E8F0") {
            showPill = !showPill
            statsPill.visibility = if (showPill) View.VISIBLE else View.GONE
        }
        val exitBtn = pillButton("Disconnect", "#7F1D1D", "#FECACA") {
            disconnectAndReturn()
        }

        listOf(muteBtn, touchToggleBtn, padToggleBtn, scaleBtn, sharpBtn, colorBtn, syncBtn, pillBtn, exitBtn).forEach { b ->
            controlsBar.addView(b, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(6)
            })
        }
        playContainer.addView(
            controlsBar,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
                topMargin = dp(44)
            },
        )

        root.addView(playContainer, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
    }

    private fun needsGlPipeline(): Boolean = sharpMode != CasTextureView.MODE_OFF || colorMode != CasTextureView.COLOR_OFF

    private fun sharpLabel(mode: Int): String = when (mode) {
        CasTextureView.MODE_CAS -> "Scale: CAS"
        CasTextureView.MODE_FSR1 -> "Scale: FSR1"
        CasTextureView.MODE_NIS -> "Scale: NIS"
        CasTextureView.MODE_PIXEL -> "Scale: Pixel"
        else -> "Scale: Off"
    }

    private fun setSharpMode(next: Int) {
        val wasGl = needsGlPipeline()
        sharpMode = next
        prefs.edit().putInt("sharp_mode", next).apply()
        sharpBtn.text = sharpLabel(next)
        casView.setSharpMode(next)
        if (wasGl != needsGlPipeline()) {
            applyDisplayPipeline()
        }
    }

    private fun setColorMode(next: Int) {
        val wasGl = needsGlPipeline()
        colorMode = next.coerceIn(0, CasTextureView.COLOR_COUNT - 1)
        prefs.edit().putInt("color_preset", colorMode).apply()
        colorBtn.text = CasTextureView.colorPresetFor(colorMode).label
        casView.setColorMode(colorMode)
        if (wasGl != needsGlPipeline()) {
            applyDisplayPipeline()
        }
    }

    private fun applyDisplayPipeline() {
        val useGl = needsGlPipeline()
        if (!useGl) {
            surfaceView.visibility = View.VISIBLE
            val holderSurf = surfaceView.holder.surface
            if (holderSurf != null && holderSurf.isValid) {
                client.setSurface(holderSurf)
            }
            casView.visibility = View.GONE
        } else {
            casView.visibility = View.VISIBLE
            val existingCas = casView.getDecoderSurface()
            if (existingCas != null && existingCas.isValid) {
                client.setSurface(existingCas)
                surfaceView.visibility = View.GONE
            }
        }
        updateSurfaceLayout()
    }

    private fun isExternalGamepad(dev: InputDevice?): Boolean {
        if (dev == null || dev.isVirtual) return false
        val name = dev.name.orEmpty().lowercase(Locale.US)
        if ("uinput-fpc" in name) return false
        val src = dev.sources
        val hasPad = (src and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD
        val hasJoy = (src and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK &&
            (src and InputDevice.SOURCE_MOUSE) == 0
        return hasPad || hasJoy
    }

    private fun handleGamepadKey(ev: KeyEvent): Boolean {
        val down = ev.action == KeyEvent.ACTION_DOWN
        if (ev.action != KeyEvent.ACTION_DOWN && ev.action != KeyEvent.ACTION_UP) return false
        val code = ev.keyCode
        val bit = when (code) {
            KeyEvent.KEYCODE_BUTTON_A -> 1 shl 0
            KeyEvent.KEYCODE_BUTTON_B -> 1 shl 1
            KeyEvent.KEYCODE_BUTTON_X -> 1 shl 2
            KeyEvent.KEYCODE_BUTTON_Y -> 1 shl 3
            KeyEvent.KEYCODE_BUTTON_L1 -> 1 shl 4
            KeyEvent.KEYCODE_BUTTON_R1 -> 1 shl 5
            KeyEvent.KEYCODE_BUTTON_SELECT -> 1 shl 6
            KeyEvent.KEYCODE_BUTTON_START -> 1 shl 7
            KeyEvent.KEYCODE_BUTTON_THUMBL -> 1 shl 8
            KeyEvent.KEYCODE_BUTTON_THUMBR -> 1 shl 9
            KeyEvent.KEYCODE_BUTTON_L2 -> 1 shl 10
            KeyEvent.KEYCODE_BUTTON_R2 -> 1 shl 11
            else -> 0
        }
        if (bit != 0) {
            gpButtons = if (down) (gpButtons or bit) else (gpButtons and bit.inv())
            if (code == KeyEvent.KEYCODE_BUTTON_L2) gpLt = if (down) 1f else 0f
            if (code == KeyEvent.KEYCODE_BUTTON_R2) gpRt = if (down) 1f else 0f
            pushGamepadState(force = true)
            return true
        }
        val dpadBit = when (code) {
            KeyEvent.KEYCODE_DPAD_UP -> DisplayLinkProtocol.DPAD_UP_BIT
            KeyEvent.KEYCODE_DPAD_RIGHT -> DisplayLinkProtocol.DPAD_RIGHT_BIT
            KeyEvent.KEYCODE_DPAD_DOWN -> DisplayLinkProtocol.DPAD_DOWN_BIT
            KeyEvent.KEYCODE_DPAD_LEFT -> DisplayLinkProtocol.DPAD_LEFT_BIT
            else -> 0
        }
        if (dpadBit != 0) {
            gpDpadMask = if (down) (gpDpadMask or dpadBit) else (gpDpadMask and dpadBit.inv())
            pushGamepadState(force = true)
            return true
        }
        return false
    }

    private fun handleGamepadMotion(ev: MotionEvent): Boolean {
        val hatX = ev.getAxisValue(MotionEvent.AXIS_HAT_X)
        val hatY = ev.getAxisValue(MotionEvent.AXIS_HAT_Y)
        var dpad = 0
        if (hatY < -0.5f) dpad = dpad or DisplayLinkProtocol.DPAD_UP_BIT
        if (hatX > 0.5f) dpad = dpad or DisplayLinkProtocol.DPAD_RIGHT_BIT
        if (hatY > 0.5f) dpad = dpad or DisplayLinkProtocol.DPAD_DOWN_BIT
        if (hatX < -0.5f) dpad = dpad or DisplayLinkProtocol.DPAD_LEFT_BIT

        val lx = centeredAxis(ev, MotionEvent.AXIS_X)
        val ly = centeredAxis(ev, MotionEvent.AXIS_Y)
        val rx = centeredAxis(ev, MotionEvent.AXIS_Z)
        val ry = centeredAxis(ev, MotionEvent.AXIS_RZ)
        val lt = maxOf(ev.getAxisValue(MotionEvent.AXIS_LTRIGGER), ev.getAxisValue(MotionEvent.AXIS_BRAKE)).coerceIn(0f, 1f)
        val rt = maxOf(ev.getAxisValue(MotionEvent.AXIS_RTRIGGER), ev.getAxisValue(MotionEvent.AXIS_GAS)).coerceIn(0f, 1f)

        val l2Bit = 1 shl 10
        val r2Bit = 1 shl 11
        var nextButtons = gpButtons
        nextButtons = if (lt > 0.5f) (nextButtons or l2Bit) else (nextButtons and l2Bit.inv())
        nextButtons = if (rt > 0.5f) (nextButtons or r2Bit) else (nextButtons and r2Bit.inv())

        if (dpad == gpDpadMask && nextButtons == gpButtons &&
            abs(lx - gpLx) < 0.01f && abs(ly - gpLy) < 0.01f &&
            abs(rx - gpRx) < 0.01f && abs(ry - gpRy) < 0.01f &&
            abs(lt - gpLt) < 0.02f && abs(rt - gpRt) < 0.02f
        ) {
            return true
        }
        gpDpadMask = dpad
        gpButtons = nextButtons
        gpLx = lx
        gpLy = ly
        gpRx = rx
        gpRy = ry
        gpLt = lt
        gpRt = rt
        pushGamepadState(force = false)
        return true
    }

    private fun centeredAxis(ev: MotionEvent, axis: Int): Float {
        val v = ev.getAxisValue(axis)
        val range = ev.device?.getMotionRange(axis, ev.source)
        val dead = maxOf(range?.flat ?: 0f, 0.08f)
        return if (abs(v) <= dead) 0f else v.coerceIn(-1f, 1f)
    }

    private fun pushGamepadState(force: Boolean) {
        client.sendGamepad(gpButtons.toShort(), gpDpadMask.toByte(), gpLx, gpLy, gpRx, gpRy, gpLt, gpRt, force)
    }

    private fun resetGamepadStateAndNotify() {
        gpButtons = 0
        gpDpadMask = 0
        gpLx = 0f
        gpLy = 0f
        gpRx = 0f
        gpRy = 0f
        gpLt = 0f
        gpRt = 0f
        client.sendGamepad(0, 0, 0f, 0f, 0f, 0f, 0f, 0f, true)
    }

    private fun disconnectAndReturn() {
        controlsBar.visibility = View.GONE
        resetGamepadStateAndNotify()
        client.disconnect()
    }

    private fun applyStreamOrientation(landscape: Boolean) {
        runCatching {
            if (Build.VERSION.SDK_INT >= 24 && isInMultiWindowMode) return
            requestedOrientation = if (landscape) {
                ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            } else {
                ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            }
        }
    }

    private fun updateSurfaceLayout() {
        val parentW = playContainer.width
        val parentH = playContainer.height
        if (parentW <= 0 || parentH <= 0 || streamW <= 0 || streamH <= 0) return

        val targetW: Int
        val targetH: Int
        if (fillScreen) {
            targetW = parentW
            targetH = parentH
        } else {
            val scale = minOf(parentW.toFloat() / streamW, parentH.toFloat() / streamH)
            targetW = (streamW * scale).toInt().coerceAtLeast(1)
            targetH = (streamH * scale).toInt().coerceAtLeast(1)
        }
        for (v in listOf(surfaceView, casView)) {
            val lp = v.layoutParams as FrameLayout.LayoutParams
            lp.width = targetW
            lp.height = targetH
            lp.gravity = Gravity.CENTER
            v.layoutParams = lp
        }
    }

    private fun sectionTitle(text: String) = TextView(this).apply {
        this.text = text
        setTextColor(Color.parseColor("#7DD3FC"))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        typeface = Typeface.DEFAULT_BOLD
        setPadding(0, dp(4), 0, dp(6))
    }

    private fun pillButton(label: String, bgHex: String, fgHex: String, onClick: () -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        isFocusable = true
        setTextColor(Color.parseColor(fgHex))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        setPadding(dp(12), dp(6), dp(12), dp(6))
        minHeight = 0
        minimumHeight = 0
        minWidth = 0
        minimumWidth = 0
        background = focusableRoundedBox(bgHex, "#334155", 999)
        setOnClickListener { onClick() }
    }

    private fun focusableRoundedBox(fillHex: String, strokeHex: String, radiusDp: Int): StateListDrawable =
        StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), roundedBox(fillHex, "#7DD3FC", radiusDp, strokeWidthDp = 2))
            addState(intArrayOf(android.R.attr.state_pressed), roundedBox(fillHex, "#38BDF8", radiusDp, strokeWidthDp = 2))
            addState(intArrayOf(), roundedBox(fillHex, strokeHex, radiusDp, strokeWidthDp = 1))
        }

    private fun roundedBox(fillHex: String, strokeHex: String, radiusDp: Int, strokeWidthDp: Int = 1) = GradientDrawable().apply {
        setColor(Color.parseColor(fillHex))
        setStroke(dp(strokeWidthDp), Color.parseColor(strokeHex))
        cornerRadius = dp(radiusDp).toFloat()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun acquireMulticastLock() {
        runCatching {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
            multicastLock = wm.createMulticastLock("OrionDisplayLink").apply {
                setReferenceCounted(false)
                acquire()
            }
        }
    }

    private fun applyImmersiveUi() {
        if (Build.VERSION.SDK_INT >= 28) {
            runCatching {
                window.attributes = window.attributes.apply {
                    layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
            }
        }
        if (Build.VERSION.SDK_INT >= 30) {
            runCatching {
                window.insetsController?.let {
                    it.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
                    it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                }
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                    or View.SYSTEM_UI_FLAG_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                )
        }
    }

    companion object {
        const val EXTRA_HOST_IP = "host_ip"
        const val EXTRA_PIN = "pin"
    }
}
