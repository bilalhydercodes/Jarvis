# JARVIS Optional Bluetooth HFP Companion (Linux / BlueZ + PipeWire)

> **Important:** This is an **optional companion alternative** for Linux PCs / laptops / Raspberry Pi — NOT the primary standalone Android solution. Standard unrooted Android phones only implement the HFP Audio Gateway (`AG`) role and hide `BluetoothHeadsetClient` (`@SystemApi`), so an Android phone cannot act as its own Bluetooth HFP Hands-Free (`HF`) unit.

## How It Works (₹0 Cost)
1. Your Android phone remains unmodified on its normal SIM card (Jio, Airtel, Vi, BSNL).
2. A free Linux computer runs **BlueZ** + **PipeWire** acting as a Bluetooth **HFP Hands-Free (`HF`)** unit (`UUID 0000111E`).
3. When Phone A calls Phone B (your Android phone), Phone B sends `RING` + `+CLIP` over Bluetooth RFCOMM.
4. After your configured `--delay`, the companion answers with `ATA`, opens the **mSBC (16 kHz)** or **CVSD (8 kHz)** bidirectional SCO audio stream in PipeWire, and bridges it directly with **Gemini Live** using your single free AI Studio API key.
5. Returning audio to Phone B's earpiece/speaker (Owner Takeover) is done natively on Phone B's call screen by switching the Bluetooth audio button back to **Phone** or **Speaker**.

## Requirements
- Linux with BlueZ 5 + PipeWire + WirePlumber (`bluez5.msbc-support = true` recommended for 16 kHz wideband audio)
- `pipewire-pulse` / `pulseaudio-utils` (`pactl`, `parec`, `pacat`)
- Python 3.10+, `python3-dbus`, `python3-gi`, and `pip install -r requirements.txt`

## Usage
```bash
# 1. Verify PipeWire tools and paired Bluetooth HFP audio nodes
python3 jarvis_hfp_companion.py --check

# 2. Run unit tests (works on Linux/Windows/macOS without Bluetooth hardware)
python3 -m unittest test_companion.py

# 3. Start BlueZ HFP HF daemon (with 5-second auto-answer delay)
export GEMINI_API_KEY="your-free-ai-studio-key"
python3 jarvis_hfp_companion.py --delay 5
```
