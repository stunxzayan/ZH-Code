package dev.zhcode.app.vpn

import android.content.Context

/** Process-wide WARP manager so UI and guard share one mutex and store. */
object WarpProvider {
    @Volatile private var shared: WarpManager? = null

    fun get(context: Context): WarpManager = shared ?: synchronized(this) {
        shared ?: WarpManager(WarpStore(context.applicationContext)).also { shared = it }
    }
}
