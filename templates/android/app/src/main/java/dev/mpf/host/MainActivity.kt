package dev.mpf.host

import android.app.Activity
import android.os.Build
import android.os.Bundle
import android.view.WindowInsets
import java.io.File

/**
 * MPF host activity.
 *
 * Release mode (no dev-client package): extracts the bundled app
 * (Lua sources + mpf runtime, staged into assets by the CLI) to
 * filesDir/app, creates the UiHost, and runs main.lua in the persistent
 * LuaJIT state. Apps render with mpf.ui (ui.render); a legacy entry
 * chunk that just returns a string still works (shown as plain text).
 *
 * Dev-client builds delegate to the package's activity instead (the
 * @mpf/dev-client package writes assets/dev-client.flag).
 */
class MainActivity : Activity() {

    private lateinit var uiHost: UiHost

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Dev-client builds delegate to the @mpf/dev-client package.
        val devClient = try {
            assets.list("")?.contains("dev-client.flag") == true
        } catch (_: Exception) {
            false
        }
        if (devClient) {
            try {
                // Resolved reflectively: the package is optional.
                val cls = Class.forName("dev.mpf.devclient.DevClientActivity")
                @Suppress("UNCHECKED_CAST")
                val activityClass = cls as Class<out Activity>
                startActivity(android.content.Intent(this, activityClass))
                finish()
                return
            } catch (_: Exception) {
                // fall through to the embedded app
            }
        }

        uiHost = UiHost(this)
        setContentView(uiHost)
        applySafeInsets(uiHost)
        NativeBridge.initHost(uiHost)

        val entryFile = extractAssetsToFiles()
        val result = if (entryFile != null) {
            NativeBridge.runLuaFile(entryFile.absolutePath)
        } else {
            "MPF: could not extract bundled app from assets"
        }

        if (result.startsWith("MPF:")) {
            uiHost.showFallbackText(result)
        } else if (result.isNotEmpty() && !uiHost.hasContent()) {
            uiHost.showFallbackText(result)
        }
    }

    /** Pad inside system bars so app content respects the safe area. */
    private fun applySafeInsets(view: android.view.View) {
        if (Build.VERSION.SDK_INT >= 30) {
            view.setOnApplyWindowInsetsListener { v, insets ->
                val sys = insets.getInsets(WindowInsets.Type.systemBars())
                v.setPadding(sys.left, sys.top, sys.right, sys.bottom)
                insets
            }
            view.requestApplyInsets()
        }
    }

    /** Copy assets/ recursively into filesDir/app; returns entry file. */
    private fun extractAssetsToFiles(entry: String = "main.lua"): File? {
        val destRoot = File(filesDir, "app")
        copyAssets("", destRoot)
        val entryFile = File(destRoot, entry)
        return if (entryFile.isFile) entryFile else null
    }

    private fun copyAssets(path: String, destDir: File) {
        destDir.mkdirs()
        val children = try {
            assets.list(path)
        } catch (_: Exception) {
            null
        }
        if (children == null || children.isEmpty()) {
            if (path.isEmpty()) return
            val dest = File(destDir, path.substringAfterLast('/'))
            try {
                assets.open(path).use { input ->
                    dest.outputStream().use { input.copyTo(it) }
                }
            } catch (_: Exception) {
            }
            return
        }
        for (child in children) {
            val childPath = if (path.isEmpty()) child else "$path/$child"
            val subDir = File(destDir, child)
            val subChildren = try {
                assets.list(childPath)
            } catch (_: Exception) {
                null
            }
            if (subChildren != null && subChildren.isNotEmpty()) {
                copyAssets(childPath, subDir)
            } else {
                try {
                    assets.open(childPath).use { input ->
                        subDir.parentFile?.mkdirs()
                        subDir.outputStream().use { input.copyTo(it) }
                    }
                } catch (_: Exception) {
                }
            }
        }
    }
}

object NativeBridge {
    init {
        System.loadLibrary("mpf_runtime")
    }

    /** Runs a Lua chunk in the persistent LuaJIT state. */
    external fun runLua(source: String): String

    /** Runs a Lua file; sibling .lua files resolve via require(). */
    external fun runLuaFile(path: String): String

    /** Registers the Kotlin UiHost that the Lua MPF_HOST bridge calls into. */
    external fun initHost(host: UiHost)

    /** Kotlin -> Lua event delivery (called on the UI thread). */
    external fun nativeEvent(viewId: Int, event: String, payload: String)

    /** Choreographer tick -> Lua __mpf_frame_tick(nowMs). */
    external fun nativeFrame(nowMs: Double)
}
