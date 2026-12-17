package dev.zhcode.app.guard

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import dev.zhcode.app.lane.LaneClient
import dev.zhcode.app.engine.DeviceIdentity
import dev.zhcode.app.engine.EngineClient
import dev.zhcode.app.engine.EngineHealth
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Foreground watchdog that keeps the Termux lane and engine observable and
 * drives the guard tick. The policy itself lives in Wall/WallParser (and
 * guard/zh_guard.py as the executable spec).
 */
class GuardService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var lastLaneUp: Boolean? = null

    override fun onCreate() {
        super.onCreate()
        mutableRunning.value = true
        createChannel()
        startForeground(NOTIFICATION_ID, buildNotification("Starting guard…"))
        scope.launch {
            while (isActive) {
                val lane = LaneClient.laneStatus()
                val engine = EngineClient.health(DeviceIdentity.token(this@GuardService))
                val up = lane?.ok == true && engine == EngineHealth.READY
                if (up != lastLaneUp) {
                    lastLaneUp = up
                    updateNotification(
                        if (up) "Engine connected · lane ${lane?.mode}"
                        else "${engine.label} · lane ${if (lane?.ok == true) "connected" else "unavailable"}"
                    )
                }
                delay(TICK_MS)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        mutableRunning.value = false
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(CHANNEL_ID, "Guard", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun buildNotification(text: String): Notification {
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_upload_done)
            .setContentTitle("ZH Code")
            .setContentText(text)
            .setOngoing(true)
        return builder.build()
    }

    private fun updateNotification(text: String) {
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification(text))
    }

    companion object {
        const val ACTION_STOP = "dev.zhcode.app.action.STOP_GUARD"
        private val mutableRunning = MutableStateFlow(false)
        val running = mutableRunning.asStateFlow()
        private const val CHANNEL_ID = "zh_guard"
        private const val NOTIFICATION_ID = 1
        private const val TICK_MS = 3_000L

        fun start(context: Context) {
            val intent = Intent(context, GuardService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, GuardService::class.java)
            context.stopService(intent)
        }
    }
}
