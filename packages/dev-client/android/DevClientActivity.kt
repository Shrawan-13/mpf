package dev.mpf.devclient

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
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
 * Expo-Dev-Client-style launcher:
 *  - shows previous dev-server connections (persisted on device), with
 *    the app name fetched from the server and last-connected time;
 *    tap a row to reconnect, Remove to forget it;
 *  - manual host/port connect + QR scan pairing;
 *  - on a successful bundle, swaps to the full-screen app view; the
 *    "Dev home" button returns here without disconnecting.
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
    private lateinit var resultTitle: TextView
    private lateinit var resultView: TextView

    private lateinit var prefs: SharedPreferences

    @Volatile private var socket: Socket? = null
    @Volatile private var writer: PrintWriter? = null
    @Volatile private var currentHost: String = ""
    @Volatile private var currentPort: Int = 8765
    @Volatile private var currentAppName: String = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = getSharedPreferences("mpf_devclient", MODE_PRIVATE)
        buildUi()
        renderRecents()
        log("Tip: USB works everywhere (adb reverse). Wi-Fi needs both devices on the same LAN.")
    }

    // ---------------- UI ----------------

    private fun buildUi() {
        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        val pad = 40
        root.setPadding(pad, pad, pad, pad)

        val title = TextView(this)
        title.text = "MPF Dev Client"
        title.textSize = 26f
        root.addView(title)

        statusView = TextView(this)
        statusView.text = "disconnected"
        statusView.setPadding(0, 8, 0, 16)
        root.addView(statusView)

        // ---- home (launcher) ----
        homeContainer = LinearLayout(this)
        homeContainer.orientation = LinearLayout.VERTICAL

        val recentsHeader = TextView(this)
        recentsHeader.text = "Previous connections"
        recentsHeader.textSize = 18f
        homeContainer.addView(recentsHeader)

        recentsView = LinearLayout(this)
        recentsView.orientation = LinearLayout.VERTICAL
        recentsView.setPadding(0, 12, 0, 24)
        homeContainer.addView(recentsView)

        val manualHeader = TextView(this)
        manualHeader.text = "Connect to a dev server"
        manualHeader.textSize = 18f
        homeContainer.addView(manualHeader)

        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        hostInput = EditText(this)
        hostInput.setText("127.0.0.1")
        hostInput.hint = "host / IP"
        portInput = EditText(this)
        portInput.setText("8765")
        portInput.hint = "port"
        row.addView(hostInput, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(portInput, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.4f))
        homeContainer.addView(row)

        connectButton = Button(this)
        connectButton.text = "Connect"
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
        homeContainer.addView(connectButton)

        val scanButton = Button(this)
        scanButton.text = "Scan QR code"
        scanButton.setOnClickListener { onScanClicked() }
        homeContainer.addView(scanButton)

        val logHeader = TextView(this)
        logHeader.text = "Log"
        logHeader.textSize = 16f
        logHeader.setPadding(0, 32, 0, 0)
        homeContainer.addView(logHeader)

        val logScroll = ScrollView(this)
        logView = TextView(this)
        logView.textSize = 12f
        logScroll.addView(logView)
        homeContainer.addView(
            logScroll,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f),
        )
        root.addView(homeContainer, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f,
        ))

        // ---- app/result view ----
        resultContainer = LinearLayout(this)
        resultContainer.orientation = LinearLayout.VERTICAL
        resultContainer.visibility = View.GONE

        resultTitle = TextView(this)
        resultTitle.textSize = 20f
        resultContainer.addView(resultTitle)

        val backRow = LinearLayout(this)
        backRow.orientation = LinearLayout.HORIZONTAL
        val homeButton = Button(this)
        homeButton.text = "Dev home"
        homeButton.setOnClickListener { showHome() }
        val disconnectButton = Button(this)
        disconnectButton.text = "Disconnect"
        disconnectButton.setOnClickListener {
            disconnect()
            showHome()
        }
        backRow.addView(homeButton)
        backRow.addView(disconnectButton)
        resultContainer.addView(backRow)

        resultView = TextView(this)
        resultView.textSize = 20f
        resultView.setPadding(0, 40, 0, 0)
        resultContainer.addView(resultView)

        root.addView(resultContainer, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f,
        ))

        setContentView(root)
    }

    private fun showHome() {
        resultContainer.visibility = View.GONE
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
        val sorted = list.sortedByDescending { it.lastConnected }
        saveRecents(sorted)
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
            empty.setPadding(0, 8, 0, 8)
            recentsView.addView(empty)
            return
        }
        for (r in list) {
            val row = LinearLayout(this)
            row.orientation = LinearLayout.HORIZONTAL
            row.setPadding(0, 14, 0, 14)
            row.isClickable = true

            val textCol = LinearLayout(this)
            textCol.orientation = LinearLayout.VERTICAL
            val nameView = TextView(this)
            nameView.text = r.appName.ifBlank { "Dev server" }
            nameView.textSize = 17f
            val subView = TextView(this)
            subView.text = "${r.host}:${r.port}  ·  ${relativeTime(r.lastConnected)}"
            subView.textSize = 13f
            textCol.addView(nameView)
            textCol.addView(subView)
            row.addView(textCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

            val remove = Button(this)
            remove.text = "Remove"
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
            recentsView.addView(row)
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

    /** Accepts JSON {"host":..,"port":..}, "host:port", a URL, or a bare host. */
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
        setStatus("connecting to $host:$port ...")
        connectButton.isEnabled = false
        thread(name = "mpf-dev-socket") {
            try {
                val s = Socket()
                // 5s timeout: an unreachable Wi-Fi host must fail fast
                // with a useful message instead of hanging.
                s.connect(InetSocketAddress(host, port), 5000)
                socket = s
                val w = PrintWriter(s.getOutputStream(), true)
                writer = w
                val hello = JSONObject()
                    .put("type", "hello")
                    .put("protocol", 1)
                    .put("clientVersion", "0.4.0")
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
            // fetched from the server — this is what previous connections show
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
                setStatus("error in bundle #$bundleId (showing last good)")
                log(result)
                log("fix the Lua and save — reload is automatic")
            } else {
                resultView.text = result
                val shownName = currentAppName.ifBlank { entry }
                resultTitle.text = shownName
                sendApplied(bundleId, true, null)
                setStatus("bundle #$bundleId applied · $currentHost:$currentPort")
                log("applied bundle #$bundleId ($shownName)")
                showResult()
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
