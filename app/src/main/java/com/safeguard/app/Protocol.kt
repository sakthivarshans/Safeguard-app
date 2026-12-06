package com.safeguard.app

import java.security.MessageDigest

/**
 * The tiny language the Pico and the phone speak over Bluetooth LE.
 *
 * Pico -> phone (notification, 10 bytes):  [type][seq][8-byte tag]
 *    tag = first 8 bytes of SHA-256( PIN + nonce + type + seq )
 * Phone -> Pico (write, characteristic CTRL):
 *    [1][8-byte nonce]   start of a session (new random nonce on every connection)
 *    [2][seq]            "I got event seq"
 *    [3][seq]            "cancel" (user pressed STOP during the countdown)
 *
 * The nonce changes on every connection, so a recorded message cannot be replayed,
 * and only a device that knows the PIN can produce a valid tag.
 */
object Protocol {
    const val SERVICE_UUID = "5afe0001-6a7e-4c1b-9d3e-0a5afe6d0001"
    const val EVENT_UUID = "5afe0002-6a7e-4c1b-9d3e-0a5afe6d0001"
    const val CTRL_UUID = "5afe0003-6a7e-4c1b-9d3e-0a5afe6d0001"
    const val CCCD_UUID = "00002902-0000-1000-8000-00805f9b34fb"

    const val EV_SOS = 1
    const val EV_STOP = 2

    const val OP_NONCE = 1
    const val OP_ACK = 2
    const val OP_CANCEL = 3

    const val TAG_LEN = 8
    const val EVENT_LEN = 2 + TAG_LEN

    class Event(val type: Int, val seq: Int)

    fun tag(pin: String, nonce: ByteArray, type: Int, seq: Int): ByteArray {
        val md = MessageDigest.getInstance("SHA-256")
        md.update(pin.toByteArray(Charsets.UTF_8))
        md.update(nonce)
        md.update(byteArrayOf(type.toByte(), seq.toByte()))
        return md.digest().copyOfRange(0, TAG_LEN)
    }

    /** Returns the event if the signature is valid, otherwise null. */
    fun verify(pin: String, nonce: ByteArray, data: ByteArray): Event? {
        if (pin.isEmpty() || nonce.isEmpty() || data.size != EVENT_LEN) return null
        val type = data[0].toInt() and 0xFF
        val seq = data[1].toInt() and 0xFF
        val expected = tag(pin, nonce, type, seq)
        val got = data.copyOfRange(2, EVENT_LEN)
        return if (MessageDigest.isEqual(expected, got)) Event(type, seq) else null
    }
}
