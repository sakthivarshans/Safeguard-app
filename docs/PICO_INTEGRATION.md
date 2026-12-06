# Adding Bluetooth to your real Pico `main.py`

A ready-made merged file exists: `pico/main.example.py` (your original code plus the changes below, with secrets replaced by placeholders). The steps below show what was changed.

Do this only after Step 2 of the README works. Keep a backup copy of your working `main.py` first.
If you paste your `main.py` to Claude (token replaced by `PASTE_TOKEN_HERE`), Claude can merge it for you.

## Files on the Pico
`main.py` (yours), `ble_sos.py`, `pairing.py` (copy of `pairing.example.py` with your PIN).

## 1. At the very top of `main.py` (before Wi-Fi/TLS, before the 80 KB audio buffer)
```python
import gc
import ble_sos
sos = ble_sos.SafeGuardBLE()
gc.collect()
print("Free RAM after BLE:", gc.mem_free())
```
Then reserve your 80 KB buffer as you do now. If the buffer allocation fails, tell Claude the printed RAM numbers.

## 2. In the code that runs when the switch is pressed (first lines)
```python
sos.send_sos()                       # tell the phone immediately
if sos.wait_for_cancel(12):          # 12 s window. Phone countdown is 10 s
    print("SOS cancelled on the phone")
    # skip the rest and go back to waiting for the next press
else:
    pass
    # ... your existing code: GP16 HIGH 500 ms for the ESP32-CAM, record, upload ...
```
(Put your existing photo/audio code in the `else:` part, or use `continue` / `return` if you are in a loop or function.)

## 3. In any waiting loop and between the long steps
```python
sos.poll()
```
This re-sends the SOS to the phone every 2 s until the phone acknowledges it.

## ESP32-CAM upside-down photo (from your notes)
After `startCamera()`:
```cpp
sensor_t *s = esp_camera_sensor_get();
s->set_vflip(s, 1);
s->set_hmirror(s, 1);
```
