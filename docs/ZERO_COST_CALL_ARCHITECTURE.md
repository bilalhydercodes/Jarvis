# JARVIS — Zero-Cost Call Assistant Architecture & Research Report

> **Non-Negotiable Constraint:** ₹0 additional cost to both developer and user. Requires only an Android 10+ phone, an existing SIM card, internet connectivity, and one free Google AI Studio Gemini API key. No paid telephony providers (Plivo/Exotel/Twilio), no virtual phone numbers, no paid servers, no root access, and no Android security bypasses.

---

## 1. Comparative Research Matrix: Approaches A, B, and C

| Approach | Mechanism Tested | Standalone Android? | Cellular Audio Quality & Uplink | OS / OEM Compatibility | Battery & Reliability | Verdict |
|---|---|---|---|---|---|---|
| **Approach A1: Android-Only Bluetooth HFP** | `BluetoothHeadsetClient` (`HFP Client`) | Attempted on 1–2 phones | N/A | Disabled in consumer phone AOSP builds (`@hide` `@SystemApi`, Automotive-only); single phone cannot pair HFP to itself | N/A | **Fails** (blocked by Android SDK/profile roles) |
| **Approach A2: Linux Bluetooth HFP Companion** (`companion/bluetooth-hfp/`) | Linux BlueZ 5 (`Profile1` `0000111e`) + PipeWire (`parec`/`pacat`) + Gemini Live | **No** (optional Linux PC/RPi companion) | **True bidirectional cellular SCO** (`mSBC` 16 kHz / `CVSD` 8 kHz) | Works with any standard unmodified Android phone (Phone acts as HFP Audio Gateway) | Moderate BT + Wi-Fi; high reliability for real SIM calls | **Works** (optional companion alternative only) |
| **Approach B: On-Device Speakerphone Acoustic PoC** (`call/cellular/SpeakerphoneCallBridge.kt`) | `TelecomManager.acceptRingingCall` + Loudspeaker + `AudioRecord` + SpeexDSP AEC + `AudioTrack` | **Yes** (single Android phone) | **Heavily constrained**: Android 10+ concurrent capture often zeroes `AudioRecord` during `MODE_IN_CALL`, and modem uplink AEC suppresses local speaker output | Varies sharply by OEM/HAL (Pixel, Samsung, Xiaomi, OnePlus, Oppo, Vivo); fails when headsets are connected | High CPU/audio + screen/speaker drain; unreliable across OEMs | **Experimental PoC** (hardware-blocked on many Android 10–16 HALs; instrument & verify on target phones) |
| **Approach C: Manufacturer Call Assistant APIs** | Samsung Bixby Text Call, Google Pixel Call Screen, Xiaomi HyperOS, OnePlus OxygenOS, Oppo ColorOS, Vivo FuntouchOS/OriginOS | Evaluated | Proprietary OEM systems only | **Zero** third-party developer SDKs or public audio hooks on any of the 6 OEMs | N/A | **Unavailable** to third-party apps |
| **Closest Genuine Zero-Cost Standalone Alternative: Direct P2P VoIP + Pre-Ring Screening** | `DirectP2pCallTransport` (NSD mDNS + TCP 16 kHz PCM + STUN) + `JarvisCallScreeningService` (`ROLE_CALL_SCREENING`) | **Yes** (two Android phones on Wi-Fi/Hotspot/LAN, plus 1-phone simulator) | **Full-duplex 16 kHz PCM**, barge-in, SpeexDSP AEC, **verified real Takeover** | Standard Android 10–16 (`minSdk 29` to `targetSdk 36`) | Low idle drain; high reliability | **Recommended Standalone Free Path** |

---

## 2. Detailed Findings by Approach

### 2.1 Approach A — Bluetooth HFP (Reference: PipeWire, `efekurucay/callscoot`, `PavelTarlev1/handsfree-linux`)
- **HFP Roles:** Cellular phones act as the **Audio Gateway (`AG`, `BluetoothHeadset`)**, while headsets/car kits act as the **Hands-Free Unit (`HF`, `BluetoothHeadsetClient`)**.
- **Why Android-Only Fails:**
  1. One phone cannot act as both `AG` and `HF` to itself over Bluetooth.
  2. Even across two Android devices, `BluetoothHeadsetClient` (`BluetoothProfile.HEADSET_CLIENT`) is `@hide` (`@SystemApi`) and compiled out of standard phone builds (reserved for Android Automotive head units / system-signed apps).
- **Working Optional Companion (`companion/bluetooth-hfp/`):**
  - Uses BlueZ D-Bus `org.bluez.Profile1` (`UUID 0000111e-0000-1000-8000-00805f9b34fb`) to accept RFCOMM connections from the Android phone, negotiates `mSBC` (16 kHz wideband) or `CVSD` (8 kHz narrowband) via `AT+BAC=1,2` / `+BCS`, detects incoming calls via `RING` / `+CLIP` / `+CIEV`, answers with `ATA` after `--delay`, and bridges PipeWire (`parec`/`pacat`) directly to **Gemini Live** (free-tier only).
  - Inspected against PipeWire (`spa/plugins/bluez5`), `callscoot`, and `handsfree-linux`: treated strictly as an optional Linux companion alternative while keeping standalone Android as primary.

### 2.2 Approach B — On-Device Acoustic Processing (`SpeakerphoneCallBridge.kt`)
- **Public APIs Used:**
  - `TelecomManager.acceptRingingCall()` (`ANSWER_PHONE_CALLS`) and `endCall()`
  - `AudioManager.setCommunicationDevice(TYPE_BUILTIN_SPEAKER)` (API 31+) / `isSpeakerphoneOn` (API 29–30)
  - `AudioRecord` probing `VOICE_RECOGNITION`, `MIC`, and `VOICE_COMMUNICATION`
  - Existing native **SpeexDSP `EchoCanceller`** (`app/src/main/cpp/aec_jni.c`) subtracting `AudioTrack` output from mic input
  - `AudioTrack` probing `USAGE_VOICE_COMMUNICATION`, `USAGE_ASSISTANT`, and `USAGE_MEDIA`
- **Hard Android 10–16 Technical Blockers:**
  1. `MediaRecorder.AudioSource.VOICE_CALL` / `VOICE_UPLINK` / `VOICE_DOWNLINK` require signature/system `CAPTURE_AUDIO_OUTPUT`.
  2. `AudioPlaybackCapture` excludes `USAGE_VOICE_COMMUNICATION` and cellular calls.
  3. Android 10+ Concurrent Capture Policy & OEM Audio HALs frequently silence third-party `AudioRecord` buffers (`0x00` PCM frames) during `MODE_IN_CALL`.
  4. `AudioTrack` plays only to the local speaker; modem uplink hardware AEC frequently cancels AP speaker playback so the remote caller (Phone A) hears faint audio or nothing.
- **Instrumentation:** Every PoC run records a non-PII **`HardwareTestReport`** (`nonZeroCaptureRatio`, `maxRawMicRms`, `maxCleanedMicRms`, detected HAL blocker, and manual two-phone verification fields) so results are measured honestly rather than assumed.

### 2.3 Approach C — Manufacturer Integrations (Samsung, Google Pixel, Xiaomi, OnePlus, Oppo, Vivo)
- **Samsung Bixby Text Call**, **Google Pixel Call Screen**, **Xiaomi HyperOS/MIUI AI Call Assistant (`com.xiaomi.aiasst.service`)**, **Oppo ODialer / ColorOS AI Call Summary**, **OnePlus OxygenOS AI Call Assistant**, and **Vivo FuntouchOS / OriginOS AI Call Assistant** are all closed, platform-signed services with **zero public third-party APIs** for live cellular call audio.
- Standard Android exposes only `CallScreeningService` (`ROLE_CALL_SCREENING`, pre-ring caller number allow/silence/reject — zero audio) and `InCallService` (`ROLE_DIALER`, call-state UI only — zero audio).

---

## 3. Strict Free-Tier Gemini & Security Guarantees
- **`FreeTierPolicy` & `QuotaCircuitBreaker` (`data/FreeTierPolicy.kt`):**
  - Strictly permits free-tier Flash/Hydrogen/Live-Flash models (`gemini-3.1-flash-live-preview`, `gemini-live-2.5-flash`, `gemini-2.5-flash`, `gemini-4-live`, `gemini-4-hydrogen`); blocks paid-only models (`pro`, `ultra`, `argon`, `neon`, `carbon`, `extended-thinking`, `translate`).
  - Immediately halts AI processing on `429` / `RESOURCE_EXHAUSTED` / billing errors and switches to offline local `TextToSpeech` fallback without retry storms or charges.
- **Untrusted Caller Isolation (`call/security/CallSafetyGuard.kt`, `CallToolsSchema.kt`):**
  - Caller speech runs in an isolated Gemini Live session with zero access to `ToolRunner`, `Capabilities`, `MemoryStore`, `WhatsApp`, `SMS`, `Calendar`, or `ControlService`.
  - Enforces explicit AI disclosure & caller consent at the start of every call, redacts OTP/PIN/card digits, and blocks unauthorized commitments.
  - Raw audio recording and verbatim transcript retention are **OFF by default**.
