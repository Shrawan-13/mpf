package dev.mpf.host

import android.app.Activity
import android.os.Build
import android.os.Bundle
import android.view.WindowInsets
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
        val d = resources.displayMetrics.density
        val baseL = (24 * d).toInt()
        val baseT = (24 * d).toInt()
        val baseR = (24 * d).toInt()
        val baseB = (24 * d).toInt()
        view.setPadding(baseL, baseT, baseR, baseB)
        // Safe area: pad inside the system bars (edge-to-edge on API 30+ /
        // targetSdk 35). Falls back to base padding on older APIs.
        if (Build.VERSION.SDK_INT >= 30) {
            view.setOnApplyWindowInsetsListener { v, insets ->
                val sys = insets.getInsets(WindowInsets.Type.systemBars())
                v.setPadding(baseL + sys.left, baseT + sys.top, baseR + sys.right, baseB + sys.bottom)
                insets
            }
            view.requestApplyInsets()
        }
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
