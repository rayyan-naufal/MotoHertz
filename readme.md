# MotoHertz (`v1.0.0`)

Lightweight, low-heat, offline-first Android motorcycle intercom built for **rider–pillion duos** and **up to 6-rider touring groups** with phones locked in a jacket pocket or handlebar mount and **TWS Bluetooth earbuds**.

## Highlights (`v1.0.0`)
- **4-Transport Smart Auto-Failover**: Seamless prioritized switching across **Wi-Fi Direct (P2P UDP)**, **LAN / Hotspot UDP** (with passive mDNS/NSD + UDP Nearby Room Radar), **Bluetooth Classic RFCOMM**, and optional **Internet WebSocket Relay** (`wss://`) — with zero-cellular-leak local socket binding, PIN-authenticated room admission, and anti-flap failover hysteresis.
- **Up to 6-Rider Full-Duplex Audio Engine**: Pure-Kotlin **IMA-ADPCM** codec (16 kHz mono, 20 ms self-contained frames, packet-loss resilient, zero NDK bloat), per-peer adaptive jitter buffers, soft-clipping 5-stream PCM mixer, high-pass **Wind Noise Filter** (`Off` / `City` / `Highway` / `Storm`), adaptive **VOX** noise gate with strict DTX silence suppression, and synthesized **Earcon** audio cues.
- **Stealth OLED Jetpack Compose Cockpit**: Pure `#000000` AMOLED canvas, 3-step onboarding with callsign/helmet badge + OEM battery survival guide, **Pre-Ride Lobby** (1-tap Quick Reconnect, Nearby Rooms preview, offline Solo Mic & TWS Loopback Test), adaptive **Active Room** (Solo Waiting / Duo Hero / 2-column Group Grid + Nudge chime + Quick-Fix banners), **OLED Pocket Lock** (1.5 s hold-to-unlock with burn-in shift), and **Glove HUD** (`>=96 dp` high-contrast slabs).
- **Hands-Free Riding Controls**: **VOX**, **PTT** (touch orb or hardware **Volume Down** key, preserving Volume Up for riding audio), **Open Mic**, Bluetooth TWS `MediaSession` play/pause tap control, Quick Settings Tile, and phone-call auto-pause/resume.
- **Offline QR & Deep-Link Join**: High-contrast QR invite (`motohertz://v2?...` + legacy `motohertz://join?...` compatibility) scanned offline with ZXing and deferred Camera permission.

## Architecture Overview
- **`core/`**: `PacketProtocol` (v2 framed voice/control/telemetry/nudge/roster protocol with PIN authentication), `QrPayloadCodec`, `AudioCodec` + `ImaAdpcmCodec`.
- **`transport/`**: `LocalSocketBinder` (pins local UDP sockets strictly to Wi-Fi/P2P networks to prevent cellular data leaks), `WifiDirectTransport`, `LanUdpTransport`, `NearbyRoomDiscovery` (Lobby-scoped NSD + UDP beacon with strict `MulticastLock` release), `BluetoothRfcommTransport`, `WssRelayAdapter`, `ConnectionManager`.
- **`audio/`**: `AudioEngine` (0-allocation hot loops, `URGENT_AUDIO` priority, adaptive `AudioMixer`, `WindNoiseFilter`, adaptive `VoxGate`, `JitterBuffer`), `AudioRouteManager` (`Auto` / `BT TWS` / `Wired` / `Speaker` / `Earpiece`), `EarconPlayer`.
- **`service/`**: `IntercomService` (single-source-of-truth `IntercomController` StateFlows, foreground service lifecycle, `MediaSession` TWS button interception, `PowerGuard` thermal/WakeLock/WifiLock governor), `IntercomTileService`.
- **`ui/`**: `MainActivity` (`ComponentActivity` + Compose `MotoHertzApp`), `ui/theme/` (`MotoColors`, `MotoTypography`), `ui/components/` (draw-phase `VoxAudioMeterCanvas` & `HoldToUnlockRingCanvas`), `ui/screens/` (`OnboardingScreen`, `LobbyScreen`, `ActiveRoomScreen`, `RidingModeScreen`, `SettingsScreen`), `ui/sheets/` (`VoxCalibratorSheet`, `AudioOutputSheet`, `QrInviteSheet`, `DiagnosticsSheet`, `QuickFixExecutor`).

## Thermal & Battery Engineering
- **0 fps Static OLED Canvas**: Pure `#000000` backgrounds, zero `rememberInfiniteTransition` idle spinners, and strict draw-phase `Canvas` reads so 15 Hz audio metering causes **0 Compose recompositions per tick** (and drops to **0 Hz** whenever the calibrator/loopback UI is closed or the screen turns off).
- **Thermal Governor (`PowerGuard`)**: Event-driven battery temperature monitoring (`<40°C` Normal, `40–43°C` Warm chip, `>=43°C` automatic **Thermal Eco Mode** that releases `WifiLock`, enforces VOX/PTT DTX, and disables non-essential animations).
- **Zero Lock Leaks**: Guarded `PARTIAL_WAKE_LOCK` (active session only, 4-hour safety cap), conditional `WifiLock` (Wi-Fi/LAN transports only, released in Eco Mode & on stop), and Lobby-scoped `MulticastLock` (auto-released on pause/screen-off/session start).

## Build & Verification (Windows PowerShell)

Use Android Studio's bundled JBR (`JAVA_HOME` must point to JDK 17/21):

```powershell
$env:JAVA_HOME = 'C:\Program Files\Android\Android Studio\jbr'
.\gradlew.bat testDebugUnitTest lintDebug assembleDebug
```

Optional R8 shrinking verification:

```powershell
$env:JAVA_HOME = 'C:\Program Files\Android\Android Studio\jbr'
.\gradlew.bat assembleRelease
```

### Versioned APK Output
Every build names the APK automatically from `versionName` in `app/build.gradle.kts`:
- Sideloadable Debug APK: `app\build\outputs\apk\debug\MotoHertz-v1.0.0.apk`

## Field-Test Checklist (Samsung Galaxy S22 + Xiaomi Redmi Note 12)

### Pre-Ride OEM Battery Setup
- **Samsung Galaxy S22 (One UI)**:
  1. *Settings -> Apps -> MotoHertz -> Battery -> Unrestricted*
  2. *Device Care -> Battery -> Background usage limits -> Never sleeping apps -> Add MotoHertz*
- **Xiaomi Redmi Note 12 (MIUI / HyperOS)**:
  1. *App Info -> Enable Autostart*
  2. *Battery saver -> No restrictions*
  3. Lock **MotoHertz** in the Recents switcher for multi-hour rides

### Quick 5-Minute Bench & Road Check
1. **Onboarding & Permissions**: Launch fresh on both phones -> set Callsigns & Helmet Badges -> grant Microphone, Bluetooth, Nearby Wi-Fi, and Notifications -> confirm Battery Unrestricted.
2. **Solo Mic & TWS Loopback Test**: Connect TWS earbuds -> tap **Test** in Lobby -> speak & blow gently across mic -> drag VOX threshold bar and test **City / Highway** wind filter -> verify crisp loopback and `0` dropout beeps.
3. **Offline Room Join (QR & Nearby Radar)**: Host creates a room on Galaxy S22 -> verify room appears in Redmi Note 12's **Nearby Rooms** OR scan Host QR (grant Camera only when prompted) -> verify instant Duo Hero view, RTT pill, and bidirectional audio.
4. **Pocket Lock, Hardware Controls & Screen-Off Stability**: Enter **OLED Pocket Lock** -> verify stray taps & Back are blocked, **Volume Down** controls PTT/Mute while **Volume Up** adjusts volume, TWS tap toggles Mute/PTT, and hold **1.5 s** unlocks cleanly. Lock both screens for 10+ minutes and verify continuous audio & cool thermals.
5. **Failover & Phone Call Resume**: Toggle Wi-Fi off on one phone to verify automatic fallback to Bluetooth RFCOMM -> place a brief GSM call on one phone to verify `ON CALL` pill and automatic intercom resume when the call ends.
