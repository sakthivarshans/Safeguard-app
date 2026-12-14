# SafeGuard: wearable safety device, phone app + Pico Bluetooth link

Press one switch and the device sends a photo, 30 s of audio (as 3 clips) and the phone's GPS location to a Telegram chat.

```
 switch ─▶ Pico 2 W ──GP16──▶ ESP32-CAM ──Wi-Fi──▶ Telegram (photo)
              │  └──────────Wi-Fi (hotspot)──────▶ Telegram (audio)
              └─ Bluetooth LE "SOS" ─▶ Android app ─▶ Telegram (SOS text, location every N min, "Tracking stopped")
```

## What is in this repo

| Folder / file | What it is |
|---|---|
| `app/` | The Android app (Kotlin, no Android Studio needed) |
| `.github/workflows/build-apk.yml` | Builds the APK in the cloud on every push |
| `pico/ble_sos.py` | Bluetooth module for the Pico (copy to the Pico) |
| `pico/main_ble_test.py` | Step 1 test program for the Pico |
| `pico/pairing.example.py` | Copy to `pairing.py` on the Pico and choose your PIN |
| `docs/PICO_INTEGRATION.md` | How to add the 3 lines to your real `main.py` |

## 1. Build the APK (no installs on your laptop)

1. Push this repo to GitHub (private repo is fine).
2. Open the repo on github.com, click the **Actions** tab, open the latest **Build debug APK** run.
3. Wait about 3 to 6 minutes for a green tick. (First run is the slowest.)
4. Scroll to **Artifacts** and download **SafeGuard-debug-apk**. Unzip it to get `app-debug.apk`.
5. If the run is red, open it, click the red step, copy the last 40 lines of the log and send them to Claude.

## 2. Install on the iQOO Z7

1. Copy `app-debug.apk` to the phone (USB cable, Telegram "Saved messages", or Google Drive).
2. Tap the file in the Files app. When asked, allow **Install unknown apps** for that app.
3. If Play Protect warns, tap **More details > Install anyway** (it is your own debug app).

## 3. Step-by-step tests (confirm each before the next)

**Step 1: Pico Bluetooth (only needs the free nRF Connect app)**
1. Copy `ble_sos.py` to the Pico. Copy `pairing.example.py` to `pairing.py`, edit the PIN, and save it to the Pico too.
2. Save `main_ble_test.py` on the Pico as `main.py` (keep a backup of your real one) and run it.
3. Thonny shell shows: `Free RAM before Bluetooth`, `Free RAM after Bluetooth`, `advertising as SafeGuard-Pico`.
   Fill in `WIFI_SSID/WIFI_PASSWORD` to also see `Free RAM with Bluetooth + Wi-Fi` (note this number for your report).
4. nRF Connect > SCAN > find **SafeGuard-Pico** > CONNECT. You see an unknown service `5AFE0001-...`.
5. Tap the triple-arrow on characteristic `5AFE0002` (enable notifications).
6. On `5AFE0003` tap the upload arrow, choose **BYTE ARRAY**, send `010102030405060708` (this plays the role of the phone's session start).
7. Press the Pico switch. nRF Connect shows a 10-byte notification starting `01 01`. It repeats about every 2 s.
8. Write `0201` to `5AFE0003`. The repeats stop and the Pico prints `Phone acknowledged the SOS`.
9. Disconnect nRF Connect before you test the app (the Pico accepts one phone at a time).

**Step 2: app shows the Pico trigger**
1. Open the app > **Settings**. Enter bot token, chat ID, the same PIN as `pairing.py`, then **Scan and choose Pico**, pick it, press **Save**.
2. Press **Send test message**. Telegram receives the test message (Step 3).
3. Main screen > **START PROTECTION** and allow Bluetooth, Location and Notifications. Choose **Allow all the time** when asked.
4. Main screen shows **Pico: CONNECTED**. Press the Pico switch: the screen shows **SOS in 10 s**.

**Step 3: Telegram**: the Settings test message arrives. A wrong token shows "Bad bot token"; a wrong chat ID shows "Bad chat ID".

**Step 4: location**: let the countdown finish. Telegram gets the SOS message, then a map pin plus a text with a Maps link, then repeats every N minutes (set Interval to 1 for testing). Lock the screen and check updates keep arriving.

**Step 5: Stop**: press STOP in the countdown = nothing is sent. Press STOP while tracking = "Tracking stopped" arrives in Telegram. The notification also has a STOP/CANCEL button.

**Step 6: integrate the Pico**: copy `pico/main.example.py` to the Pico as `main.py` and replace the four `PASTE_...` values (Wi-Fi name, Wi-Fi password, NEW bot token, chat ID). It already contains the Bluetooth SOS, the 12 s cancel window and the polling. `docs/PICO_INTEGRATION.md` explains what was added. Never commit the real `main.py` (it is in `.gitignore`).

**Step 7: final test**: switch off the screen, press the Pico switch, and check photo, audio, SOS text and location all arrive.

## 4. Keep it running on Funtouch OS (important!)

Use the app's **Keep running in background (battery)** button, then also:
1. Settings > Battery > Background power consumption management > SafeGuard > **Allow high background power consumption**.
2. Settings > Apps > Autostart (or Permission management) > SafeGuard **ON**.
3. Recent apps screen: **lock** the SafeGuard card.
4. App permission "Location": **Allow all the time**, and **Precise** location on.
Menu names differ slightly between Funtouch versions.

## 5. Troubleshooting

| Problem | Likely cause | Fix |
|---|---|---|
| Build is red on GitHub | Typo or version problem | Send the last 40 log lines to Claude |
| App cannot find the Pico in Scan | The Pico is not running the Bluetooth code (old `main.py`), or still connected to nRF Connect | Thonny must print `advertising as SafeGuard-Pico`. Disconnect nRF Connect, reset the Pico, scan again. Also check phone Bluetooth ON, Location switch ON, "Nearby devices" allowed |
| No location arrives after Test SOS (first press **Test location only** and read the grey diagnostics lines under the red error line) | Location switch off, only "while using" permission, or no GPS indoors | Read the red Error line on the main screen. Turn Location ON, allow "Precise" + "Allow all the time", try near a window. Network location is used after 12 s if GPS has no fix |
| "Pico: NOT connected" | Out of range (about 10 m), Bluetooth off, or the Pico is busy | Move closer, turn Bluetooth on, wait up to a minute |
| "wrong signature (is the PIN the same?)" | PIN differs between `pairing.py` and the app | Make both the same, press Save, reset the Pico |
| "Bad bot token" | Token typed wrongly or revoked | Copy it again from BotFather |
| "Bad chat ID" | Wrong ID, or you never pressed Start in the bot chat | Send /start to your bot, check the ID (private chat IDs are positive) |
| "No internet" | Hotspot or mobile data off | Turn data on. The hotspot uses the phone's data |
| "No location fix" | Indoors, GPS off, or location off | Go near a window, turn Location on |
| Updates stop when the screen is off | Funtouch battery limits | Do section 4 completely |
| Photo or audio arrives even after I cancelled | Pico not yet using the cancel window | Use the cancel code in `docs/PICO_INTEGRATION.md` |

## 6. Honest weak points (for the report)

* **Phone battery:** a wake lock plus GPS every few minutes for 2 hours drains the battery noticeably.
* **BLE range** is about 10 m, less through a body or a backpack. If the phone is out of range the app cannot start tracking (the Pico keeps retrying for about 2 minutes).
* **Hotspot dependency:** both boards upload over the phone's hotspot. No hotspot or no data means no photo/audio.
* **Android background limits:** manufacturers (Vivo/iQOO) may stop background apps despite the settings. Only a foreground service plus the steps in section 4 mitigate this.
* **Indoor GPS** is poor; the app falls back to network location or the last known position and labels old positions.
* **Cancel only covers the app and the optional Pico delay:** without the Pico cancel window, photo and audio are sent immediately.
* **Pairing PIN, not full Bluetooth bonding:** protects against fake triggers, but the PIN sits in a file on the Pico and an encrypted store on the phone. Bluetooth traffic itself is not encrypted.
* **Telegram bot token on the Pico** (existing code) is stored in plain text on the board.
* **Android only.** iPhone cannot run this design (no sideloading, strict background rules).
* The Android app was built from source in the cloud and tested on one phone model only.

## 7. Revoke leaked tokens
If a bot token ever appears in a chat, a screenshot or GitHub, open Telegram > BotFather > `/revoke` and put the new token in the app Settings and the Pico/ESP32 code.
