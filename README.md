# Quest PS5 Remote XR

> 🇪🇸 **[Leer esta guía en Español (README.es.md)](README.es.md)**

Native, from-scratch **PlayStation 5 Remote Play** client for **Meta Quest 3** (and Quest 2 / Quest Pro / Quest 3S), featuring an immersive **OpenXR 3D Curved Cinema**, adjustable **Mixed Reality Passthrough**, zero-copy hardware **1080p60 H.265 (HEVC)** decoding with Meta compositor super-sampling & sharpening, native **Quest Touch Plus** controls, and **Bluetooth DualSense** support.

---

## Features

- **Native OpenXR 3D Curved Cinema**: Zero-copy `MediaCodec` video directly onto an `XrCompositionLayerCylinderKHR` curved screen (with flat mode toggle, adjustable size ~70"–250", and curvature 0–100%).
- **Meta Compositor Sharpening & Super-Sampling**: Uses `XR_FB_composition_layer_settings` (`QUALITY_SUPER_SAMPLING` + `QUALITY_SHARPENING`) for crisp 1080p visuals and text on Quest 3 optics.
- **Mixed Reality Passthrough Dimming**: Live `XR_FB_passthrough` opacity control (0% pitch-black theater to 100% full room visibility).
- **Full PS5 Remote Play Protocol (Built from Scratch)**: Pure-Kotlin implementation of UDP 9302 discovery & Rest-Mode Wakeup, TCP 9295 registration & control, secp256k1 ECDH, Takion v12 encrypted UDP streaming, Cauchy Reed-Solomon FEC erasure recovery, and Opus 48 kHz low-latency stereo audio.
- **Dual Input Support**: Play directly with **Meta Quest 3 Touch Plus controllers** (with laser-pointer 3D HUD & stereo rumble) and/or a **Bluetooth-paired PS5 DualSense** simultaneously.
- **Bilingual UI (English & Spanish)**: Automatically follows your Quest language and includes an instant **`EN / ES`** toggle inside both the 3D Launcher and 2D Settings.
- **Privacy First**: Zero hardcoded PSN credentials, zero telemetry, and zero third-party relay servers — your pairing keys stay strictly in local app storage on your headset.

---

## 1. Prerequisites

### On your PlayStation 5
1. Connect your PS5 to the **same local network (LAN)** as your Meta Quest 3 (**wired Ethernet** on the PS5 + **5 GHz / Wi-Fi 6** on Quest 3 is strongly recommended).
2. Enable Remote Play:
   - Go to **Settings > System > Remote Play** and turn ON **Enable Remote Play**.
3. *(Optional, to wake PS5 from Rest Mode)*:
   - Go to **Settings > System > Power Saving > Features Available in Rest Mode**.
   - Enable **Stay Connected to the Internet** and **Enable Turning On PS5 from Network**.

### On your Meta Quest 3
1. Enable **Developer Mode** in the Meta Horizon mobile app (Settings > Devices > Headset Settings > Developer Mode).
2. Connect the Quest 3 to your PC via USB-C and accept the **"Allow USB debugging"** prompt inside the headset.

---

## 2. How to Get the Required Pairing Parameters

You only need **3 parameters once** to pair your PS5 locally:

| Parameter | Where to get it |
| :--- | :--- |
| **1. PS5 Local IP Address** | Automatically detected by **Scan LAN for PS5** (UDP 9302), or check manually on PS5: **Settings > Network > Connection Status > View Connection Status > IP Address** (e.g. `192.168.1.100`). |
| **2. PSN Account ID** | Your 64-bit PlayStation Network Account ID (**NOT** your email address and **NOT** your password). See detailed instructions below. |
| **3. 8-Digit Pairing PIN** | On PS5 go to **Settings > System > Remote Play > Link Device**. Keep this screen open until pairing finishes! |

### How to Safely Obtain Your PSN Account ID

Sony's local Remote Play registration protocol (`POST /sie/ps5/rp/sess/rgst`) requires your **8-byte PSN Account ID** so the PS5 knows which user profile to authorize. **Never give your PSN password to untrusted websites.**

This app natively accepts **all three standard formats** (no manual conversion required):
- **64-bit unsigned decimal** (e.g. `1234567890123456789`)
- **16-character hexadecimal** (e.g. `0102030405060708` or `0x0102030405060708`)
- **Base64** (8 encoded bytes, e.g. `AQIDBAUGBwg=`)

#### Option A — Public Username Lookup (No Password Needed)
1. Open a public PSN Account ID lookup tool such as [https://psn.flipscreen.games/](https://psn.flipscreen.games/) in your browser.
2. Enter **only your public PSN Online ID (username)** — never your email or password.
3. Copy either the **Encoded ID (Base64)** or the **Account ID (decimal)** shown for your profile.

#### Option B — Direct From Official PlayStation Website (Zero Third-Party Sites)
1. Sign in to [https://www.playstation.com](https://www.playstation.com) in your desktop browser.
2. Open **Browser Developer Tools** (`F12`) > **Network** tab and refresh your profile page.
3. Inspect any `api.playstation.com` / `my.playstation.com` JSON response containing `"accountId"` — copy that numeric string (typically 18–19 digits).

> **Security Note:** This repository contains **no default PSN Account ID**. When you enter your Account ID and PIN in the app, the PS5 returns local pairing keys (`PS5-RegistKey` and `RP-Key`) that are saved **only in private `SharedPreferences` on your Quest 3**. Never commit or screenshot your Account ID or pairing keys in public issues or forks.

---

## 3. How to Build & Install on Meta Quest 3

### Option A — Install a Prebuilt APK (Fastest)
If you downloaded a compiled `.apk` from [GitHub Releases](https://github.com/ConeCafe/quest-ps5-remote/releases):

1. Install [Android Platform Tools (`adb`)](https://developer.android.com/tools/releases/platform-tools).
2. Connect your Quest 3 via USB and run:
   ```bash
   adb devices
   adb install -r QuestPS5RemoteXR.apk
   ```

### Option B — Build From Source

#### Build Requirements
- **JDK 17** (e.g. Eclipse Temurin 17)
- **Android SDK** (`compileSdk 34`, `build-tools 34.0.0`, `platform-tools`)
- **Android NDK** `26.3.11579264`
- **CMake** `3.22.1`

#### Steps

1. Clone the repository:
   ```bash
   git clone https://github.com/ConeCafe/quest-ps5-remote.git
   cd quest-ps5-remote
   ```
2. Set `ANDROID_HOME` (or create a `local.properties` file pointing to your Android SDK, e.g. `sdk.dir=/path/to/Android/Sdk` — ignored by Git).
3. Run unit tests and build the APK:
   - **macOS / Linux:**
     ```bash
     ./gradlew testDebugUnitTest assembleDebug
     ```
   - **Windows (PowerShell):**
     ```powershell
     .\gradlew.bat testDebugUnitTest assembleDebug
     ```
4. Install onto your connected Meta Quest 3:
   ```bash
   adb install -r app/build/outputs/apk/debug/app-debug.apk
   ```

---

## 4. First-Time Setup Inside Meta Quest 3

1. Put on your Quest 3 and open **App Library > Unknown Sources > Quest PS5 Remote XR**.
2. The app launches into the **3D OpenXR Launcher** (you can switch between **EN / ES** at the top-right corner anytime).
3. Aim your Quest controller and pull the trigger on **Pair PS5 (Enter PIN)** (or **Pair / 2D Settings**).
4. On your PS5, open **Settings > System > Remote Play > Link Device** to display the 8-digit PIN.
5. In Quest 3, press **Pair New PS5 (PIN)** (or tap **Pair** next to your auto-discovered PS5), enter:
   - Your **PS5 IP Address**
   - Your **PSN Account ID**
   - The **8-digit PIN** shown on your PS5
6. Press **Pair**. Once the log shows `Pairing OK`, tap **3D Cinema** (top-right) to return to the OpenXR theater.
7. Pull the trigger on **CONNECT IN 3D CINEMA** and play!

---

## 5. Controls

### Meta Quest 3 Touch Plus Controllers

| Quest 3 Touch Plus | PlayStation 5 (DualSense) |
| :--- | :--- |
| **A / B / X / Y** | **✕ (Cross) / ○ (Circle) / □ (Square) / △ (Triangle)** |
| **Left / Right Stick** | **Left / Right Analog Stick** |
| **Stick Click (L / R)** | **L3 / R3** |
| **Left / Right Grip** | **L1 / R1** |
| **Left / Right Trigger** | **L2 / R2** (analog) |
| **Hold Menu (≡) + Move Either Stick** | **D-Pad (↑ ↓ ← →)** |
| **Short Tap Menu (≡)** | **Touchpad Click** (Map / Inventory) |
| **Hold Menu (≡) ≥ 0.4s** | **Options** (Pause) |
| **Left Grip + Right Grip + Menu (≡)** | **Toggle 3D Cinema HUD** (Size, Curve, Passthrough, PS Button, Vibration ON/OFF, Disconnect) |

### Bluetooth DualSense Controller
Pair your DualSense directly in **Meta Quest Settings > Devices > Bluetooth** — it works natively alongside Quest Touch Plus, including touchpad clicks/touches and stereo rumble. Press **`L1 + R1 + Options`** on DualSense to toggle the HUD.

---

## 6. Video Quality Presets & Recommendations

- **Default**: `1080p · 60 FPS · H.265 Ultra (35 Mbps)` — sharp image with low latency on 5 GHz / Wi-Fi 6 networks.
- **If you see stuttering on crowded Wi-Fi**: switch to `1080p · 60 FPS · H.265 High (25 Mbps)` or `720p · 60 FPS · H.265 (12 Mbps)`.
- **Maximum quality (Wi-Fi 6 / 6E + Ethernet PS5)**: `1080p · 60 FPS · H.265 Max (50 Mbps)`.
- **H.265 HDR (experimental)**: Meta Quest OpenXR Android Surface swapchains are SDR, so HDR output may appear washed out unless your PS5 HDR settings are disabled. Standard **H.265 SDR** is recommended.

---

## 7. Architecture Overview

- `app/src/main/cpp/xr_cinema.cpp` — Native C++17 OpenXR engine (`XR_KHR_android_surface_swapchain`, `XR_KHR_composition_layer_cylinder`, `XR_FB_passthrough`, `XR_FB_composition_layer_image_layout`, `XR_FB_composition_layer_settings`, Touch Plus action bindings, stereo haptics with 350 ms safety watchdog).
- `app/src/main/java/com/questps5/remote/protocol/` — Pure-Kotlin PS5 Remote Play stack (`Ps5Discovery`, `Ps5Registration`, `Ps5CtrlClient`, `Secp256k1Ecdh`, `RpCrypt`, `GkCrypt`, `ProtoWire`, `TakionTransport`, `CauchyFec`, `VideoFrameAssembler`, `AudioJitterBuffer`, `ControllerState`, `Ps5Session`).
- `app/src/main/java/com/questps5/remote/media/` — Hardware `MediaCodec` low-latency video decoder, Opus `AudioTrack` player, and stereo rumble `HapticsEngine`.
- `app/src/main/java/com/questps5/remote/xr/` & `ui/` — JNI bridge, 3D laser-pointer HUD renderer, bilingual EN/ES UI (`res/values` + `res/values-es`).

---

## Acknowledgments & Credits

All Kotlin and C++17 source code in this repository was written from scratch, without copying source files from external applications. However, building an open-source PS5 Remote Play & OpenXR client would not have been possible without the protocol research, specifications, and open-source libraries created by the following projects and authors:

- **[Chiaki](https://git.sr.ht/~thestr4ng3r/chiaki)** (by Florian Märkl / `thestr4ng3r`) and **[chiaki-ng](https://github.com/streetpea/chiaki-ng)** (by `streetpea` and contributors) — Huge thanks for their foundational open-source reverse-engineering and documentation of the PlayStation 4/5 Remote Play protocol (discovery, registration, Takion v12 framing, Protobuf schemas, encryption flow, and DualSense feedback formats).
- **James S. Plank / [Jerasure](https://github.com/tsuraan/Jerasure)** — Reference literature for original Cauchy Reed-Solomon erasure coding over $\text{GF}(2^8)$.
- **[Khronos Group — OpenXR & OpenXR Loader for Android](https://github.com/KhronosGroup/OpenXR-SDK-Source)** (Apache 2.0) — OpenXR 1.1 loader (`org.khronos.openxr:openxr_loader_for_android`) and `XR_KHR_android_surface_swapchain` / `XR_KHR_composition_layer_cylinder` specifications.
- **Meta Platforms (Meta Quest OpenXR Extensions)** — Specifications for `XR_FB_passthrough`, `XR_FB_composition_layer_image_layout`, and `XR_FB_composition_layer_settings`.
- **AndroidX (`core-ktx`, `appcompat`)** (Google, Apache 2.0), **[Kotlinx Coroutines](https://github.com/Kotlin/kotlinx.coroutines)** (JetBrains, Apache 2.0), and **[JUnit 4](https://junit.org/junit4/)** (EPL 1.0).

---

## License

Released under the [MIT License](LICENSE). PlayStation, PS5, DualSense, and Meta Quest are trademarks of their respective owners. This project is an independent open-source implementation and is not affiliated with Sony Interactive Entertainment or Meta Platforms.
