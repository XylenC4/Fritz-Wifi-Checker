package de.testbench.wlan

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.IBinder
import android.os.PowerManager

/** Foreground service: owns the measurement and the local web server, so runs continue with the screen off. */
class BenchService : Service() {
    private lateinit var bench: Bench
    private lateinit var web: WebServer
    private var wake: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(CH, "Measurement", NotificationManager.IMPORTANCE_LOW))
        startForeground(1, note(false), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        bench = Bench(this)
        bench.onStateChange = { running -> locks(running); getSystemService(NotificationManager::class.java).notify(1, note(running)) }
        web = WebServer(this, bench)
        runCatching { web.start() }
        Thread { runCatching { Root.ensureCountry() } }.start()      // Wi-Fi country for channels 12–13
        running = true
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_QUIT) {
            bench.stop()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        bench.stop(); web.stop(); locks(false); running = false
        super.onDestroy()
    }

    private fun locks(on: Boolean) {
        if (on) {
            if (wake == null) wake = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "wlantestbench:run").apply { acquire(24 * 3600_000L) }
            if (wifiLock == null) wifiLock = getSystemService(WifiManager::class.java)
                .createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "wlantestbench").apply { acquire() }
        } else {
            wake?.let { if (it.isHeld) it.release() }; wake = null
            wifiLock?.let { if (it.isHeld) it.release() }; wifiLock = null
        }
    }

    private fun note(runningNow: Boolean): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val quit = PendingIntent.getService(this, 1, Intent(this, BenchService::class.java).setAction(ACTION_QUIT), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CH)
            .setSmallIcon(R.drawable.ic_fg)
            .setContentTitle(if (runningNow) "Measurement running" else "WLAN Test Bench ready")
            .setContentText(if (runningNow) "Tap to open. Stop it in the app." else "Server on 127.0.0.1:${WebServer.PORT}")
            .setContentIntent(open).setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Quit", quit).build())
            .build()
    }

    companion object {
        const val CH = "bench"
        const val ACTION_QUIT = "de.testbench.wlan.QUIT"
        @Volatile var running = false
    }
}
