package com.safeguard.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import java.util.UUID

class SettingsActivity : Activity() {

    private val REQ_SCAN = 200

    private lateinit var prefs: Prefs
    private lateinit var etToken: EditText
    private lateinit var etChat: EditText
    private lateinit var etPin: EditText
    private lateinit var etInterval: EditText
    private lateinit var etDuration: EditText
    private lateinit var tvPico: TextView
    private lateinit var tvScan: TextView
    private lateinit var tvResult: TextView

    private var pickedAddr = ""
    private var pickedName = ""
    private val ui = Handler(Looper.getMainLooper())
    private val found = LinkedHashMap<String, String>()   // SafeGuard Picos
    private val others = LinkedHashMap<String, String>()  // any other Bluetooth device (for diagnosis)
    private var scanning = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)
        prefs = Prefs(this)

        etToken = findViewById(R.id.etToken)
        etChat = findViewById(R.id.etChat)
        etPin = findViewById(R.id.etPin)
        etInterval = findViewById(R.id.etInterval)
        etDuration = findViewById(R.id.etDuration)
        tvPico = findViewById(R.id.tvPico)
        tvScan = findViewById(R.id.tvScan)
        tvResult = findViewById(R.id.tvResult)

        etToken.setText(prefs.botToken)
        etChat.setText(prefs.chatId)
        etPin.setText(prefs.pairingPin)
        etInterval.setText(prefs.intervalMin.toString())
        etDuration.setText(prefs.durationMin.toString())
        pickedAddr = prefs.picoAddress
        pickedName = prefs.picoName
        showPico()

        findViewById<TextView>(R.id.tvStorage).text =
            if (Prefs.encrypted) "Secrets are stored encrypted (Android Keystore)."
            else "Warning: encrypted storage is not available, using private app storage."

        findViewById<Button>(R.id.btnScan).setOnClickListener { beginScan() }
        findViewById<Button>(R.id.btnSave).setOnClickListener { save() }
        findViewById<Button>(R.id.btnTestMsg).setOnClickListener { sendTest() }
    }

    private fun showPico() {
        tvPico.text = if (pickedAddr.isBlank()) "None chosen" else "$pickedName  ($pickedAddr)"
    }

    // ------------------------------------------------------------ save + test

    private fun validate(): String? {
        val token = etToken.text.toString().trim()
        val chat = etChat.text.toString().trim()
        val pin = etPin.text.toString().trim()
        val interval = etInterval.text.toString().trim().toIntOrNull()
        val duration = etDuration.text.toString().trim().toIntOrNull()
        if (!token.contains(":")) return "Bot token looks wrong (it should look like 123456:ABC...)"
        if (chat.toLongOrNull() == null) return "Chat ID must be a number"
        if (pin.length < 4) return "Pairing PIN must be at least 4 characters"
        if (interval == null || interval < 1 || interval > 120) return "Interval must be 1 to 120 minutes"
        if (duration == null || duration < interval || duration > 1440) return "Duration must be from the interval up to 1440 minutes"
        return null
    }

    private fun save() {
        val problem = validate()
        if (problem != null) {
            tvResult.text = "\u274C $problem"
            return
        }
        prefs.botToken = etToken.text.toString()
        prefs.chatId = etChat.text.toString()
        prefs.pairingPin = etPin.text.toString()
        prefs.intervalMin = etInterval.text.toString().trim().toInt()
        prefs.durationMin = etDuration.text.toString().trim().toInt()
        prefs.picoAddress = pickedAddr
        prefs.picoName = pickedName
        tvResult.text = "\u2705 Saved"
        if (AppState.serviceRunning) {
            startService(Intent(this, SafeGuardService::class.java).setAction(SafeGuardService.ACTION_RELOAD))
        }
    }

    private fun sendTest() {
        val token = etToken.text.toString().trim()
        val chat = etChat.text.toString().trim()
        tvResult.text = "Sending..."
        Thread {
            val r = Telegram.sendMessage(token, chat, "\u2705 SafeGuard test message. Telegram is set up correctly.")
            runOnUiThread {
                tvResult.text = if (r.ok) "\u2705 Test message sent. Check Telegram." else "\u274C " + r.error
            }
        }.start()
    }

    // ------------------------------------------------------------ choose the Pico

    private fun scanPermissions(): List<String> {
        val need = if (Build.VERSION.SDK_INT >= 31) {
            listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            listOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        return need.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
    }

    private fun beginScan() {
        val missing = scanPermissions()
        if (missing.isNotEmpty()) {
            requestPermissions(missing.toTypedArray(), REQ_SCAN)
            return
        }
        startScan()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_SCAN) {
            if (scanPermissions().isEmpty()) startScan()
            else Toast.makeText(this, "Bluetooth permission is needed to find the Pico", Toast.LENGTH_LONG).show()
        }
    }

    @SuppressLint("MissingPermission")
    private fun startScan() {
        if (scanning) return
        val adapter = (getSystemService(BLUETOOTH_SERVICE) as BluetoothManager).adapter
        if (adapter == null || !adapter.isEnabled) {
            Toast.makeText(this, "Turn Bluetooth on first", Toast.LENGTH_LONG).show()
            return
        }
        val scanner = adapter.bluetoothLeScanner
        if (scanner == null) {
            Toast.makeText(this, "Bluetooth scanner not available", Toast.LENGTH_LONG).show()
            return
        }
        found.clear()
        others.clear()
        scanning = true
        tvScan.text = "Scanning for 10 seconds... (the Pico must be powered, running the SafeGuard code, and not connected to another app such as nRF Connect)"

        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val record = result.scanRecord
                var name: String? = record?.deviceName
                if (name == null) {
                    try {
                        name = result.device.name
                    } catch (e: SecurityException) {
                        // no name available
                    }
                }
                val uuids = record?.serviceUuids
                val hasService = uuids != null && uuids.contains(ParcelUuid(UUID.fromString(Protocol.SERVICE_UUID)))
                val looksLikePico = hasService || (name != null && name.startsWith("SafeGuard"))
                val address = result.device.address
                if (looksLikePico) {
                    found[address] = name ?: "SafeGuard Pico"
                    others.remove(address)
                } else if (!found.containsKey(address)) {
                    others[address] = name ?: "(no name)"
                }
            }

            override fun onScanFailed(errorCode: Int) {
                scanning = false
                tvScan.text = "Scan failed (error $errorCode)"
            }
        }
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()
        try {
            scanner.startScan(null, settings, callback)
        } catch (e: SecurityException) {
            scanning = false
            tvScan.text = "Bluetooth permission is missing"
            return
        }
        ui.postDelayed({
            try {
                scanner.stopScan(callback)
            } catch (e: Exception) {
                // ignore
            }
            scanning = false
            showPicker()
        }, 10000L)
    }

    private fun showPicker() {
        if (found.isEmpty()) {
            if (others.isEmpty()) {
                tvScan.text = "The phone saw no Bluetooth devices at all. Check: Bluetooth is ON, the Location switch is ON " +
                    "(quick settings), and the 'Nearby devices' permission is allowed for SafeGuard."
            } else {
                tvScan.text = "Scanning works (" + others.size + " other devices seen) but no SafeGuard Pico. " +
                    "Check that the Pico shows 'advertising as SafeGuard-Pico' in Thonny and that nRF Connect is disconnected."
                AlertDialog.Builder(this)
                    .setTitle("Pico not found")
                    .setMessage(
                        "The phone sees " + others.size + " other Bluetooth devices, so scanning works, " +
                            "but none of them is advertising as SafeGuard-Pico.\n\n" +
                            "Make sure the Pico is running the new main.py and the shell prints 'advertising as SafeGuard-Pico'."
                    )
                    .setPositiveButton("Show all devices") { _, _ -> showList(others) }
                    .setNegativeButton("Close", null)
                    .show()
            }
            return
        }
        tvScan.text = "Found " + found.size + " SafeGuard device(s)."
        showList(found)
    }

    private fun showList(map: Map<String, String>) {
        val addresses = map.keys.toList()
        val labels = addresses.map { map[it] + "  (" + it + ")" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Choose your Pico")
            .setItems(labels) { _, which ->
                pickedAddr = addresses[which]
                pickedName = map[pickedAddr] ?: "SafeGuard Pico"
                showPico()
                tvScan.text = "Chosen. Press Save to keep it."
            }
            .setNegativeButton("Cancel", null)
            .show()
    }
}
