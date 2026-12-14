package com.safeguard.app

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : Activity() {

    private val REQ_MAIN = 100
    private val REQ_BG = 101

    private lateinit var prefs: Prefs
    private lateinit var tvPico: TextView
    private lateinit var tvService: TextView
    private lateinit var tvMode: TextView
    private lateinit var tvLast: TextView
    private lateinit var tvError: TextView
    private lateinit var tvDiag: TextView
    @Volatile private var testLocResult = ""
    private lateinit var btnProtection: Button

    private val ui = Handler(Looper.getMainLooper())
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
    private var askedBackground = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        prefs = Prefs(this)

        tvPico = findViewById(R.id.tvPico)
        tvService = findViewById(R.id.tvService)
        tvMode = findViewById(R.id.tvMode)
        tvLast = findViewById(R.id.tvLast)
        tvError = findViewById(R.id.tvError)
        tvDiag = findViewById(R.id.tvDiag)
        btnProtection = findViewById(R.id.btnProtection)

        findViewById<Button>(R.id.btnStop).setOnClickListener {
            sendToService(SafeGuardService.ACTION_STOP)
        }
        btnProtection.setOnClickListener {
            if (AppState.serviceRunning) sendToService(SafeGuardService.ACTION_STOP_ALL) else startProtection()
        }
        findViewById<Button>(R.id.btnSettings).setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        findViewById<Button>(R.id.btnBattery).setOnClickListener { showBatteryHelp() }
        findViewById<Button>(R.id.btnTestLoc).setOnClickListener { testLocation() }
        findViewById<Button>(R.id.btnTest).setOnClickListener {
            if (!AppState.serviceRunning) {
                Toast.makeText(this, "Press START PROTECTION first", Toast.LENGTH_LONG).show()
            } else {
                sendToService(SafeGuardService.ACTION_TEST_SOS)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        ui.post(uiTick)
    }

    override fun onPause() {
        ui.removeCallbacks(uiTick)
        super.onPause()
    }

    private val uiTick = object : Runnable {
        override fun run() {
            render()
            ui.postDelayed(this, 1000L)
        }
    }

    // ------------------------------------------------------------ screen

    private fun render() {
        val now = System.currentTimeMillis()

        tvPico.text = when {
            !AppState.serviceRunning -> "Pico: protection is not running"
            AppState.picoConnected -> "Pico: CONNECTED \u2705"
            else -> "Pico: NOT connected \u274C  (" + AppState.picoStatus + ")"
        }
        tvService.text = if (AppState.serviceRunning) "Background protection: ON" else "Background protection: OFF"
        btnProtection.text = if (AppState.serviceRunning) "TURN PROTECTION OFF" else "START PROTECTION"

        tvMode.text = when (AppState.mode) {
            AppState.Mode.COUNTDOWN -> {
                val s = maxOf((AppState.countdownEndsAt - now + 999L) / 1000L, 0L)
                "\u26A0\uFE0F SOS in $s s. Press STOP to cancel"
            }
            AppState.Mode.TRACKING -> {
                val s = maxOf((AppState.nextUpdateAt - now) / 1000L, 0L)
                "\uD83D\uDEA8 TRACKING. Next update in " + (s / 60) + ":" + String.format(Locale.US, "%02d", s % 60) +
                    ", ends " + SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(AppState.trackingEndsAt))
            }
            else -> "Ready. Waiting for the Pico button"
        }

        tvLast.text = if (AppState.lastLocationSentAt == 0L) {
            "Last location sent: never"
        } else {
            "Last location sent: " + timeFmt.format(Date(AppState.lastLocationSentAt)) +
                " (updates sent: " + AppState.updatesSent + ")"
        }

        tvError.text = if (AppState.lastError.isBlank()) "Errors: none" else "Error: " + AppState.lastError
        tvDiag.text = diagnostics() + (if (testLocResult.isBlank()) "" else "\n" + testLocResult)
    }

    /** Shows exactly what the phone allows, so location problems are easy to see. */
    private fun diagnostics(): String {
        val fine = checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val coarse = checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val bg = checkSelfPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION) == PackageManager.PERMISSION_GRANTED
        val lm = getSystemService(LOCATION_SERVICE) as LocationManager
        val gpsOn = try { lm.isProviderEnabled(LocationManager.GPS_PROVIDER) } catch (e: Exception) { false }
        val netOn = try { lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER) } catch (e: Exception) { false }
        val perm = when {
            fine -> "precise \u2705"
            coarse -> "APPROXIMATE only \u26A0 (App info > Permissions > Location > turn Precise ON)"
            else -> "NOT granted \u274C"
        }
        return "Location permission: " + perm + ", all the time: " + (if (bg) "yes \u2705" else "no \u26A0") +
            "\nPhone location: GPS " + (if (gpsOn) "on" else "OFF \u26A0") +
            ", network " + (if (netOn) "on" else "OFF \u26A0")
    }

    /** Gets one location and sends it to Telegram, without any SOS. For testing only. */
    private fun testLocation() {
        if (!prefs.isTelegramConfigured()) {
            Toast.makeText(this, "Enter the bot token and chat ID in Settings first", Toast.LENGTH_LONG).show()
            return
        }
        val fineOrCoarse = checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!fineOrCoarse) {
            requestPermissions(
                arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION),
                REQ_MAIN
            )
            return
        }
        testLocResult = "Test: getting your location (up to 40 s)..."
        val token = prefs.botToken
        val chat = prefs.chatId
        LocationHelper(this).getFix { fix, err ->
            if (fix == null) {
                testLocResult = "Test: \u274C no location. " + err
                return@getFix
            }
            val acc = if (fix.accuracy > 0) " \u00B1" + fix.accuracy.toInt() + " m" else ""
            val old = if (fix.ageMs > 120_000L) ", OLD position (" + (fix.ageMs / 60_000L) + " min)" else ""
            testLocResult = "Test: got a fix (" + fix.source + acc + old + "), sending to Telegram..."
            Thread {
                val r = Telegram.sendLocation(token, chat, fix.lat, fix.lon, fix.accuracy)
                testLocResult = if (r.ok) "Test: \u2705 location sent to Telegram (" + fix.source + acc + old + ")"
                else "Test: \u274C got a fix but Telegram said: " + r.error
            }.start()
        }
    }

    private fun sendToService(action: String) {
        startService(Intent(this, SafeGuardService::class.java).setAction(action))
    }

    // ------------------------------------------------------------ start + permissions

    private fun startProtection() {
        if (!prefs.isTelegramConfigured() || prefs.pairingPin.isBlank() || prefs.picoAddress.isBlank()) {
            AlertDialog.Builder(this)
                .setTitle("Finish the settings first")
                .setMessage("Please enter the bot token, chat ID and pairing PIN, and choose your Pico in Settings.")
                .setPositiveButton("Open Settings") { _, _ ->
                    startActivity(Intent(this, SettingsActivity::class.java))
                }
                .setNegativeButton("Later", null)
                .show()
            return
        }
        val missing = missingPermissions()
        if (missing.isNotEmpty()) {
            requestPermissions(missing.toTypedArray(), REQ_MAIN)
            return
        }
        launchService()
    }

    private fun missingPermissions(): List<String> {
        val list = mutableListOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION
        )
        if (Build.VERSION.SDK_INT >= 31) {
            list.add(Manifest.permission.BLUETOOTH_CONNECT)
            list.add(Manifest.permission.BLUETOOTH_SCAN)
        }
        if (Build.VERSION.SDK_INT >= 33) {
            list.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        return list.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
    }

    private fun launchService() {
        startForegroundService(Intent(this, SafeGuardService::class.java).setAction(SafeGuardService.ACTION_START))
        if (checkSelfPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION) != PackageManager.PERMISSION_GRANTED &&
            !askedBackground
        ) {
            askedBackground = true
            AlertDialog.Builder(this)
                .setTitle("Allow location all the time")
                .setMessage(
                    "So tracking keeps working with the screen off, choose \"Allow all the time\" " +
                        "on the next screen (Location permission)."
                )
                .setPositiveButton("Continue") { _, _ ->
                    requestPermissions(arrayOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION), REQ_BG)
                }
                .setNegativeButton("Skip", null)
                .show()
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_MAIN) {
            // notifications are nice to have; location and Bluetooth are required
            val stillMissing = missingPermissions().filter { it != Manifest.permission.POST_NOTIFICATIONS }
            if (stillMissing.isEmpty()) {
                launchService()
            } else {
                Toast.makeText(this, "Location and Bluetooth permissions are required", Toast.LENGTH_LONG).show()
            }
        }
    }

    // ------------------------------------------------------------ battery help (Funtouch OS)

    private fun showBatteryHelp() {
        AlertDialog.Builder(this)
            .setTitle("Keep SafeGuard alive")
            .setMessage(
                "1. Tap Continue and choose Allow / Don't optimise.\n\n" +
                    "2. Phone Settings > Battery > Background power consumption management > SafeGuard > " +
                    "Allow high background power consumption.\n\n" +
                    "3. Phone Settings > Apps > Autostart (or Permission management) > SafeGuard ON.\n\n" +
                    "4. Open the recent apps screen and lock SafeGuard (pull the card down or tap the lock icon).\n\n" +
                    "Menu names can differ a little on your phone."
            )
            .setPositiveButton("Continue") { _, _ ->
                val pm = getSystemService(POWER_SERVICE) as PowerManager
                if (!pm.isIgnoringBatteryOptimizations(packageName)) {
                    try {
                        startActivity(
                            Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))
                        )
                    } catch (e: Exception) {
                        startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                    }
                } else {
                    Toast.makeText(this, "Already exempt from battery optimisation", Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton("Close", null)
            .show()
    }
}
