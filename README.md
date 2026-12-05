# LiFi V2 Open Controller (`lithe-v2-android-app`)

**Android controller, multi-room AirPlay 2 phone-audio caster, and AES67 Push-to-Talk intercom for speakers running `lithe-v2-open-firmware`.**

> [!WARNING]
> **OPEN FIRMWARE ONLY — NOT COMPATIBLE WITH STOCK FIRMWARE**
>
> This Android application is built specifically for speakers flashed with **`lithe-v2-open-firmware`**. It uses pinned TLS 1.3 REST endpoints (`:8443`), `_lithe-speaker._tcp.local.` discovery, native `shairport-sync` AirPlay 2 endpoints, and AES67 (`:5004`). **It will not control factory stock Lithe Audio firmware.**

> [!CAUTION]
> **DISCLAIMER & FEATURE NOTICE**
> - **At Your Own Risk / No Warranty:** Community open-source software; provided as-is with zero liability.
> - **Google Cast DOES NOT WORK:** Google Cast is unsupported in `lithe-v2-open-firmware` and disabled in this app. Audio casting from your phone uses **AirPlay 2 / ALAC streaming** via Android's `AudioPlaybackCapture` API (Android 10+).

---

## Ecosystem & Requirements (Read First!)

- **Required Firmware (Prerequisite):** You **must** flash **`lithe-v2-open-firmware`** (https://github.com/anonyplus/lithe-v2-open-firmware) onto your **Lithe Audio V2 Multi-Room Wi-Fi Ceiling Speakers** before using this app (not compatible with stock firmware, V1, or V3 speakers).
- **Recommended Smart Home Companion:** **Home Assistant Integration (`lithe-v2-homeassistant`)** — https://github.com/anonyplus/lithe-v2-homeassistant

**Why this app & open ecosystem are recommended:** This app was built together with the open firmware to **overcome the Wi-Fi and control connection issues** of the legacy vendor stack, **enable true AirPlay 2 casting from Android devices**, and provide the **best multi-room experience** over Wi-Fi. In the future, once USB/wired Ethernet hardware is traced and soldered onto the speaker board, **wired USB/Ethernet over AES67 will deliver the best possible multi-room experience**.

---

## How the App Manages Your Speakers

Instead of relying on vendor cloud accounts or legacy cleartext discovery, `lithe-v2-android-app` talks directly over your LAN to every speaker running `lithe-v2-open-firmware`:

1. **Zero-Conf Discovery & Pinned TLS 1.3 Pairing (`MdnsDiscoveryManager`, `HapPairingSession`):**
   - Automatically discovers speakers via `_lithe-speaker._tcp.local.` and `_airplay._tcp.local.`.
   - Pins each speaker's ECDSA P-256 certificate fingerprint (Trust-On-First-Use) and pairs with its **8-digit Management PIN** (factory default on fresh/reset units: **`12345678`**).
   - Tokens are stored locally on your phone; you never need an external cloud login.
2. **Multi-Room Phone Audio Casting (`CastService`, `PlaybackCaptureSource`, `NtpTimingServer`):**
   - Captures internal Android media audio (Android 10+ / API 29+) and encodes/streams **AirPlay 2 / ALAC** in sync to one or multiple speakers simultaneously, with a unified **Group Volume** controller plus per-room sliders.
3. **Multi-Room Push-to-Talk Intercom (`Aes67PttStreamer`, `VoiceGate`):**
   - Low-latency live microphone broadcast over **AES67 RTP (`0.0.0.0:5004`)** to all speakers or custom-selected target rooms.
4. **Full Hardware & DSP Controls (`ControlsTab.kt`):**
   - **Audio & EQ:** Hardware master volume & dual-mono/linked channel balance, Bass, Treble, Loudness, Low Latency mode, and Mute.
   - **Night Mode:** Toggles speaker LED shutoff cleanly across the REST API and MCU.
   - **Input Toggles & Security:** Enable/disable AirPlay, Bluetooth (including Bluetooth pairing toggle & PIN), AUX inputs, and AirPlay passwords.
   - **Admin Mode & SSH:** Set/unlock the speaker's **Admin Password**, toggle on-device **SSH (`dropbear :22`)**, rotate the 8-digit Management PIN, rename rooms, update Wi-Fi / `Lithe-Setup-XXXX` onboarding, or trigger Software Reset / Reboot / 10s Factory Reset.
5. **Android Quick Settings Tile (`CastQuickTileService` & `QuickPickerActivity`):**
   - Pin a Quick Settings tile to your Android notification shade to start/stop casting or switch rooms in two taps.

---

## Build Requirements & Instructions

- **Android Studio / Gradle:** Targets Android SDK 35 (`compileSdk = 35`, `minSdk = 29`, `applicationId = com.homeinfra.airplay2caster`).
- Create a `local.properties` file pointing `sdk.dir` to your local Android SDK installation (excluded from git), then build a debug APK:

```bash
./gradlew assembleDebug
```

On Windows PowerShell:

```powershell
.\gradlew.bat assembleDebug
```

Install the generated APK (`app/build/outputs/apk/debug/app-debug.apk`) via ADB or directly on Android 10+ devices.
