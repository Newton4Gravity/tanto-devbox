package app.tanto.spike

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import java.io.File
import kotlin.concurrent.thread

// Slice 0 phantom-killer probe: representative sleep children under a
// specialUse FGS, heartbeat log every 30 s. Throwaway; Slice 2
// supervisor replaces this production-grade.
class ProbeService : Service() {
    @Volatile private var running = false
    private val children = mutableListOf<Process>()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) { stopProbe(); return START_NOT_STICKY }
        if (!running) startProbe(intent?.getIntExtra(EXTRA_COUNT, 20) ?: 20)
        return START_STICKY
    }

    private fun startProbe(count: Int) {
        running = true
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "Tanto probe", NotificationManager.IMPORTANCE_LOW)
        )
        val notif: Notification = Notification.Builder(this, CHANNEL)
            .setContentTitle("Tanto Slice 0 probe")
            .setContentText("phantom children: $count")
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .build()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(1, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(1, notif)
        }
        val log = File(filesDir, "probe-heartbeat.log")
        log.appendText("start count=$count ${Probe.deviceLine()} ${Probe.batteryLine(this)}\n")
        repeat(count) {
            try {
                children += ProcessBuilder("/system/bin/sleep", "7200")
                    .redirectErrorStream(true).start()
            } catch (e: Exception) {
                log.appendText("spawn-fail ${e.javaClass.simpleName}: ${e.message}\n")
            }
        }
        thread(name = "probe-heartbeat") {
            while (running) {
                val alive = children.count { it.isAlive }
                log.appendText(
                    "heartbeat at=${System.currentTimeMillis()} alive=$alive/${children.size} " +
                        "${Probe.batteryLine(this)}\n"
                )
                Thread.sleep(30_000)
            }
        }
    }

    private fun stopProbe() {
        running = false
        children.forEach { it.destroy() }
        File(filesDir, "probe-heartbeat.log")
            .appendText("stop ${Probe.batteryLine(this)}\n")
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    companion object {
        const val ACTION_STOP = "app.tanto.spike.PROBE_STOP"
        const val EXTRA_COUNT = "count"
        private const val CHANNEL = "probe"
    }
}
