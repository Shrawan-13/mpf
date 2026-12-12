package dev.mpf.devclient

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import dev.mpf.host.NativeBridge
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

/**
 * @mpf/dev-client home screen (package-provided, NOT core host code).
 *
 * Expo-Dev-Client-style launcher with a lightweight dependency-free UI:
 *  - previous dev-server connections (persisted), app name fetched from
 *    the server, last-connected time; tap to reconnect, Remove to forget;
 *  - manual host/port connect + QR scan pairing;
 *  - on a successful bundle the app takes the FULL screen — dev controls
 *    are hidden; long-press the app to surface the slim dev bar
 *    (Dev home / Disconnect);
 *  - safe-area insets applied on the root (edge-to-edge ready).
 *
 * Protocol v1 (newline-delimited JSON over TCP):
 *   client -> server: {"type":"hello","protocol":1,"clientVersion":"..." ,...}
 *   server -> client: {"type":"welcome","bundleId":N,"appName":"...","appId":"...",
 *                      "entry":"main.lua","files":{...}}
 *   server -> client: {"type":"reload", ...same, "deleted":[...]}
 *   client -> server: {"type":"applied","bundleId":N,"ok":bool,"error":...}
 */
class DevClientActivity : Activity() {

    private data class Recent(
        val host: String,
        val port: Int,
        var appName: String,
        var lastConnected: Long,
    )

    private lateinit var statusView: TextView
    private lateinit var homeContainer: LinearLayout
    private lateinit var recentsView: LinearLayout
    private lateinit var logView: TextView
    private lateinit var hostInput: EditText
    private lateinit var portInput: EditText
    private lateinit var connectButton: Button
    private lateinit var resultContainer: LinearLayout
    private lateinit var devBar: LinearLayout
    private lateinit var resultTitle: TextView
    private lateinit var resultView: TextView

    private lateinit var prefs: SharedPreferences

    @Volatile private var socket: Socket? = null
    @Volatile private var writer: PrintWriter? = null
    @Volatile private var currentHost: String = ""
    @Volatile private var currentPort: Int = 8765
    @Volatile private var currentAppName: String = ""
    @Volatile private var hintShown = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = getSharedPreferences("mpf_devclient", MODE_PRIVATE)
        buildUi()
        renderRecents()
        log("USB works everywhere (adb reverse). Wi-Fi needs both devices on the same LAN.")
    }

    // ---------------- styling helpers (framework-only, no deps) ----------------

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun roundedFill(colorHex: String, radiusDp: Int, strokeHex: String? = null): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(Color.parseColor(colorHex))
            if (strokeHex != null) setStroke(dp(1), Color.parseColor(strokeHex))
        }
    }

    /** Base padding + system-bar insets (safe area), edge-to-edge safe. */
    private fun applySafeArea(root: View) {
        val baseL = dp(20); val baseT = dp(16); val baseR = dp(20); val baseB = dp(16)
        if (Build.VERSION.SDK_INT >= 30) {
            root.setOnApplyWindowInsetsListener { v, insets ->
                val sys = insets.getInsets(WindowInsets.Type.systemBars())
                v.setPadding(baseL + sys.left, baseT + sys.top, baseR + sys.right, baseB + sys.bottom)
                insets
            }
            root.requestApplyInsets()
        } else {
            val resId = resources.getIdentifier("status_bar_height", "dimen", "android")
            val statusBar = if (resId > 0) resources.getDimensionPixelSize(resId) else dp(24)
            root.setPadding(baseL, baseT + statusBar, baseR, baseB)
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

    // ---------------- UI ----------------

    private fun buildUi() {
        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setBackgroundColor(Color.parseColor("#0F1216"))

        val title = TextView(this)
        title.text = "MPF Dev Client"
        title.textSize = 26f
        title.setTextColor(Color.parseColor("#F2F4F7"))
        title.setTypeface(title.typeface, android.graphics.Typeface.BOLD)
        root.addView(title)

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
        root.addView(statusView)

        // ---- home (launcher) ----
        homeContainer = LinearLayout(this)
        homeContainer.orientation = LinearLayout.VERTICAL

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
        root.addView(homeContainer, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f,
        ))

        // ---- app/result view: clean full screen, dev bar hidden ----
        resultContainer = LinearLayout(this)
        resultContainer.orientation = LinearLayout.VERTICAL
        resultContainer.visibility = View.GONE

        devBar = LinearLayout(this)
        devBar.orientation = LinearLayout.HORIZONTAL
        devBar.visibility = View.GONE
        devBar.background = roundedFill("#171C23", 14, "#262E39")
        devBar.setPadding(dp(14), dp(8), dp(8), dp(8))
        devBar.gravity = android.view.Gravity.CENTER_VERTICAL

        resultTitle = TextView(this)
        resultTitle.textSize = 15f
        resultTitle.setTextColor(Color.parseColor("#F2F4F7"))
        resultTitle.setTypeface(resultTitle.typeface, android.graphics.Typeface.BOLD)
        devBar.addView(resultTitle, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        val homeButton = ghostButton("Dev home")
        homeButton.setOnClickListener { showHome() }
        devBar.addView(homeButton)

        val disconnectButton = ghostButton("Disconnect", "#FF7A72")
        disconnectButton.setOnClickListener {
            disconnect()
            showHome()
        }
        devBar.addView(disconnectButton)

        resultContainer.addView(devBar)

        resultView = TextView(this)
        resultView.textSize = 20f
        resultView.setTextColor(Color.parseColor("#F2F4F7"))
        resultView.setPadding(0, dp(24), 0, 0)
        // Dev controls are hidden while the app is on screen; long-press reveals them.
        resultView.setOnLongClickListener {
            devBar.visibility = if (devBar.visibility == View.VISIBLE) View.GONE else View.VISIBLE
            true
        }
        resultContainer.addView(resultView, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f,
        ))

        root.addView(resultContainer, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f,
        ))

        setContentView(root)
        applySafeArea(root)
    }

    private fun showHome() {
        resultContainer.visibility = View.GONE
        devBar.visibility = View.GONE
        homeContainer.visibility = View.VISIBLE
        renderRecents()
    }

    private fun showResult() {
        homeContainer.visibility = View.GONE
        resultContainer.visibility = View.VISIBLE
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
            row.gravity = android.view.Gravity.CENTER_VERTICAL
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
                    .put("clientVersion", "0.4.2")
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

        runOnUiThread {
            val result = NativeBridge.runLuaFile(entryFile.absolutePath)
            if (result.startsWith("MPF:")) {
                sendApplied(bundleId, false, result)
                devBar.visibility = View.VISIBLE
                setStatus("error in bundle #$bundleId (showing last good)")
                log(result)
                log("fix the Lua and save — reload is automatic")
            } else {
                resultView.text = result
                resultTitle.text = currentAppName.ifBlank { entry }
                sendApplied(bundleId, true, null)
                setStatus("bundle #$bundleId applied · $currentHost:$currentPort")
                log("applied bundle #$bundleId")
                showResult()
                if (!hintShown) {
                    hintShown = true
                    Toast.makeText(
                        this, "Long-press the app for dev options", Toast.LENGTH_SHORT,
                    ).show()
                }
            }
        }
    }

    private fun isSafeRelPath(rel: String): Boolean =
        rel.endsWith(".lua") && !rel.contains("..") && !rel.startsWith("/")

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
        statusView.text = s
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
