# ble_sos.py  -  Bluetooth LE "SOS pressed" signal for the Raspberry Pi Pico 2 W (MicroPython)
#
# The Pico is the BLE peripheral. The Android app connects to it and gets a signed notification
# when you press the switch. Works together with Wi-Fi and uses very little RAM
# (no extra library is needed, only the built-in "bluetooth" module).
#
# Message format and security: see app/.../Protocol.kt
#   Pico -> phone notification (10 bytes): [type][seq][8-byte tag]
#   tag = first 8 bytes of SHA-256( PIN + nonce + type + seq )
#   phone -> Pico writes: [1][8-byte nonce] | [2][seq] ack | [3][seq] cancel

import bluetooth
import binascii
import time
from micropython import const, schedule

try:
    import hashlib
except ImportError:
    import uhashlib as hashlib

try:
    from pairing import PAIRING_PIN
except ImportError:
    PAIRING_PIN = "123456"
    print("ble_sos: pairing.py not found, using the default PIN 123456. Please create pairing.py!")

_IRQ_CENTRAL_CONNECT = const(1)
_IRQ_CENTRAL_DISCONNECT = const(2)
_IRQ_GATTS_WRITE = const(3)

_FLAG_READ = const(0x0002)
_FLAG_WRITE = const(0x0008)
_FLAG_NOTIFY = const(0x0010)

EV_SOS = const(1)
EV_STOP = const(2)
_OP_NONCE = const(1)
_OP_ACK = const(2)
_OP_CANCEL = const(3)
_TAG_LEN = const(8)

_SERVICE_HEX = "5afe00016a7e4c1b9d3e0a5afe6d0001"
_EVENT_HEX = "5afe00026a7e4c1b9d3e0a5afe6d0001"
_CTRL_HEX = "5afe00036a7e4c1b9d3e0a5afe6d0001"


def _uuid(h):
    return bluetooth.UUID("-".join((h[0:8], h[8:12], h[12:16], h[16:20], h[20:32])))


_SERVICE = (
    _uuid(_SERVICE_HEX),
    (
        (_uuid(_EVENT_HEX), _FLAG_READ | _FLAG_NOTIFY),
        (_uuid(_CTRL_HEX), _FLAG_WRITE),
    ),
)


def _reverse(b):
    n = len(b)
    return bytes(b[n - 1 - i] for i in range(n))


class SafeGuardBLE:
    def __init__(self, name="SafeGuard-Pico"):
        self._ble = bluetooth.BLE()
        self._ble.active(True)
        try:
            self._ble.config(gap_name=name)
        except Exception:
            pass
        self._ble.irq(self._irq)
        ((self._h_event, self._h_ctrl),) = self._ble.gatts_register_services((_SERVICE,))

        self._conn = None
        self._nonce = None
        self._seq = 0
        self._pending = None  # (type, seq) waiting for the phone to acknowledge
        self._tries = 0
        self._last_try = 0
        self.cancel_requested = False
        self._flush_ref = self._flush  # created once, safe to schedule from the IRQ

        name_b = name.encode()
        # advertising packet: flags + the 128-bit service UUID; the name goes in the scan response
        self._adv = b"\x02\x01\x06" + bytes((17, 0x07)) + _reverse(binascii.unhexlify(_SERVICE_HEX))
        self._resp = bytes((len(name_b) + 1, 0x09)) + name_b
        self._advertise()
        print("ble_sos: advertising as", name)
        try:
            mac = self._ble.config("mac")[1]
            print("ble_sos: Bluetooth address", ":".join("%02X" % b for b in mac))
        except Exception:
            pass

    # ------------------------------------------------------------------ public API

    def send_sos(self):
        """Call this the moment the switch is pressed. Returns the event number."""
        return self._queue_event(EV_SOS)

    def send_stop(self):
        """Optional: tell the phone to stop tracking (for a future long-press)."""
        return self._queue_event(EV_STOP)

    def poll(self):
        """Call this often from your main loop. Re-sends the event until the phone acknowledges it."""
        if self._pending is None:
            return
        if self._conn is None or self._nonce is None:
            return
        if self._tries >= 60:
            print("ble_sos: giving up, the phone never acknowledged")
            self._pending = None
            return
        if time.ticks_diff(time.ticks_ms(), self._last_try) >= 2000:
            self._notify()

    def wait_for_cancel(self, seconds):
        """Wait up to `seconds`. Returns True if the phone cancelled (user pressed STOP in time)."""
        end = time.ticks_add(time.ticks_ms(), int(seconds * 1000))
        while time.ticks_diff(end, time.ticks_ms()) > 0:
            self.poll()
            if self.cancel_requested:
                return True
            time.sleep_ms(50)
        return self.cancel_requested

    def is_connected(self):
        """True when the phone is connected and signed in."""
        return self._conn is not None and self._nonce is not None

    def is_pending(self):
        """True while the phone has not yet acknowledged the last event."""
        return self._pending is not None

    # ------------------------------------------------------------------ internals

    def _queue_event(self, ev):
        self._seq = self._seq % 255 + 1
        self.cancel_requested = False
        self._pending = (ev, self._seq)
        self._tries = 0
        self._notify()
        return self._seq

    def _tag(self, ev, seq):
        h = hashlib.sha256()
        h.update(PAIRING_PIN.encode())
        h.update(self._nonce)
        h.update(bytes((ev, seq)))
        return h.digest()[:_TAG_LEN]

    def _notify(self):
        self._last_try = time.ticks_ms()
        if self._pending is None or self._conn is None or self._nonce is None:
            return False
        ev, seq = self._pending
        msg = bytes((ev, seq)) + self._tag(ev, seq)
        try:
            self._ble.gatts_write(self._h_event, msg)
            self._ble.gatts_notify(self._conn, self._h_event)
        except OSError as e:
            print("ble_sos: notify failed", e)
            return False
        self._tries += 1
        return True

    def _flush(self, _):
        self._notify()

    def _advertise(self):
        try:
            self._ble.gap_advertise(100000, adv_data=self._adv, resp_data=self._resp)
        except OSError as e:
            print("ble_sos: advertise failed", e)

    def _on_ctrl(self, data):
        if len(data) < 2:
            return
        op = data[0]
        if op == _OP_NONCE and len(data) >= 9:
            self._nonce = bytes(data[1:9])
            if self._pending is not None:
                schedule(self._flush_ref, 0)
        elif op == _OP_ACK:
            if self._pending is not None and self._pending[1] == data[1]:
                self._pending = None
        elif op == _OP_CANCEL:
            self.cancel_requested = True

    def _irq(self, event, data):
        if event == _IRQ_CENTRAL_CONNECT:
            self._conn = data[0]
            self._nonce = None
        elif event == _IRQ_CENTRAL_DISCONNECT:
            self._conn = None
            self._nonce = None
            self._advertise()
        elif event == _IRQ_GATTS_WRITE:
            handle = data[1]
            if handle == self._h_ctrl:
                self._on_ctrl(bytes(self._ble.gatts_read(handle)))
