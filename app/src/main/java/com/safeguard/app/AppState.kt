package com.safeguard.app

/** Live status shared between the background service and the screens. */
object AppState {
    enum class Mode { IDLE, COUNTDOWN, TRACKING }

    @Volatile var serviceRunning = false
    @Volatile var picoConnected = false
    @Volatile var picoStatus = "Not started"
    @Volatile var mode = Mode.IDLE
    @Volatile var countdownEndsAt = 0L
    @Volatile var nextUpdateAt = 0L
    @Volatile var trackingEndsAt = 0L
    @Volatile var lastLocationSentAt = 0L
    @Volatile var updatesSent = 0
    @Volatile var lastError = ""
    @Volatile var lastEvent = ""

    fun reset() {
        serviceRunning = false
        picoConnected = false
        picoStatus = "Not started"
        mode = Mode.IDLE
        countdownEndsAt = 0L
        nextUpdateAt = 0L
        trackingEndsAt = 0L
    }
}
