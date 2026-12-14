# Pico 2 W: Switch + Camera trigger + Mic (recorded in RAM) -> Telegram + Bluetooth SOS to the phone app
#
# HOW TO USE: save this on the Pico as main.py, then replace the 4 PASTE_... values below.
# Also needed on the Pico: ble_sos.py and pairing.py (copy of pairing.example.py with your PIN).
# Never upload the real main.py to GitHub: it holds your Wi-Fi password and bot token.
import time, gc, array, struct, socket, ssl, network, json
from machine import Pin, I2S

# ---------------- SETTINGS ----------------
WIFI_SSID = "PASTE_HOTSPOT_NAME_HERE"
WIFI_PASS = "PASTE_HOTSPOT_PASSWORD_HERE"
BOT_TOKEN = "PASTE_TOKEN_HERE"          # use the NEW token after /revoke
CHAT_ID   = "PASTE_CHAT_ID_HERE"

CLIP_SECONDS  = 10
CLIPS         = 3
SAMPLE_RATE   = 8000
GAIN_SHIFT    = 20     # smaller = louder (21 quieter, 19 louder)

# Seconds the phone has to cancel an accidental press before the photo/audio start.
# The phone countdown is 10 s. Set to 0 to send photo and audio immediately.
CANCEL_WINDOW_S = 12

# ---------------- PINS ----------------
button      = Pin(15, Pin.IN, Pin.PULL_UP)
cam_trigger = Pin(16, Pin.OUT, value=0)
led         = Pin("LED", Pin.OUT)

HOST = "api.telegram.org"

# ---------------- BLUETOOTH (start BEFORE Wi-Fi/TLS and before the audio buffer) ----------------
import ble_sos
gc.collect()
sos = ble_sos.SafeGuardBLE()
gc.collect()
print("Free RAM after Bluetooth:", gc.mem_free())

audio = bytearray(SAMPLE_RATE * CLIP_SECONDS)   # reserved once, reused for every clip
gc.collect()
print("Free RAM after audio buffer:", gc.mem_free())

# ---------------- WIFI ----------------
wlan = network.WLAN(network.STA_IF)

def wifi_connect():
    wlan.active(True)
    if wlan.isconnected():
        return True
    wlan.connect(WIFI_SSID, WIFI_PASS)
    for _ in range(20):
        if wlan.isconnected():
            return True
        sos.poll()
        time.sleep(1)
    return wlan.isconnected()

# ---------------- TELEGRAM ----------------
def _open():
    addr = socket.getaddrinfo(HOST, 443)[0][-1]
    s = socket.socket()
    s.settimeout(30)
    s.connect(addr)
    try:
        ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
        ctx.verify_mode = ssl.CERT_NONE
        return ctx.wrap_socket(s, server_hostname=HOST)
    except AttributeError:
        return ssl.wrap_socket(s, server_hostname=HOST)

def _read_reply(s):
    data = b""
    try:
        while len(data) < 1000:
            c = s.read(256)
            if not c:
                break
            data += c
    except Exception:
        pass
    return data

def tg_text(text):
    try:
        body = json.dumps({"chat_id": CHAT_ID, "text": text}).encode()
        s = _open()
        try:
            hdr = ("POST /bot%s/sendMessage HTTP/1.1\r\nHost: %s\r\n"
                   "Content-Type: application/json\r\nContent-Length: %d\r\n"
                   "Connection: close\r\n\r\n") % (BOT_TOKEN, HOST, len(body))
            s.write(hdr.encode())
            s.write(body)
            _read_reply(s)
        finally:
            s.close()
    except Exception as e:
        print("text fail:", e)

def wav_header(data_len, rate):
    # 8-bit, mono, PCM
    return (b"RIFF" + struct.pack("<I", 36 + data_len) + b"WAVEfmt " +
            struct.pack("<IHHIIHH", 16, 1, 1, rate, rate, 1, 8) +
            b"data" + struct.pack("<I", data_len))

def tg_send_audio(audio, caption):
    B = "----picoBoundary7MA4YWxk"
    wav_head = wav_header(len(audio), SAMPLE_RATE)
    head = ("--%s\r\nContent-Disposition: form-data; name=\"chat_id\"\r\n\r\n%s\r\n"
            "--%s\r\nContent-Disposition: form-data; name=\"caption\"\r\n\r\n%s\r\n"
            "--%s\r\nContent-Disposition: form-data; name=\"document\"; filename=\"sos_audio.wav\"\r\n"
            "Content-Type: audio/wav\r\n\r\n") % (B, CHAT_ID, B, caption, B)
    tail = "\r\n--%s--\r\n" % B
    total = len(head) + len(wav_head) + len(audio) + len(tail)
    s = _open()
    try:
        hdr = ("POST /bot%s/sendDocument HTTP/1.1\r\nHost: %s\r\n"
               "Content-Type: multipart/form-data; boundary=%s\r\n"
               "Content-Length: %d\r\nConnection: close\r\n\r\n") % (BOT_TOKEN, HOST, B, total)
        s.write(hdr.encode())
        s.write(head.encode())
        s.write(wav_head)
        mv = memoryview(audio)
        pos = 0
        while pos < len(audio):
            n = s.write(mv[pos:pos + 1024])
            if n is None:
                n = 0
            pos += n
            if (pos // 1024) % 50 == 0:
                print("  sent", pos, "/", len(audio))
        s.write(tail.encode())
        return _read_reply(s)
    finally:
        s.close()

# ---------------- AUDIO (recorded in RAM) ----------------
CHUNK = 1000    # samples per chunk = 125 ms

def record_audio():
    chunks = len(audio) // CHUNK
    raw = array.array("i", [0] * CHUNK)
    mic = I2S(0, sck=Pin(10), ws=Pin(11), sd=Pin(12), mode=I2S.RX,
              bits=32, format=I2S.MONO, rate=SAMPLE_RATE, ibuf=20000)
    peak = 0
    pos = 0
    for c in range(chunks):
        mic.readinto(raw)
        for i in range(CHUNK):
            v = (raw[i] >> GAIN_SHIFT) + 128
            if v > 255: v = 255
            elif v < 0: v = 0
            audio[pos] = v
            pos += 1
            d = v - 128
            if d < 0: d = -d
            if d > peak: peak = d
        led.toggle()
        sos.poll()          # keep re-sending the SOS to the phone until it acknowledges
        if c % 8 == 0:
            print("  rec", c * CHUNK // SAMPLE_RATE, "s")
    mic.deinit()
    led.on()
    print("Peak level:", peak, "(max 127, 0 = silent)")

# ---------------- EMERGENCY ----------------
def emergency():
    print("EMERGENCY!")
    led.on()

    sos.send_sos()          # tell the phone app first (it starts its own 10 s cancel countdown)
    if CANCEL_WINDOW_S and sos.is_connected():
        print("Waiting up to", CANCEL_WINDOW_S, "s for a cancel from the phone...")
        if sos.wait_for_cancel(CANCEL_WINDOW_S):
            print("Cancelled on the phone. Nothing was sent.")
            led.off()
            return

    cam_trigger.on(); time.sleep_ms(500); cam_trigger.off()   # camera

    if not wlan.isconnected():
        wifi_connect()
    tg_text("SOS! I need help! Recording audio...")
    sos.poll()

    for k in range(1, CLIPS + 1):
        try:
            print("Recording clip", k, "of", CLIPS)
            gc.collect()
            record_audio()
        except Exception as e:
            print("RECORD FAIL:", e)
            tg_text("Recording failed: " + str(e))
            return
        try:
            if not wlan.isconnected():
                wifi_connect()
            print("Uploading clip", k)
            r = tg_send_audio(audio, "Audio part %d of %d" % (k, CLIPS))
            print("Telegram says:", r[:120])
        except Exception as e:
            print("UPLOAD FAIL:", e)
            tg_text("Upload failed: " + str(e))
        sos.poll()
        gc.collect()
    print("Done.")
# ---------------- MAIN ----------------
# This file is saved on the Pico as main.py, so it starts by itself every time the Pico gets power.
def run():
    print("Connecting Wi-Fi...")
    ok = wifi_connect()
    print("Wi-Fi:", ok)
    if ok:
        tg_text("Safety device is ON and ready.")

    n = 0
    while True:
        if button.value() == 0:
            time.sleep_ms(50)
            if button.value() == 0:
                emergency()
                while button.value() == 0:
                    time.sleep_ms(20)
        n += 1
        if n % 50 == 0:
            led.toggle()
        if n % 1500 == 0 and not wlan.isconnected():
            wifi_connect()
        sos.poll()
        time.sleep_ms(20)

try:
    run()
except KeyboardInterrupt:
    raise                      # Stop button in Thonny: stop normally so you can edit the code
except Exception as e:
    # Any unexpected error: restart the Pico after 5 s instead of staying dead
    print("CRASH:", e, "- restarting in 5 s")
    time.sleep(5)
    import machine
    machine.reset()
