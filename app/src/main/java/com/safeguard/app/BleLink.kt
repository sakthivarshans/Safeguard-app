package com.safeguard.app

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Handler
import android.os.Looper
import java.security.SecureRandom
import java.util.UUID

/**
 * Keeps a Bluetooth LE connection to the Pico (the Pico is the peripheral, the phone is the central).
 * It reconnects by itself, signs in with a fresh random nonce on every connection,
 * and only passes on messages whose signature matches the pairing PIN.
 * Everything here runs on the main thread (callbacks are bounced to the main handler).
 */
@SuppressLint("MissingPermission")
class BleLink(
    private val ctx: Context,
    private val prefs: Prefs,
    private val onEvent: (type: Int, seq: Int) -> Unit,
    private val onStatus: (connected: Boolean, text: String) -> Unit,
    private val onWarning: (text: String) -> Unit
) {
    private val handler = Handler(Looper.getMainLooper())
    private val adapter: BluetoothAdapter? =
        (ctx.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter

    private var gatt: BluetoothGatt? = null
    private var ctrl: BluetoothGattCharacteristic? = null
    private var nonce = ByteArray(0)
    private var running = false
    private var ready = false
    private var nonceWritePending = false
    private var lastAttempt = 0L
    private var reconnectScheduled = false
    private val writeQueue = ArrayDeque<ByteArray>()
    private var writing = false

    private val watchdog = object : Runnable {
        override fun run() {
            if (!running) return
            if (!ready && System.currentTimeMillis() - lastAttempt > 60_000L) {
                connectNow()
            }
            handler.postDelayed(this, 15_000L)
        }
    }

    // ---------- public ----------

    fun start() {
        if (running) return
        running = true
        connectNow()
        handler.postDelayed(watchdog, 15_000L)
    }

    fun stop() {
        running = false
        handler.removeCallbacksAndMessages(null)
        reconnectScheduled = false
        closeGatt()
        setStatus(false, "Stopped")
    }

    fun restart() {
        stop()
        start()
    }

    fun sendAck(seq: Int) = enqueue(byteArrayOf(Protocol.OP_ACK.toByte(), seq.toByte()))

    fun sendCancel(seq: Int) = enqueue(byteArrayOf(Protocol.OP_CANCEL.toByte(), seq.toByte()))

    // ---------- connecting ----------

    private fun connectNow() {
        val address = prefs.picoAddress
        if (address.isBlank()) {
            setStatus(false, "No Pico chosen (open Settings)")
            return
        }
        val ad = adapter
        if (ad == null || !ad.isEnabled) {
            setStatus(false, "Bluetooth is off")
            scheduleReconnect(5000L)
            return
        }
        try {
            closeGatt()
            val device = ad.getRemoteDevice(address)
            lastAttempt = System.currentTimeMillis()
            setStatus(false, "Connecting to Pico...")
            // autoConnect = true: Android keeps trying in the background until the Pico is in range
            gatt = device.connectGatt(ctx, true, callback, BluetoothDevice.TRANSPORT_LE)
        } catch (e: SecurityException) {
            setStatus(false, "Bluetooth permission is missing")
        } catch (e: IllegalArgumentException) {
            setStatus(false, "Saved Pico address is invalid (choose it again)")
        }
    }

    private fun scheduleReconnect(delayMs: Long) {
        if (!running || reconnectScheduled) return
        reconnectScheduled = true
        handler.postDelayed({
            reconnectScheduled = false
            if (running) connectNow()
        }, delayMs)
    }

    private fun closeGatt() {
        ready = false
        nonceWritePending = false
        ctrl = null
        writeQueue.clear()
        writing = false
        try {
            gatt?.disconnect()
        } catch (e: Exception) {
            // ignore
        }
        try {
            gatt?.close()
        } catch (e: Exception) {
            // ignore
        }
        gatt = null
    }

    private fun setStatus(connected: Boolean, text: String) {
        handler.post { onStatus(connected, text) }
    }

    // ---------- writing to the Pico (one write at a time) ----------

    private fun enqueue(data: ByteArray) {
        handler.post {
            writeQueue.addLast(data)
            processQueue()
        }
    }

    @Suppress("DEPRECATION")
    private fun processQueue() {
        if (writing) return
        val g = gatt ?: return
        val c = ctrl ?: return
        val data = writeQueue.removeFirstOrNull() ?: return
        c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        c.value = data
        writing = true
        val started = try {
            g.writeCharacteristic(c)
        } catch (e: SecurityException) {
            false
        }
        if (!started) {
            writing = false
            onWarning("Could not write to the Pico")
        }
    }

    // ---------- incoming events ----------

    private fun handleEvent(value: ByteArray) {
        val ev = Protocol.verify(prefs.pairingPin, nonce, value)
        if (ev == null) {
            onWarning("Ignored a Pico message with a wrong signature (is the PIN the same on both?)")
            return
        }
        sendAck(ev.seq)
        onEvent(ev.type, ev.seq)
    }

    // ---------- GATT callbacks (they arrive on Bluetooth threads) ----------

    private val callback = object : BluetoothGattCallback() {

        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                handler.post {
                    if (g !== gatt) return@post
                    setStatus(false, "Connected, setting up...")
                    try {
                        g.discoverServices()
                    } catch (e: SecurityException) {
                        setStatus(false, "Bluetooth permission is missing")
                    }
                }
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                handler.post {
                    if (g !== gatt) return@post
                    closeGatt()
                    setStatus(false, "Disconnected, waiting for the Pico")
                    scheduleReconnect(2000L)
                }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            handler.post { setUpService(g, status) }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            handler.post {
                if (g !== gatt) return@post
                if (status == 0) {
                    val fresh = ByteArray(8)
                    SecureRandom().nextBytes(fresh)
                    nonce = fresh
                    nonceWritePending = true
                    enqueue(byteArrayOf(Protocol.OP_NONCE.toByte()) + fresh)
                } else {
                    setStatus(false, "Could not switch on notifications")
                    closeGatt()
                    scheduleReconnect(3000L)
                }
            }
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            handler.post {
                if (g !== gatt) return@post
                writing = false
                if (nonceWritePending) {
                    nonceWritePending = false
                    if (status == 0) {
                        ready = true
                        setStatus(true, "Pico connected (secure link)")
                    } else {
                        setStatus(false, "Pico handshake failed")
                        closeGatt()
                        scheduleReconnect(3000L)
                        return@post
                    }
                }
                processQueue()
            }
        }

        // Android 13 and newer
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
            val copy = value.copyOf()
            handler.post { handleEvent(copy) }
        }

        // Android 12 and older
        @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            val copy = c.value?.copyOf() ?: return
            handler.post { handleEvent(copy) }
        }
    }

    @Suppress("DEPRECATION")
    private fun setUpService(g: BluetoothGatt, status: Int) {
        if (g !== gatt) return
        if (status != 0) {
            setStatus(false, "Service discovery failed")
            closeGatt()
            scheduleReconnect(3000L)
            return
        }
        val service = g.getService(UUID.fromString(Protocol.SERVICE_UUID))
        val eventChar = service?.getCharacteristic(UUID.fromString(Protocol.EVENT_UUID))
        val ctrlChar = service?.getCharacteristic(UUID.fromString(Protocol.CTRL_UUID))
        if (eventChar == null || ctrlChar == null) {
            setStatus(false, "This device is not a SafeGuard Pico")
            closeGatt()
            scheduleReconnect(30_000L)
            return
        }
        ctrl = ctrlChar
        try {
            g.setCharacteristicNotification(eventChar, true)
            val cccd = eventChar.getDescriptor(UUID.fromString(Protocol.CCCD_UUID))
            cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            g.writeDescriptor(cccd)
        } catch (e: SecurityException) {
            setStatus(false, "Bluetooth permission is missing")
        }
    }
}
