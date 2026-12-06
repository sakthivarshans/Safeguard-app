# main_ble_test.py  -  STEP 1 test for the Pico 2 W. Save it on the Pico as main.py
# (temporarily - keep a copy of your real main.py first!).
#
# What it does: advertises over Bluetooth as "SafeGuard-Pico", and sends an SOS
# event to the phone whenever you press the switch on GP15.
# Optional: fill in WIFI_SSID / WIFI_PASSWORD to check that Bluetooth and Wi-Fi work together
# and to see how much RAM is left.

import gc
import time
from machine import Pin

WIFI_SSID = ""        # your phone hotspot name, or leave empty to skip the Wi-Fi test
WIFI_PASSWORD = ""    # your hotspot password

gc.collect()
print("Free RAM before Bluetooth:", gc.mem_free())

import ble_sos

sos = ble_sos.SafeGuardBLE()
gc.collect()
print("Free RAM after Bluetooth:", gc.mem_free())

if WIFI_SSID:
    import network
    wlan = network.WLAN(network.STA_IF)
    wlan.active(True)
    wlan.connect(WIFI_SSID, WIFI_PASSWORD)
    t0 = time.ticks_ms()
    while not wlan.isconnected() and time.ticks_diff(time.ticks_ms(), t0) < 20000:
        time.sleep_ms(200)
    print("Wi-Fi connected:", wlan.isconnected(), wlan.ifconfig() if wlan.isconnected() else "")
    gc.collect()
    print("Free RAM with Bluetooth + Wi-Fi:", gc.mem_free())

button = Pin(15, Pin.IN, Pin.PULL_UP)   # pressed = 0
led = Pin("LED", Pin.OUT)

print("Ready. Press the switch to send an SOS event to the phone.")
last = 1
was_pending = False
while True:
    v = button.value()
    if last == 1 and v == 0:
        time.sleep_ms(30)                      # debounce
        if button.value() == 0:
            seq = sos.send_sos()
            print("SOS event", seq, "queued. Phone connected:", sos.is_connected())
            while button.value() == 0:         # wait for release
                time.sleep_ms(20)
    last = v

    sos.poll()
    pending = sos.is_pending()
    if was_pending and not pending:
        print("Phone acknowledged the SOS")
    was_pending = pending

    # LED: on = phone connected, off = not connected
    led.value(1 if sos.is_connected() else 0)
    time.sleep_ms(20)
