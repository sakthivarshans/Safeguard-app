package com.safeguard.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * The heart of the app. It runs as a foreground service so it keeps working with the screen off:
 *  - keeps the Bluetooth link to the Pico alive,
 *  - on an SOS event: 10 second cancel countdown, then SOS message + location every N minutes,
 *  - on STOP: sends "Tracking stopped".
 */
class SafeGuardService : Service() {

    companion object {
        const val ACTION_START = "com.safeguard.app.START"
        const val ACTION_STOP_ALL = "com.safeguard.app.STOP_ALL"
        const val ACTION_STOP = "com.safeguard.app.STOP"
        const val ACTION_TEST_SOS = "com.safeguard.app.TEST_SOS"
        const val ACTION_RELOAD = "com.safeguard.app.RELOAD"

        private const val CH_STATUS = "safeguard_status"
        private const val CH_ALERT = "safeguard_alert"
        private const val NOTIF_ID = 1001
        private const val COUNTDOWN_SEC = 10
    }

    private lateinit var prefs: Prefs
    private lateinit var ble: BleLink
    private lateinit var loc: LocationHelper
    private lateinit var wakeLock: PowerManager.WakeLock
    private val handler = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor()
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
    private val endFmt = SimpleDateFormat("HH:mm", Locale.getDefault())

    private var started = false
    private var fetching = false
    private var lastSosSeq = -1

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        prefs = Prefs(this)
        createChannels()
        loc = LocationHelper(this)
        ble = BleLink(
            this, prefs,
            onEvent = { type, seq -> onPicoEvent(type, seq) },
            onStatus = { connected, text ->
                AppState.picoConnected = connected
                AppState.picoStatus = text
                refreshNotification()
            },
            onWarning = { text -> AppState.lastError = text }
        )
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SafeGuard::tracking")
        wakeLock.setReferenceCounted(false)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        if (action == null || action == ACTION_START) {
            ensureStarted()
            return START_STICKY
        }
        if (!started) {
            stopSelf()
            return START_NOT_STICKY
        }
        when (action) {
            ACTION_STOP_ALL -> {
                shutdownAll()
                return START_NOT_STICKY
            }
            ACTION_STOP -> onStopPressed()
            ACTION_TEST_SOS -> onPicoEvent(Protocol.EV_SOS, -1)
            ACTION_RELOAD -> ble.restart()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        try {
            ble.stop()
        } catch (e: Exception) {
            // ignore
        }
        if (wakeLock.isHeld) wakeLock.release()
        executor.shutdown() // lets a queued "Tracking stopped" message finish
        AppState.reset()
        super.onDestroy()
    }

    // ---------------------------------------------------------------- start / stop

    private fun ensureStarted() {
        if (started) return
        try {
            val both = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or
                ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
            try {
                startForeground(NOTIF_ID, buildNotification(), both)
            } catch (e: SecurityException) {
                // location permission missing: keep at least the Bluetooth link alive
                startForeground(NOTIF_ID, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
                AppState.lastError = "Location permission missing: tracking will not work"
            }
        } catch (e: Exception) {
            AppState.lastError = "Could not start the background service: " + (e.message ?: "unknown")
            stopSelf()
            return
        }
        started = true
        AppState.serviceRunning = true
        ble.start()
    }

    private fun shutdownAll() {
        when (AppState.mode) {
            AppState.Mode.TRACKING -> stopTracking("protection switched off")
            AppState.Mode.COUNTDOWN -> cancelCountdown()
            else -> {}
        }
        ble.stop()
        handler.removeCallbacksAndMessages(null)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    // ---------------------------------------------------------------- events from the Pico

    private fun onPicoEvent(type: Int, seq: Int) {
        AppState.lastEvent = "Pico event " + type + " at " + timeFmt.format(Date())
        when (type) {
            Protocol.EV_SOS -> {
                when (AppState.mode) {
                    AppState.Mode.IDLE -> startCountdown(seq)
                    AppState.Mode.TRACKING -> requestUpdate() // pressed again: send a fresh location now
                    else -> {}
                }
            }
            Protocol.EV_STOP -> {
                if (AppState.mode != AppState.Mode.IDLE) onStopPressed()
            }
        }
    }

    private fun startCountdown(seq: Int) {
        if (!prefs.isTelegramConfigured()) {
            AppState.lastError = "SOS received, but the Telegram bot token / chat ID are not set (open Settings)"
            refreshNotification()
            return
        }
        lastSosSeq = seq
        AppState.lastError = ""
        AppState.mode = AppState.Mode.COUNTDOWN
        AppState.countdownEndsAt = System.currentTimeMillis() + COUNTDOWN_SEC * 1000L
        acquireWake(3 * 60_000L)
        handler.post(countdownTick)
    }

    private val countdownTick = object : Runnable {
        override fun run() {
            if (AppState.mode != AppState.Mode.COUNTDOWN) return
            if (System.currentTimeMillis() >= AppState.countdownEndsAt) {
                beginTracking()
                return
            }
            refreshNotification()
            handler.postDelayed(this, 1000L)
        }
    }

    private fun cancelCountdown() {
        handler.removeCallbacks(countdownTick)
        AppState.mode = AppState.Mode.IDLE
        AppState.lastEvent = "SOS cancelled, no location was sent"
        releaseWake()
        if (lastSosSeq >= 0) ble.sendCancel(lastSosSeq)
        lastSosSeq = -1
        refreshNotification()
    }

    private fun onStopPressed() {
        when (AppState.mode) {
            AppState.Mode.COUNTDOWN -> cancelCountdown()
            AppState.Mode.TRACKING -> stopTracking("stopped by the user")
            else -> {}
        }
    }

    // ---------------------------------------------------------------- tracking

    private fun beginTracking() {
        val token = prefs.botToken
        val chat = prefs.chatId
        val intervalMin = prefs.intervalMin
        val durationMin = prefs.durationMin
        val now = System.currentTimeMillis()

        AppState.mode = AppState.Mode.TRACKING
        AppState.trackingEndsAt = now + durationMin * 60_000L
        AppState.updatesSent = 0
        AppState.nextUpdateAt = now
        acquireWake(durationMin * 60_000L + 5 * 60_000L)
        refreshNotification()

        val text = "\uD83D\uDEA8 SOS! The emergency button was pressed at " + timeFmt.format(Date(now)) + ".\n" +
            "The device sends its photo and audio before this message.\n" +
            "Live location every " + intervalMin + " min for up to " + durationMin + " min.\n" +
            "(Sent by the SafeGuard app)"
        executor.execute { retry(8, 10_000L) { Telegram.sendMessage(token, chat, text) } }
        handler.post(tick)
    }

    private val tick = object : Runnable {
        override fun run() {
            if (AppState.mode != AppState.Mode.TRACKING) return
            val now = System.currentTimeMillis()
            if (now >= AppState.trackingEndsAt) {
                stopTracking("time limit reached")
                return
            }
            val interval = prefs.intervalMin * 60_000L
            val delay = minOf(interval, AppState.trackingEndsAt - now + 200L)
            AppState.nextUpdateAt = now + delay
            handler.postDelayed(this, delay)
            requestUpdate()
        }
    }

    private fun requestUpdate() {
        if (fetching) return
        fetching = true
        val token = prefs.botToken
        val chat = prefs.chatId
        loc.getFix { fix, err ->
            fetching = false
            if (AppState.mode != AppState.Mode.TRACKING) return@getFix
            executor.execute { sendUpdate(token, chat, fix, err) }
        }
    }

    /** Runs on the network thread. */
    private fun sendUpdate(token: String, chat: String, fix: LocationHelper.Fix?, err: String) {
        if (fix == null) {
            AppState.lastError = err
            retry(2, 5_000L) { Telegram.sendMessage(token, chat, "\u26A0\uFE0F No location fix right now: $err") }
            AppState.lastError = err // retry() clears the error when the message is sent, so set it again
            return
        }
        val sent = retry(3, 10_000L) {
            Telegram.sendLocation(token, chat, fix.lat, fix.lon, fix.accuracy)
        }
        if (!sent) return
        AppState.lastLocationSentAt = System.currentTimeMillis()
        AppState.updatesSent = AppState.updatesSent + 1

        val lat = String.format(Locale.US, "%.6f", fix.lat)
        val lon = String.format(Locale.US, "%.6f", fix.lon)
        val acc = if (fix.accuracy > 0) " \u00B1" + fix.accuracy.toInt() + " m" else ""
        val old = if (fix.ageMs > 120_000L) "\n\u26A0\uFE0F Old position, " + (fix.ageMs / 60_000L) + " min old" else ""
        val msg = "\uD83D\uDCCD Update #" + AppState.updatesSent + " at " + timeFmt.format(Date()) +
            "\n" + fix.source + acc + old +
            "\nhttps://maps.google.com/?q=" + lat + "," + lon
        retry(2, 5_000L) { Telegram.sendMessage(token, chat, msg) }
    }

    private fun stopTracking(reason: String) {
        val wasTracking = AppState.mode == AppState.Mode.TRACKING
        handler.removeCallbacks(tick)
        handler.removeCallbacks(countdownTick)
        AppState.mode = AppState.Mode.IDLE
        AppState.lastEvent = "Tracking stopped ($reason)"
        releaseWake()
        if (lastSosSeq >= 0) ble.sendCancel(lastSosSeq)
        lastSosSeq = -1
        if (wasTracking) {
            val token = prefs.botToken
            val chat = prefs.chatId
            executor.execute {
                retry(4, 5_000L) { Telegram.sendMessage(token, chat, "\u2705 Tracking stopped ($reason).") }
            }
        }
        refreshNotification()
    }

    /** Tries an operation several times. Stops early when the error cannot be fixed by waiting. */
    private fun retry(attempts: Int, gapMs: Long, op: () -> Telegram.Result): Boolean {
        var last = ""
        for (i in 1..attempts) {
            val r = op()
            if (r.ok) {
                AppState.lastError = ""
                return true
            }
            last = r.error
            AppState.lastError = r.error
            if (r.permanent) break
            try {
                Thread.sleep(gapMs)
            } catch (e: InterruptedException) {
                break
            }
        }
        AppState.lastError = last
        return false
    }

    // ---------------------------------------------------------------- wake lock

    private fun acquireWake(ms: Long) {
        wakeLock.acquire(ms)
    }

    private fun releaseWake() {
        if (wakeLock.isHeld) wakeLock.release()
    }

    // ---------------------------------------------------------------- notification

    private fun createChannels() {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(CH_STATUS, "SafeGuard status", NotificationManager.IMPORTANCE_LOW)
        )
        nm.createNotificationChannel(
            NotificationChannel(CH_ALERT, "SafeGuard SOS alert", NotificationManager.IMPORTANCE_HIGH)
        )
    }

    private fun refreshNotification() {
        if (!started) return
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_ID, buildNotification())
    }

    private fun buildNotification(): Notification {
        val mode = AppState.mode
        val title: String
        val text: String
        val channel: String
        when (mode) {
            AppState.Mode.COUNTDOWN -> {
                val secs = (AppState.countdownEndsAt - System.currentTimeMillis() + 999L) / 1000L
                title = "\uD83D\uDEA8 SOS in " + maxOf(secs, 0L) + " s"
                text = "Tap CANCEL if this was an accident"
                channel = CH_ALERT
            }
            AppState.Mode.TRACKING -> {
                title = "\uD83D\uDEA8 SOS tracking is active"
                text = "Updates sent: " + AppState.updatesSent + "  \u2022  ends " +
                    endFmt.format(Date(AppState.trackingEndsAt))
                channel = CH_STATUS
            }
            else -> {
                title = "SafeGuard protection is ON"
                text = if (AppState.picoConnected) "Pico connected, waiting for the button"
                else "Pico: " + AppState.picoStatus
                channel = CH_STATUS
            }
        }
        val openPi = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val b = Notification.Builder(this, channel)
            .setContentTitle(title)
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setContentIntent(openPi)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        if (mode != AppState.Mode.IDLE) {
            val stopPi = PendingIntent.getService(
                this, 1, Intent(this, SafeGuardService::class.java).setAction(ACTION_STOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            val label = if (mode == AppState.Mode.COUNTDOWN) "CANCEL SOS" else "STOP TRACKING"
            b.addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(this, android.R.drawable.ic_delete), label, stopPi
                ).build()
            )
        }
        return b.build()
    }
}
