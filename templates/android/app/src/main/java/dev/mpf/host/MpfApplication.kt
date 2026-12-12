package dev.mpf.host

import android.app.Application
import android.util.Log
import com.facebook.soloader.SoLoader

/**
 * Host Application. Initializes Soloader before Yoga (libyoga.so) is
 * ever touched — YogaNative's static init calls SoLoader.loadLibrary
 * and fails hard ("SoLoader.init() not yet called") otherwise.
 */
class MpfApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        try {
            SoLoader.init(this, 0)
        } catch (t: Throwable) {
            Log.e("MPF", "SoLoader.init failed", t)
        }
    }
}
