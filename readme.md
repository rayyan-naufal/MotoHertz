# MotoHertz (`v0.2.0`)

Lightweight, low-heat, 100% local Android intercom app designed for **rider–pillion (*boncengan*)** touring with phones locked in a pocket or bag and **TWS Bluetooth earbuds**.

## Features (`v0.2.0` — Offline MVP + QR Join + Output Selector)
- **Offline QR Room Join**: Host displays a high-contrast QR (`Show QR`); Client scans (`Scan QR`) to auto-fill Room PIN, `CLIENT` role, and Bluetooth Host MAC (when available) — 100% offline via lightweight ZXing (no Play Services / ML Kit).
- **Audio Output Selector**: Switch live between **`Auto`** (`BT TWS → Wired/USB → Speaker → Earpiece`), **`BT TWS`**, **`Speaker`**, and **`Earpiece`** from the main screen or Settings.
- **Sound Cues (Beeps)**: Toggleable short tones for peer linked, dropped, mute/unmute, and PTT start/end.
- **Connection Indicators**: Live `TX`/`RX` pills, local & peer battery temperatures (°C), and linked/searching/dropped notification indicators.
- **Solo Mic Test (Loopback)**: Test microphone level, VOX gate, gain, HW DSP, and selected output speaker/TWS on one phone without any network radio.
- **100% Serverless / Offline**: Wi-Fi Direct (UDP) + Bluetooth Classic RFCOMM with configurable fallback priority (`Auto: Wi-Fi Direct → BT`, `Auto: BT → Wi-Fi Direct`, `Wi-Fi Direct Only`, `Bluetooth RFCOMM Only`) and anti-flap hysteresis (3 missed heartbeats failover, 15 s upgrade cooldown).
- **Voice Controls**: Push-to-Talk (**PTT**), **VOX** noise gate (configurable threshold & hangover timer + strict DTX silence suppression), and **Open Mic**.
- **TWS Bluetooth Optimization**: Configurable **Keep `MODE_IN_COMMUNICATION` Open** lock (prevents TWS switching beeps/dropouts) + `MediaSession` TWS tap control (toggles Mute or PTT latch while screen is off).
- **Screen-Off Reliability**: Foreground Service (`microphone|connectedDevice`), conditional `WifiLock`, `PARTIAL_WAKE_LOCK`, persistent notification actions, and full-screen **Pocket Lock** (1.5 s long-press unlock).
- **Pure-Kotlin IMA-ADPCM Codec**: 16 kHz mono, 20 ms self-contained frames (packet-loss resilient, zero NDK/CMake overhead, abstracted behind `AudioCodec` for future Opus support).
- **4-Digit Room PIN**: Defaults to `1234` (editable in Settings) to block stray nearby devices.

## Build & Test (Windows PowerShell)

Use Android Studio's JBR 21 (`JAVA_HOME` must point to JDK 17/21, not JDK 8):

```powershell
$env:JAVA_HOME = 'C:\Program Files\Android\Android Studio\jbr'
.\gradlew.bat testDebugUnitTest lintDebug assembleDebug
```

### Versioned APK Output
Every build automatically names the APK with `versionName`:
- Debug APK: `app\build\outputs\apk\debug\MotoHertz-v0.2.0.apk`

Bump `versionCode` and `versionName` in `app/build.gradle.kts` for every new release.

## Recommended Device Battery Settings (Screen-Off Touring)
- **Samsung Galaxy S22 (One UI)**:
  1. *Settings → Apps → MotoHertz → Battery → Unrestricted*
  2. *Device Care → Battery → Background usage limits → Never sleeping apps → Add MotoHertz*
- **Xiaomi Redmi Note 12 (MIUI / HyperOS)**:
  1. *App Info → Enable Autostart*
  2. *Battery saver → No restrictions*
  3. Lock MotoHertz in Recents if needed
