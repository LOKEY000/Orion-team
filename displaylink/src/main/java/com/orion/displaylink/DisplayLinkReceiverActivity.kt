package com.orion.displaylink

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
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

/**
 * Lightweight, Compose-free Android Activity designed to run smoothly even on 3 GB RAM / Snapdragon
 * 4xx tablets (Android 6.0+). Displays nearby Orion Display Link hosts, offers direct IP fallback,
 * and decodes H.264 + AAC directly onto a full-screen hardware SurfaceView.
 */
class DisplayLinkReceiverActivity : Activity(), DisplayLinkClient.Listener, SurfaceHolder.Callback {

    private lateinit var client: DisplayLinkClient
    private var multicastLock: WifiManager.MulticastLock? = null

    private lateinit var lobbyContainer: ScrollView
    private lateinit var hostsContainer: LinearLayout
    private lateinit var scanningText: TextView
    private lateinit var statusBanner: TextView
    private lateinit var ipInput: EditText
    private lateinit var pinInput: EditText

    private lateinit var playContainer: FrameLayout
    private lateinit var surfaceView: SurfaceView
    private lateinit var statsPill: TextView
    private lateinit var controlsBar: LinearLayout
    private lateinit var touchToggleBtn: Button
    private lateinit var muteBtn: Button
    private lateinit var scaleBtn: Button

    private var streamW = 16
    private var streamH = 9
    private var fillScreen = false
    private var touchEnabled = true
    private var showPill = true
    private var currentStats: DisplayLinkClient.Stats? = null

    private val prefs by lazy { getSharedPreferences("orion_display_link", Context.MODE_PRIVATE) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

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
            startStream(autoIp, DisplayLinkProtocol.DEFAULT_STREAM_PORT, autoPin, null)
        }
    }

    override fun onResume() {
        super.onResume()
        applyImmersiveUi()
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

    override fun surfaceCreated(holder: SurfaceHolder) {
        client.setSurface(holder.surface)
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        client.setSurface(holder.surface)
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        client.setSurface(null)
    }

    override fun onHostsChanged(hosts: List<DisplayLinkProtocol.DiscoveredHost>) {
        hostsContainer.removeAllViews()
        if (hosts.isEmpty()) {
            scanningText.visibility = View.VISIBLE
            return
        }
        scanningText.visibility = View.GONE
        for (h in hosts) {
            hostsContainer.addView(buildHostCard(h))
        }
    }

    override fun onVideoSizeChanged(width: Int, height: Int) {
        if (width > 0 && height > 0) {
            streamW = width
            streamH = height
            updateSurfaceLayout()
        }
    }

    override fun onStatsChanged(stats: DisplayLinkClient.Stats) {
        currentStats = stats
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
                    updateSurfaceLayout()
                }
                statsPill.visibility = if (showPill) View.VISIBLE else View.GONE
                val resTag = if (stats.width > 0) "${stats.height}p" else ""
                statsPill.text = String.format(
                    Locale.US,
                    "%s %d FPS · %dms · %.1f Mbps%s",
                    resTag,
                    stats.fps,
                    stats.pingMs,
                    stats.mbps,
                    if (stats.droppedFrames > 0) " · drop ${stats.droppedFrames}" else "",
                ).trim()
            }

            DisplayLinkClient.State.ERROR -> {
                playContainer.visibility = View.GONE
                lobbyContainer.visibility = View.VISIBLE
                client.startDiscovery()
                statusBanner.visibility = View.VISIBLE
                statusBanner.text = stats.message.ifBlank { "Connection failed" }
                statusBanner.setTextColor(Color.parseColor("#FCA5A5"))
            }

            DisplayLinkClient.State.DISCONNECTED, DisplayLinkClient.State.IDLE -> {
                playContainer.visibility = View.GONE
                lobbyContainer.visibility = View.VISIBLE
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
            setPadding(dp(24), dp(22), dp(24), dp(28))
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
            text = "Hardware-accelerated low-latency H.264 second screen"
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        })
        headerRow.addView(titleCol)

        val closeBtn = pillButton("Close", "#1E293B", "#CBD5E1") { finish() }
        headerRow.addView(closeBtn)
        content.addView(headerRow)

        val myIps = DisplayLinkProtocol.NetworkUtil.localIpAddresses().joinToString(", ").ifEmpty { "Connect to Wi-Fi or Host Hotspot" }
        content.addView(TextView(this).apply {
            text = "Device Wi-Fi: $myIps"
            setTextColor(Color.parseColor("#7DD3FC"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(0, dp(10), 0, dp(8))
        })

        statusBanner = TextView(this).apply {
            visibility = View.GONE
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = roundedBox("#172033", "#334155", 10)
        }
        content.addView(statusBanner, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(12)
        })

        content.addView(sectionTitle("NEARBY ORION HOSTS"))
        scanningText = TextView(this).apply {
            text = "Scanning local Wi-Fi & Hotspot… Start 'Cast to Tablet' inside Orion's pause menu on your phone."
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(dp(14), dp(14), dp(14), dp(14))
            background = roundedBox("#111827", "#1F2937", 12)
        }
        content.addView(scanningText)

        hostsContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        content.addView(hostsContainer)

        content.addView(sectionTitle("DIRECT CONNECT (BACKUP)").apply {
            setPadding(0, dp(18), 0, dp(8))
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
                statusBanner.text = "Enter host IP address shown inside Orion Cast menu"
                statusBanner.setTextColor(Color.parseColor("#FDE68A"))
                return@pillButton
            }
            val parts = raw.split(":")
            val ip = parts[0].trim()
            val port = parts.getOrNull(1)?.toIntOrNull() ?: DisplayLinkProtocol.DEFAULT_STREAM_PORT
            val pin = pinInput.text.toString().trim()
            startStream(ip, port, pin, null)
        }
        manualCard.addView(ipInput)
        manualCard.addView(pinInput)
        manualCard.addView(connectBtn)
        content.addView(manualCard)

        content.addView(TextView(this).apply {
            text = "Tip: For lowest delay on Snapdragon 4xx tablets, use 5 GHz Wi-Fi or connect directly to your phone's Wi-Fi hotspot, and choose 540p60 inside Orion's Cast menu."
            setTextColor(Color.parseColor("#64748B"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(0, dp(14), 0, 0)
        })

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
                startStream(host.address, host.port, "", host)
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
        AlertDialog.Builder(this)
            .setTitle("Enter PIN for ${host.name}")
            .setView(box)
            .setPositiveButton("Connect") { _, _ ->
                startStream(host.address, host.port, box.text.toString().trim(), host)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun startStream(ip: String, port: Int, pin: String, discovered: DisplayLinkProtocol.DiscoveredHost?) {
        prefs.edit().putString("last_ip", ip).putString("last_pin", pin).apply()
        client.connect(ip, port, pin, discovered)
    }

    private fun buildPlayUi(root: FrameLayout) {
        playContainer = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            visibility = View.GONE
        }

        surfaceView = SurfaceView(this).apply {
            holder.addCallback(this@DisplayLinkReceiverActivity)
            setOnTouchListener { v, ev ->
                if (!touchEnabled) return@setOnTouchListener false
                val w = v.width.toFloat()
                val h = v.height.toFloat()
                if (w <= 0f || h <= 0f) return@setOnTouchListener false
                val xNorm = (ev.x / w).coerceIn(0f, 1f)
                val yNorm = (ev.y / h).coerceIn(0f, 1f)
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> client.sendTouch(DisplayLinkProtocol.TOUCH_DOWN, xNorm, yNorm)
                    MotionEvent.ACTION_MOVE -> client.sendTouch(DisplayLinkProtocol.TOUCH_MOVE, xNorm, yNorm)
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> client.sendTouch(DisplayLinkProtocol.TOUCH_UP, xNorm, yNorm)
                }
                true
            }
        }
        playContainer.addView(surfaceView, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT, Gravity.CENTER))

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
        scaleBtn = pillButton("Fit", "#1E293B", "#E2E8F0") {
            fillScreen = !fillScreen
            scaleBtn.text = if (fillScreen) "Fill" else "Fit"
            updateSurfaceLayout()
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

        listOf(muteBtn, touchToggleBtn, scaleBtn, syncBtn, pillBtn, exitBtn).forEach { b ->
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

    private fun disconnectAndReturn() {
        controlsBar.visibility = View.GONE
        client.disconnect()
    }

    private fun updateSurfaceLayout() {
        val parentW = playContainer.width
        val parentH = playContainer.height
        if (parentW <= 0 || parentH <= 0 || streamW <= 0 || streamH <= 0) return

        val lp = surfaceView.layoutParams as FrameLayout.LayoutParams
        if (fillScreen) {
            lp.width = parentW
            lp.height = parentH
        } else {
            val scale = minOf(parentW.toFloat() / streamW, parentH.toFloat() / streamH)
            lp.width = (streamW * scale).toInt().coerceAtLeast(1)
            lp.height = (streamH * scale).toInt().coerceAtLeast(1)
        }
        lp.gravity = Gravity.CENTER
        surfaceView.layoutParams = lp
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
        setTextColor(Color.parseColor(fgHex))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        setPadding(dp(12), dp(6), dp(12), dp(6))
        minHeight = 0
        minimumHeight = 0
        minWidth = 0
        minimumWidth = 0
        background = roundedBox(bgHex, "#334155", 999)
        setOnClickListener { onClick() }
    }

    private fun roundedBox(fillHex: String, strokeHex: String, radiusDp: Int) = GradientDrawable().apply {
        setColor(Color.parseColor(fillHex))
        setStroke(dp(1), Color.parseColor(strokeHex))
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
        if (Build.VERSION.SDK_INT >= 30) {
            window.insetsController?.let {
                it.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
                it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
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
