package dev.mpf.host

import android.app.Activity
import android.os.Bundle
import android.widget.TextView

/**
 * Step 1 host activity.
 *
 * Loads the Lua entry chunk bundled in assets (copied there by the mpf CLI
 * from the user's project), executes it in the embedded LuaJIT runtime via
 * JNI, and shows the chunk's returned string.
 *
 * This is deliberately dumb: it proves CLI -> Gradle -> APK -> LuaJIT -> screen.
 * The real UI layer (Yoga layout + native-view reconciler) replaces this
 * TextView in Step 2.
 */
class MainActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Dev-client builds (the @mpf/dev-client package writes this asset
        // flag) delegate to the package's activity instead of running the
        // embedded bundle directly.
        val devClient = try {
            assets.list("")?.contains("dev-client.flag") == true
        } catch (_: Exception) {
            false
        }
        if (devClient) {
            try {
                // Resolved reflectively: the dev-client package is optional.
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

        val entry = "main.lua"
        val source = try {
            assets.open(entry).bufferedReader().use { it.readText() }
        } catch (e: Exception) {
            "MPF: could not read assets/$entry (${e.message})"
        }

        val text = if (source.startsWith("MPF:")) {
            source
        } else {
            NativeBridge.runLua(source)
        }

        val view = TextView(this)
        view.text = text
        view.textSize = 20f
        view.setPadding(48, 96, 48, 48)
        setContentView(view)
    }
}

object NativeBridge {
    init {
        System.loadLibrary("mpf_runtime")
    }

    /** Runs a Lua chunk; returns the string it returns, or an error message. */
    external fun runLua(source: String): String

    /** Runs a Lua file; sibling .lua files resolve via require(). */
    external fun runLuaFile(path: String): String
}
