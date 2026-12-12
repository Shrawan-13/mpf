package dev.mpf.devclient

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import dev.mpf.host.NativeBridge
import dev.mpf.host.UiHost
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.io.PrintWriter
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread
import kotlin.math.sqrt

/**
 * @mpf/dev-client — an Expo-Dev-Client-style LAUNCHER shell, not part of
 * the app's own UI.
 *
 * Two modes:
 *  1. Launcher (this dev-client UI): previous connections (app name
 *     fetched from the server, last-connected time), manual connect,
 *     QR pairing. Header/status live HERE only.
 *  2. App: once a bundle applies, the screen shows exactly what the
 *     release build shows — full-screen app content, no dev chrome.
 *     Dev tools are a hidden menu (Expo-style): shake the device
 *     (or long-press) to toggle it. It also appears automatically
 *     when a bundle errors (redbox-style).
 *
 * Protocol v1 (newline-delimited JSON over TCP): see handleMessage.
 * UI is framework-only native views (lightweight, zero deps beyond ZXing
 * for QR decode); safe-area insets applied on the root.
 */
class DevClientActivity : Activity() {

    private data class Recent(
        val host: String,
        val port: Int,
        var appName: String,
        var lastConnected: Long,
    )

    private lateinit var rootView: LinearLayout
    private lateinit var statusView: TextView
    private lateinit var homeContainer: LinearLayout
    private lateinit var recentsView: LinearLayout
    private lateinit var logView: TextView
    private lateinit var hostInput: EditText
    private lateinit var portInput: EditText
    private lateinit var connectButton: Button

    // app mode
    private lateinit var resultContainer: FrameLayout
    private lateinit var uiHost: UiHost
    private lateinit var resultView: TextView
    private lateinit var devMenu: LinearLayout
    private lateinit var menuTitle: TextView
    private lateinit var menuStatus: TextView

    private lateinit var prefs: SharedPreferences
    private var sensorManager: SensorManager? = null
    private var shakeListener: SensorEventListener? = null
    private var lastShakeMs = 0L

    @Volatile private var socket: Socket? = null
    @Volatile private var writer: PrintWriter? = null
    @Volatile private var currentHost: String = ""
    @Volatile private var currentPort: Int = 8765
    @Volatile private var currentAppName: String = ""
    @Volatile private var currentEntryFile: File? = null
    @Volatile private var hintShown = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = getSharedPreferences("mpf_devclient", MODE_PRIVATE)
        buildUi()
        NativeBridge.initHost(uiHost)
        renderRecents()
        log("USB works everywhere (adb reverse). Wi-Fi needs both devices on the same LAN.")
        setupShake()
    }

    override fun onResume() {
        super.onResume()
        sensorManager?.let { sm ->
            shakeListener?.let { listener ->
                sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.let { sensor ->
                    sm.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_UI)
                }
            }
        }
    }

    override fun onPause() {
        shakeListener?.let { sensorManager?.unregisterListener(it) }
        super.onPause()
    }

    /** Expo-style shake gesture -> toggle the hidden dev menu. */
    private fun setupShake() {
        sensorManager = getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        shakeListener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent?) {
                if (event == null || resultContainer.visibility != View.VISIBLE) return
                val x = event.values[0]
                val y = event.values[1]
                val z = event.values[2]
                val gForce = sqrt((x * x + y * y + z * z).toDouble()) / SensorManager.GRAVITY_EARTH
                val now = System.currentTimeMillis()
                if (gForce > 2.4 && now - lastShakeMs > 900) {
                    lastShakeMs = now
                    toggleDevMenu()
                }
            }

            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
        }
    }

    private fun toggleDevMenu() {
        devMenu.visibility =
            if (devMenu.visibility == View.VISIBLE) View.GONE else View.VISIBLE
    }

    // ---------------- styling helpers (framework-only) ----------------

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun roundedFill(colorHex: String, radiusDp: Int, strokeHex: String? = null): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(Color.parseColor(colorHex))
            if (strokeHex != null) setStroke(dp(1), Color.parseColor(strokeHex))
        }
    }

    /** Base padding + system-bar insets (safe area), edge-to-edge ready. */
    // Launcher mode gets breathing-room base padding; app mode gets
    // insets only (exactly like the release host), so the app's own
    // background fills the screen edge-to-edge instead of floating
    // inside a white frame.
    private var baseL = 0
    private var baseT = 0
    private var baseR = 0
    private var baseB = 0

    private fun setLauncherPadding() {
        baseL = dp(20); baseT = dp(16); baseR = dp(20); baseB = dp(16)
        refreshSafePadding()
    }

    private fun setAppPadding() {
        baseL = 0; baseT = 0; baseR = 0; baseB = 0
        refreshSafePadding()
    }

    private fun refreshSafePadding() {
        if (Build.VERSION.SDK_INT >= 30) {
            rootView.requestApplyInsets()
        } else {
            val resId = resources.getIdentifier("status_bar_height", "dimen", "android")
            val statusBar = if (resId > 0) resources.getDimensionPixelSize(resId) else dp(24)
            rootView.setPadding(baseL, baseT + statusBar, baseR, baseB)
        }
    }

    private fun applySafeArea(root: View) {
        setLauncherPadding()
        if (Build.VERSION.SDK_INT >= 30) {
            root.setOnApplyWindowInsetsListener { v, insets ->
                val sys = insets.getInsets(WindowInsets.Type.systemBars())
                v.setPadding(baseL + sys.left, baseT + sys.top, baseR + sys.right, baseB + sys.bottom)
                insets
            }
            root.requestApplyInsets()
        }
    }

    private fun primaryButton(text: String): Button {
        val b = Button(this)
        b.text = text
        b.textSize = 16f
        b.setTextColor(Color.parseColor("#0B0F14"))
        b.background = roundedFill("#3ECF8E", 14)
        b.isAllCaps = false
        return b
    }

    private fun ghostButton(text: String, colorHex: String = "#3ECF8E"): Button {
        val b = Button(this)
        b.text = text
        b.textSize = 14f
        b.setTextColor(Color.parseColor(colorHex))
        b.background = roundedFill("#141920", 14, "#2A323D")
        b.isAllCaps = false
        return b
    }

    private fun field(hint: String, value: String): EditText {
        val e = EditText(this)
        e.hint = hint
        e.setText(value)
        e.textSize = 16f
        e.setTextColor(Color.parseColor("#F2F4F7"))
        e.setHintTextColor(Color.parseColor("#6B7686"))
        e.background = roundedFill("#171C23", 14, "#262E39")
        e.setPadding(dp(14), dp(10), dp(14), dp(10))
        e.isSingleLine = true
        return e
    }

    private fun sectionLabel(text: String): TextView {
        val t = TextView(this)
        t.text = text
        t.textSize = 12f
        t.setTextColor(Color.parseColor("#8A94A6"))
        t.setTypeface(t.typeface, android.graphics.Typeface.BOLD)
        if (Build.VERSION.SDK_INT >= 21) t.letterSpacing = 0.12f
        t.setPadding(0, dp(22), 0, dp(10))
        return t
    }

    // ---------------- UI: launcher + clean app mode ----------------

    private fun buildUi() {
        rootView = LinearLayout(this)
        rootView.orientation = LinearLayout.VERTICAL
        rootView.setBackgroundColor(Color.parseColor("#0F1216"))

        // ---- launcher (dev-client home). Header/status live ONLY here. ----
        homeContainer = LinearLayout(this)
        homeContainer.orientation = LinearLayout.VERTICAL

        val title = TextView(this)
        title.text = "MPF Dev Client"
        title.textSize = 26f
        title.setTextColor(Color.parseColor("#F2F4F7"))
        title.setTypeface(title.typeface, android.graphics.Typeface.BOLD)
        homeContainer.addView(title)

        statusView = TextView(this)
        statusView.text = "disconnected"
        statusView.textSize = 13f
        statusView.setTextColor(Color.parseColor("#3ECF8E"))
        statusView.background = roundedFill("#141920", 999, "#262E39")
        statusView.setPadding(dp(12), dp(6), dp(12), dp(6))
        val statusParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        )
        statusParams.topMargin = dp(10)
        statusView.layoutParams = statusParams
        homeContainer.addView(statusView)

        homeContainer.addView(sectionLabel("PREVIOUS CONNECTIONS"))

        recentsView = LinearLayout(this)
        recentsView.orientation = LinearLayout.VERTICAL
        homeContainer.addView(recentsView)

        homeContainer.addView(sectionLabel("CONNECT TO A DEV SERVER"))

        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        hostInput = field("host / IP", "127.0.0.1")
        portInput = field("port", "8765")
        row.addView(hostInput, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginEnd = dp(10)
        })
        row.addView(portInput, LinearLayout.LayoutParams(dp(96), ViewGroup.LayoutParams.WRAP_CONTENT))
        homeContainer.addView(row)

        connectButton = primaryButton("Connect")
        connectButton.setOnClickListener {
            if (socket != null) {
                disconnect()
            } else {
                connect(
                    hostInput.text.toString().trim().ifEmpty { "127.0.0.1" },
                    portInput.text.toString().trim().toIntOrNull() ?: 8765,
                )
            }
        }
        val connectParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(52),
        )
        connectParams.topMargin = dp(12)
        connectButton.layoutParams = connectParams
        homeContainer.addView(connectButton)

        val scanButton = ghostButton("Scan QR code")
        scanButton.setOnClickListener { onScanClicked() }
        val scanParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(48),
        )
        scanParams.topMargin = dp(10)
        scanButton.layoutParams = scanParams
        homeContainer.addView(scanButton)

        homeContainer.addView(sectionLabel("LOG"))

        val logScroll = ScrollView(this)
        logScroll.background = roundedFill("#12161C", 14, "#20262F")
        logView = TextView(this)
        logView.textSize = 12f
        logView.setTextColor(Color.parseColor("#9AA3B2"))
        logView.typeface = android.graphics.Typeface.MONOSPACE
        logView.setPadding(dp(12), dp(10), dp(12), dp(10))
        logScroll.addView(logView)
        homeContainer.addView(
            logScroll,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f),
        )
        rootView.addView(homeContainer, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f,
        ))

        // ---- app mode: exactly what the release build shows ----
        // No title, no status, no dev chrome. Mirrors MainActivity's
        // placeholder look (white window, dark text, safe padding).
        resultContainer = FrameLayout(this)
        resultContainer.visibility = View.GONE
        resultContainer.setBackgroundColor(Color.WHITE)

        // The app's own view hierarchy (mpf.ui renders here). This is the
        // same UiHost the release build uses — dev mode changes nothing
        // about what the app looks like.
        uiHost = UiHost(this)
        uiHost.setOnLongClickListener {
            toggleDevMenu()
            true
        }
        // Lua print() and Java exceptions flow: launcher log + dev server.
        uiHost.onLog = { level, tag, message ->
            log("[$tag] $message")
            sendLog(level, tag, message)
        }
        resultContainer.addView(
            uiHost,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )

        resultView = TextView(this)
        resultView.visibility = View.GONE
        resultView.textSize = 20f
        resultView.setTextColor(Color.parseColor("#111314"))
        resultView.setPadding(dp(4), dp(8), dp(4), dp(4))
        // Fallback gesture for emulators: long-press toggles the dev menu.
        resultView.setOnLongClickListener {
            toggleDevMenu()
            true
        }
        resultContainer.addView(
            resultView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )

        // Hidden dev menu (shake / long-press): the only dev UI in app mode.
        devMenu = LinearLayout(this)
        devMenu.orientation = LinearLayout.VERTICAL
        devMenu.visibility = View.GONE
        devMenu.background = roundedFill("#171C23", 18, "#262E39")
        devMenu.setPadding(dp(18), dp(14), dp(18), dp(14))

        val menuHeader = TextView(this)
        menuHeader.text = "Dev menu"
        menuHeader.textSize = 12f
        menuHeader.setTextColor(Color.parseColor("#8A94A6"))
        menuHeader.setTypeface(menuHeader.typeface, android.graphics.Typeface.BOLD)
        if (Build.VERSION.SDK_INT >= 21) menuHeader.letterSpacing = 0.12f
        devMenu.addView(menuHeader)

        menuTitle = TextView(this)
        menuTitle.textSize = 17f
        menuTitle.setTextColor(Color.parseColor("#F2F4F7"))
        menuTitle.setTypeface(menuTitle.typeface, android.graphics.Typeface.BOLD)
        menuTitle.setPadding(0, dp(6), 0, 0)
        devMenu.addView(menuTitle)

        menuStatus = TextView(this)
        menuStatus.textSize = 13f
        menuStatus.setTextColor(Color.parseColor("#9AA3B2"))
        menuStatus.setPadding(0, dp(2), 0, dp(10))
        devMenu.addView(menuStatus)

        val menuRow = LinearLayout(this)
        menuRow.orientation = LinearLayout.HORIZONTAL
        val reloadButton = ghostButton("Reload")
        reloadButton.setOnClickListener { rerunCurrentEntry() }
        val homeButton = ghostButton("Dev home")
        homeButton.setOnClickListener { showHome() }
        val disconnectButton = ghostButton("Disconnect", "#FF7A72")
        disconnectButton.setOnClickListener {
            disconnect()
            showHome()
        }
        menuRow.addView(reloadButton, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
        menuRow.addView(homeButton, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
        menuRow.addView(disconnectButton, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        devMenu.addView(menuRow)

        val menuParams = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM,
        )
        menuParams.setMargins(dp(12), dp(12), dp(12), dp(12))
        resultContainer.addView(devMenu, menuParams)

        rootView.addView(resultContainer, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f,
        ))

        setContentView(rootView)
        applySafeArea(rootView)
    }

    private fun showHome() {
        devMenu.visibility = View.GONE
        resultContainer.visibility = View.GONE
        homeContainer.visibility = View.VISIBLE
        rootView.setBackgroundColor(Color.parseColor("#0F1216"))
        setLauncherPadding()
        renderRecents()
    }

    private fun showResult() {
        homeContainer.visibility = View.GONE
        resultContainer.visibility = View.VISIBLE
        // app mode mirrors the release build's window: insets-only
        // padding, so the app background fills the screen edge-to-edge
        rootView.setBackgroundColor(Color.WHITE)
        setAppPadding()
    }

    private fun rerunCurrentEntry() {
        val entry = currentEntryFile ?: return
        if (!entry.isFile) return
        val result = NativeBridge.runLuaFile(entry.absolutePath)
        if (!result.startsWith("MPF:")) {
            if (result.isNotEmpty() && !uiHost.hasContent()) {
                resultView.text = result
                resultView.visibility = View.VISIBLE
            } else {
                resultView.visibility = View.GONE
            }
            menuStatus.text = "reloaded locally"
        } else {
            menuStatus.text = result
        }
    }

    // ---------------- recents (persisted) ----------------

    private fun loadRecents(): MutableList<Recent> {
        val raw = prefs.getString("recent_servers", null) ?: return mutableListOf()
        val out = mutableListOf<Recent>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                out.add(
                    Recent(
                        host = o.optString("host"),
                        port = o.optInt("port", 8765),
                        appName = o.optString("appName"),
                        lastConnected = o.optLong("lastConnected", 0),
                    )
                )
            }
        } catch (_: Exception) {
        }
        return out.sortedByDescending { it.lastConnected }.toMutableList()
    }

    private fun saveRecents(list: List<Recent>) {
        val arr = JSONArray()
        for (r in list) {
            arr.put(
                JSONObject()
                    .put("host", r.host)
                    .put("port", r.port)
                    .put("appName", r.appName)
                    .put("lastConnected", r.lastConnected)
            )
        }
        prefs.edit().putString("recent_servers", arr.toString()).apply()
    }

    private fun upsertRecent(host: String, port: Int, appName: String) {
        val list = loadRecents()
        val existing = list.firstOrNull { it.host == host && it.port == port }
        if (existing != null) {
            if (appName.isNotBlank()) existing.appName = appName
            existing.lastConnected = System.currentTimeMillis()
        } else {
            list.add(0, Recent(host, port, appName, System.currentTimeMillis()))
        }
        saveRecents(list.sortedByDescending { it.lastConnected })
        runOnUiThread { renderRecents() }
    }

    private fun renderRecents() {
        if (!::recentsView.isInitialized) return
        recentsView.removeAllViews()
        val list = loadRecents()
        if (list.isEmpty()) {
            val empty = TextView(this)
            empty.text = "No previous connections yet.\n" +
                "Start a dev server (`mpf dev` or `mpf server`), then connect below — " +
                "it will show up here next time."
            empty.textSize = 14f
            empty.setTextColor(Color.parseColor("#8A94A6"))
            empty.setPadding(dp(4), dp(4), dp(4), dp(4))
            recentsView.addView(empty)
            return
        }
        for (r in list) {
            val row = LinearLayout(this)
            row.orientation = LinearLayout.HORIZONTAL
            row.gravity = Gravity.CENTER_VERTICAL
            row.background = roundedFill("#171C23", 16, "#262E39")
            row.setPadding(dp(16), dp(12), dp(8), dp(12))
            row.isClickable = true
            val rowParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            )
            rowParams.bottomMargin = dp(10)

            val textCol = LinearLayout(this)
            textCol.orientation = LinearLayout.VERTICAL
            val nameView = TextView(this)
            nameView.text = r.appName.ifBlank { "Dev server" }
            nameView.textSize = 17f
            nameView.setTextColor(Color.parseColor("#F2F4F7"))
            nameView.setTypeface(nameView.typeface, android.graphics.Typeface.BOLD)
            val subView = TextView(this)
            subView.text = "${r.host}:${r.port}  ·  ${relativeTime(r.lastConnected)}"
            subView.textSize = 13f
            subView.setTextColor(Color.parseColor("#8A94A6"))
            textCol.addView(nameView)
            textCol.addView(subView)
            row.addView(textCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

            val remove = TextView(this)
            remove.text = "Remove"
            remove.textSize = 13f
            remove.setTextColor(Color.parseColor("#FF7A72"))
            remove.setPadding(dp(12), dp(10), dp(12), dp(10))
            remove.setOnClickListener {
                val updated = loadRecents().filterNot { it.host == r.host && it.port == r.port }
                saveRecents(updated)
                renderRecents()
                log("removed ${r.host}:${r.port}")
            }
            row.addView(remove)

            row.setOnClickListener {
                hostInput.setText(r.host)
                portInput.setText(r.port.toString())
                if (socket == null) {
                    connect(r.host, r.port)
                } else {
                    log("already connected — disconnect first")
                }
            }
            recentsView.addView(row, rowParams)
        }
    }

    private fun relativeTime(ms: Long): String {
        if (ms <= 0L) return "never"
        val diffMin = (System.currentTimeMillis() - ms) / 60000
        return when {
            diffMin < 1 -> "just now"
            diffMin < 60 -> "${diffMin}m ago"
            diffMin < 60 * 24 -> "${diffMin / 60}h ago"
            diffMin < 60 * 24 * 7 -> "${diffMin / (60 * 24)}d ago"
            else -> SimpleDateFormat("MMM d", Locale.US).format(Date(ms))
        }
    }

    // ---------------- QR pairing ----------------

    private fun onScanClicked() {
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            launchScanner()
        } else {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), REQ_CAMERA)
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_CAMERA) {
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                launchScanner()
            } else {
                log("camera permission denied — type the host/port manually instead")
            }
        }
    }

    private fun launchScanner() {
        startActivityForResult(Intent(this, QrScannerActivity::class.java), REQ_QR)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_QR || resultCode != RESULT_OK) return
        val text = data?.getStringExtra("qr_text")?.trim().orEmpty()
        if (text.isEmpty()) return
        val (host, port) = parsePairingText(text)
        if (host == null) {
            log("could not read pairing info from QR: $text")
            return
        }
        hostInput.setText(host)
        portInput.setText((port ?: 8765).toString())
        log("paired from QR: $host:${port ?: 8765}")
        connect(host, port ?: 8765)
    }

    private fun parsePairingText(text: String): Pair<String?, Int?> {
        try {
            val o = JSONObject(text)
            val h = o.optString("host")
            if (h.isNotBlank()) return h to o.optInt("port", 8765).takeIf { it > 0 }
        } catch (_: Exception) {
        }
        val cleaned = text.removePrefix("mpf://").removePrefix("http://").removePrefix("https://")
        val hostPart = cleaned.substringBefore("/")
        val bits = hostPart.split(":")
        val p = bits.getOrNull(1)?.toIntOrNull()
        return bits[0].ifBlank { null } to p
    }

    // ---------------- connection ----------------

    private fun connect(host: String, port: Int) {
        currentHost = host
        currentPort = port
        setStatus("connecting to $host:$port …")
        connectButton.isEnabled = false
        thread(name = "mpf-dev-socket") {
            try {
                val s = Socket()
                s.connect(InetSocketAddress(host, port), 5000)
                socket = s
                val w = PrintWriter(s.getOutputStream(), true)
                writer = w
                val hello = JSONObject()
                    .put("type", "hello")
                    .put("protocol", 1)
                    .put("clientVersion", "0.4.3")
                    .put("project", applicationInfo.loadLabel(packageManager).toString())
                w.println(hello.toString())
                runOnUiThread {
                    setStatus("connected to $host:$port")
                    connectButton.text = "Disconnect"
                    connectButton.isEnabled = true
                }
                val reader = BufferedReader(InputStreamReader(s.getInputStream(), "UTF-8"))
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isNotBlank()) handleMessage(line)
                }
            } catch (e: Exception) {
                val hint = when (e) {
                    is UnknownHostException ->
                        "unknown host '$host' — check the IP you typed"
                    is ConnectException ->
                        "connection refused at $host:$port — is the dev server running there? " +
                            "USB/emulator: run `mpf dev` or `mpf server` on the PC (sets adb reverse), " +
                            "then dial 127.0.0.1:$port"
                    is SocketTimeoutException ->
                        "timed out reaching $host:$port — phone and PC must be on the same Wi-Fi " +
                            "(a phone hotspot often blocks this — use USB), router AP/guest isolation " +
                            "off, and inbound TCP $port allowed in the PC firewall"
                    else -> (e.message ?: e.toString())
                }
                runOnUiThread { log("connect failed: $hint") }
            } finally {
                socket = null
                writer = null
                runOnUiThread {
                    if (!isFinishing) {
                        setStatus("disconnected")
                        connectButton.text = "Connect"
                        connectButton.isEnabled = true
                    }
                }
            }
        }
    }

    private fun disconnect() {
        try {
            socket?.close()
        } catch (_: Exception) {
        }
        socket = null
    }

    override fun onDestroy() {
        disconnect()
        super.onDestroy()
    }

    private fun handleMessage(line: String) {
        val msg = try {
            JSONObject(line)
        } catch (e: Exception) {
            runOnUiThread { log("bad server message: ${e.message}") }
            return
        }
        when (msg.optString("type")) {
            "welcome", "reload" -> applyBundle(msg)
            else -> runOnUiThread { log("server: $line") }
        }
    }

    private fun applyBundle(msg: JSONObject) {
        val bundleId = msg.optLong("bundleId", -1)
        val entry = msg.optString("entry", "main.lua")
        val appName = msg.optString("appName")
        val files = msg.optJSONObject("files") ?: JSONObject()
        val deleted = msg.optJSONArray("deleted")

        if (appName.isNotBlank()) {
            currentAppName = appName
            upsertRecent(currentHost, currentPort, appName)
        }

        val bundleDir = File(filesDir, "bundle")
        bundleDir.mkdirs()
        if (deleted != null) {
            for (i in 0 until deleted.length()) {
                val rel = deleted.optString(i)
                if (isSafeRelPath(rel)) File(bundleDir, rel).delete()
            }
        }
        val keys = files.keys()
        while (keys.hasNext()) {
            val rel = keys.next()
            if (!isSafeRelPath(rel)) continue
            val dest = File(bundleDir, rel)
            dest.parentFile?.mkdirs()
            dest.writeText(files.optString(rel))
        }

        val entryFile = File(bundleDir, entry)
        if (!entryFile.isFile) {
            sendApplied(bundleId, false, "entry $entry not in bundle")
            runOnUiThread { log("bundle #$bundleId: entry $entry missing") }
            return
        }
        currentEntryFile = entryFile

        runOnUiThread {
            val result = NativeBridge.runLuaFile(entryFile.absolutePath)
            menuTitle.text = currentAppName.ifBlank { entry }
            if (result.startsWith("MPF:")) {
                // redbox-style: keep last good app content, surface dev menu
                sendApplied(bundleId, false, result)
                menuStatus.text = result
                showResult()
                devMenu.visibility = View.VISIBLE
                log(result)
            } else {
                if (result.isNotEmpty() && !uiHost.hasContent()) {
                    resultView.text = result
                    resultView.visibility = View.VISIBLE
                } else {
                    resultView.visibility = View.GONE
                }
                menuStatus.text = "bundle #$bundleId · $currentHost:$currentPort"
                setStatus("bundle #$bundleId applied · $currentHost:$currentPort")
                sendApplied(bundleId, true, null)
                log("applied bundle #$bundleId")
                showResult()
                devMenu.visibility = View.GONE
                if (!hintShown) {
                    hintShown = true
                    Toast.makeText(
                        this, "Shake or long-press for dev menu", Toast.LENGTH_SHORT,
                    ).show()
                }
            }
        }
    }

    private fun isSafeRelPath(rel: String): Boolean =
        rel.endsWith(".lua") && !rel.contains("..") && !rel.startsWith("/")

    private fun sendLog(level: String, tag: String, message: String) {
        val w = writer ?: return
        try {
            w.println(
                JSONObject()
                    .put("type", "log")
                    .put("level", level)
                    .put("tag", tag)
                    .put("message", message)
                    .toString(),
            )
        } catch (_: Exception) {
        }
    }

    private fun sendApplied(bundleId: Long, ok: Boolean, error: String?) {
        val msg = JSONObject()
            .put("type", "applied")
            .put("bundleId", bundleId)
            .put("ok", ok)
            .put("error", error ?: JSONObject.NULL)
        try {
            writer?.println(msg.toString())
        } catch (_: Exception) {
        }
    }

    private fun setStatus(s: String) {
        if (::statusView.isInitialized) statusView.text = s
    }

    private fun log(s: String) {
        if (!::logView.isInitialized) return
        val current = logView.text.toString()
        val lines = current.lines().takeLast(80)
        logView.text = (lines + s).joinToString("\n")
    }

    companion object {
        private const val REQ_CAMERA = 43
        private const val REQ_QR = 42
    }
}
