# Two-Phone Real Testing Guide (Zero-Cost Call Assistant)

Use two physical Android 10+ devices (**Phone A** = Caller, **Phone B** = Receiver running JARVIS) to verify both the **Closest Free Functional Alternative (Direct P2P VoIP)** and the **Experimental Speakerphone Cellular PoC**, plus optional **Linux Bluetooth HFP Companion**.

---

## Pre-Test Setup (Both Modes)
1. Install the JARVIS debug APK on **Phone B** (and on **Phone A** for Direct P2P mode).
2. On **Phone B**:
   - Open JARVIS → **Settings** → add your single free **Google AI Studio Gemini API key** (no billing needed).
   - Open **Calls** tab → **Dashboard**:
     - Turn **Call Assistant** **ON**.
     - Verify **Strict free-tier models only** is **ON**.
     - Set **Auto-answer delay** (e.g., `8s`).
     - Tap **Run Health Check** and confirm Microphone + Internet are `OK`.
   - Open **Calls → Teach JARVIS** and add/load rules (e.g., Recruiter rule, Emergency rule, Delivery rule).

---

## Test 1 — Direct P2P VoIP (Verified Full-Duplex Zero-Cost Audio + Takeover)
1. Connect Phone A and Phone B to the same Wi-Fi network (or enable Phone B's mobile hotspot and connect Phone A to it).
2. On **Phone B**: go to **Calls → Test & P2P → 1. Direct P2P Call** and tap **Start Phone B Receiver**. Note the displayed **Local IP:Port** (or NSD discovery name).
3. On **Phone A**: go to **Calls → Test & P2P → 1. Direct P2P Call** → tap **Find Phones** (or type Phone B's IP & Port) → tap **Call Phone B (P2P)**.
4. Observe on **Phone B**:
   - Incoming P2P call enters `DELAY_WAITING` for your configured delay, then auto-answers.
   - Phone A immediately hears JARVIS's mandatory AI disclosure & consent statement.
   - Speak from Phone A (e.g., *"Hi, I'm Priya from TechCorp recruiting for an Android engineer role"*) and interrupt mid-sentence to verify barge-in.
   - Watch Phone B's **Live Call Monitoring** screen update transcript, category (`Recruitment`), urgency (`High`), and captured details (`company`).
   - On Phone B, type `"Ask them what the salary range is"` in **Guide JARVIS live** and tap **Send** → confirm Phone A hears JARVIS ask naturally.
   - Tap **Take Over** on Phone B → verify Gemini disconnects and Phone A & Phone B converse live directly.
   - Tap **End** → verify **Calls → History** shows the structured summary & post-call actions.

---

## Test 2 — Experimental Speakerphone Cellular PoC (Approach B Hardware Check)
1. On **Phone B**, go to **Calls → Test & P2P → 2. Experimental Speakerphone Cellular PoC**:
   - Tap **Grant Call Permissions** (`RECORD_AUDIO`, `READ_PHONE_STATE`, `ANSWER_PHONE_CALLS`, `READ_CONTACTS`).
   - Optionally tap **Set Screening Role** to test `JarvisCallScreeningService` (`ROLE_CALL_SCREENING`) pre-ring blocking.
   - Turn **Enable Cellular Speakerphone PoC** **ON** (after reading the hardware limitation warning).
   - Ensure headphones/Bluetooth are disconnected.
2. Call Phone B's SIM number from **Phone A** over the cellular network (Jio/Airtel/Vi/BSNL).
3. Wait for the configured delay (`8s`) — verify whether `TelecomManager.acceptRingingCall()` answers Phone B and switches to loudspeaker.
4. Speak from Phone A and monitor Phone B's **Hardware Diagnostic Card**:
   - Check `HAL Capture: X% non-zero`: if `0%`, your phone's Android Audio HAL silences third-party `AudioRecord` during `MODE_IN_CALL`.
   - Listen on **Phone A**: mark **Phone A heard AI: Yes/No** honestly to record whether modem uplink AEC suppressed JARVIS's loudspeaker output.
   - Test across `AudioSource` (`VOICE_RECOGNITION`, `MIC`, `VOICE_COMMUNICATION`), `AudioUsage` (`VOICE_COMMUNICATION`, `ASSISTANT`, `MEDIA`), and locked-screen behavior.

---

## Test 3 — Optional Linux Bluetooth HFP Companion (Approach A)
1. On a Linux PC with BlueZ 5 + PipeWire: see [companion/bluetooth-hfp/README.md](../companion/bluetooth-hfp/README.md).
2. Pair Phone B with the Linux PC over Bluetooth.
3. Run `GEMINI_API_KEY=... python3 jarvis_hfp_companion.py --delay 5`.
4. Call Phone B's SIM from Phone A and verify bidirectional cellular SCO (`mSBC`/`CVSD`) conversation with Gemini Live.
