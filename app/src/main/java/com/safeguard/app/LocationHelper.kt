package com.safeguard.app

import android.annotation.SuppressLint
import android.content.Context
import android.location.Location
import android.location.LocationManager
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Gets one position fix.
 * GPS and network location are asked AT THE SAME TIME:
 *  - a GPS fix is used as soon as it arrives,
 *  - a network fix is used if GPS has not answered within 12 seconds,
 *  - if both fail, the last known position is used (and marked as old).
 * The callback is always called on the main thread.
 */
class LocationHelper(ctx: Context) {

    class Fix(
        val lat: Double,
        val lon: Double,
        val accuracy: Float,
        val ageMs: Long,
        val source: String
    )

    private val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as LocationManager
    private val handler = Handler(Looper.getMainLooper())
    private val executor: Executor = ctx.mainExecutor

    @SuppressLint("MissingPermission")
    fun getFix(callback: (Fix?, String) -> Unit) {
        val providers = ArrayList<String>()
        try {
            if (lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) providers.add(LocationManager.GPS_PROVIDER)
            if (lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) providers.add(LocationManager.NETWORK_PROVIDER)
        } catch (e: Exception) {
            // leave the list as it is
        }
        if (providers.isEmpty()) {
            val old = lastKnown()
            callback(old, if (old == null) "Location is switched off on the phone" else "")
            return
        }

        var finished = false
        var open = providers.size
        var gps: Fix? = null
        var net: Fix? = null
        var denied = false
        val signals = ArrayList<CancellationSignal>()
        val timers = ArrayList<Runnable>()

        fun finish() {
            if (finished) return
            finished = true
            for (t in timers) handler.removeCallbacks(t)
            for (s in signals) {
                try {
                    s.cancel()
                } catch (e: Exception) {
                    // ignore
                }
            }
            val best = gps ?: net
            if (best != null) {
                callback(best, "")
                return
            }
            val old = lastKnown()
            val why = if (denied) "Location permission is missing" else "No location fix (try near a window or outdoors)"
            callback(old, if (old == null) why else "")
        }

        val grace = Runnable { if (net != null) finish() }

        fun onResult(provider: String, loc: Location?) {
            if (finished) return
            open--
            if (loc != null) {
                val isGps = provider == LocationManager.GPS_PROVIDER
                val fix = Fix(
                    loc.latitude,
                    loc.longitude,
                    if (loc.hasAccuracy()) loc.accuracy else -1f,
                    System.currentTimeMillis() - loc.time,
                    if (isGps) "GPS" else "network"
                )
                if (isGps) {
                    gps = fix
                    finish()
                    return
                }
                net = fix
                if (open > 0) {
                    // GPS is still working: give it 12 seconds, then use the network fix
                    timers.add(grace)
                    handler.postDelayed(grace, 12_000L)
                }
            }
            if (open <= 0) finish()
        }

        fun request(provider: String, timeoutMs: Long) {
            val done = AtomicBoolean(false)
            val signal = CancellationSignal()
            signals.add(signal)
            val timer = Runnable {
                if (done.compareAndSet(false, true)) {
                    signal.cancel()
                    onResult(provider, null)
                }
            }
            timers.add(timer)
            handler.postDelayed(timer, timeoutMs)
            try {
                lm.getCurrentLocation(provider, signal, executor) { loc: Location? ->
                    if (done.compareAndSet(false, true)) {
                        handler.removeCallbacks(timer)
                        onResult(provider, loc)
                    }
                }
            } catch (e: SecurityException) {
                if (done.compareAndSet(false, true)) {
                    handler.removeCallbacks(timer)
                    denied = true
                    onResult(provider, null)
                }
            }
        }

        for (p in providers) {
            request(p, if (p == LocationManager.GPS_PROVIDER) 40_000L else 20_000L)
        }
    }

    @SuppressLint("MissingPermission")
    private fun lastKnown(): Fix? {
        var best: Location? = null
        for (p in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER)) {
            try {
                val l = lm.getLastKnownLocation(p)
                if (l != null && (best == null || l.time > best.time)) best = l
            } catch (e: Exception) {
                // ignore this provider
            }
        }
        val b = best ?: return null
        return Fix(
            b.latitude,
            b.longitude,
            if (b.hasAccuracy()) b.accuracy else -1f,
            System.currentTimeMillis() - b.time,
            "last known"
        )
    }
}
