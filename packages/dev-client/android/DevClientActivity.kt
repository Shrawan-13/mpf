package dev.mpf.devclient

import android.app.Activity
import android.os.Bundle
import android.text.method.ScrollingMovementMethod
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import dev.mpf.host.NativeBridge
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
import kotlin.concurrent.thread

/**
 * @mpf/dev-client runtime (package-provided, NOT part of the core host).
 *
 * This activity exists only in dev-client builds (the CLI copies this
 * package's sources in and MainActivity delegates here when the
 * dev-client.flag asset is present). It shows the connection home screen,
 * talks to `mpf dev` over a newline-delimited JSON socket protocol,
 * writes pushed Lua bundles to filesDir/bundle, and re-runs the entry
 * chunk on every reload — keeping the last good result visible on error.
 *
 * Protocol v1 (one JSON object per line):
 *   client -> server: {"type":"hello","project":"...","protocol":1,"clientVersion":"..."}
 *   server -> client: {"type":"welcome","bundleId":N,"entry":"main.lua","files":{"main.lua":"..."}}
 *   server -> client: {"type":"reload","bundleId":N,"entry":"main.lua","files":{...},"deleted":[...]}
 *   client -> server: {"type":"applied","bundleId":N,"ok":true,"error":null}
 */
class DevClientActivity : Activity() {

    private lateinit var statusView: TextView
    private lateinit var resultView: TextView
    private lateinit var logView: TextView
    private lateinit var hostInput: EditText
    private lateinit var portInput: EditText
    private lateinit var connectButton: Button

    @Volatile private var socket: Socket? = null
    @Volatile private var writer: PrintWriter? = null
    private var lastGoodText: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
        log("dev-client ready. defaults suit `adb reverse` (emulator/USB).")
        log("for a physical device on Wi-Fi, enter the server's LAN IP printed by `mpf dev`.")
    }

    private fun buildUi() {
        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        val pad = 32
        root.setPadding(pad, pad, pad, pad)

        val title = TextView(this)
        title.text = "MPF Dev Client"
        title.textSize = 24f
        root.addView(title)

        statusView = TextView(this)
        statusView.text = "disconnected"
        root.addView(statusView)

        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        hostInput = EditText(this)
        hostInput.setText("127.0.0.1")
        hostInput.hint = "host"
        portInput = EditText(this)
        portInput.setText("8765")
        portInput.hint = "port"
        row.addView(hostInput, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(portInput, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.4f))
        root.addView(row)

        connectButton = Button(this)
        connectButton.text = "Connect"
        connectButton.setOnClickListener {
            if (socket != null) disconnect() else connect(
                hostInput.text.toString().trim().ifEmpty { "127.0.0.1" },
                portInput.text.toString().trim().toIntOrNull() ?: 8765,
            )
        }
        root.addView(connectButton)

        resultView = TextView(this)
        resultView.textSize = 18f
        resultView.setPadding(0, pad, 0, pad)
        root.addView(resultView)

        val scroll = ScrollView(this)
        logView = TextView(this)
        logView.textSize = 12f
        logView.movementMethod = ScrollingMovementMethod()
        scroll.addView(logView)
        root.addView(scroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f,
        ))

        setContentView(root)
    }

    private fun connect(host: String, port: Int) {
        setStatus("connecting to $host:$port ...")
        connectButton.isEnabled = false
        thread(name = "mpf-dev-socket") {
            try {
                val s = Socket()
                // 5s timeout: an unreachable Wi-Fi host must fail fast with a
                // useful message instead of hanging.
                s.connect(InetSocketAddress(host, port), 5000)
                socket = s
                val w = PrintWriter(s.getOutputStream(), true)
                writer = w
                val hello = JSONObject()
                    .put("type", "hello")
                    .put("protocol", 1)
                    .put("clientVersion", "0.3.0")
                    .put("project", applicationInfo.loadLabel(packageManager).toString())
                w.println(hello.toString())
                runOnUiThread {
                    setStatus("connected to $host:$port")
                    connectButton.text = "Disconnect"
                    connectButton.isEnabled = true
                    log("connected")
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
                        "timed out reaching $host:$port — phone and PC must be on the same Wi-Fi, " +
                            "router AP/guest isolation off, and inbound TCP $port allowed in the PC firewall"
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
        try { socket?.close() } catch (_: Exception) {}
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
        val files = msg.optJSONObject("files") ?: JSONObject()
        val deleted = msg.optJSONArray("deleted")

        val bundleDir = File(filesDir, "bundle")
        bundleDir.mkdirs()

        // apply deletions, then write files (simple path safety: .lua only, no "..")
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
                // keep last good UI, just report
                sendApplied(bundleId, false, result)
                setStatus("error in bundle #$bundleId (showing last good)")
                log(result)
                log("fix the Lua and save — reload is automatic")
            } else {
                lastGoodText = result
                resultView.text = result
                sendApplied(bundleId, true, null)
                setStatus("bundle #$bundleId applied")
                log("applied bundle #$bundleId")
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
        } catch (_: Exception) {}
    }

    private fun setStatus(s: String) {
        statusView.text = s
    }

    private fun log(s: String) {
        val current = logView.text.toString()
        val lines = current.lines().takeLast(80)
        logView.text = (lines + s).joinToString("\n")
    }
}
