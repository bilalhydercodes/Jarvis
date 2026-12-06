"""PipeWire / PulseAudio HFP SCO audio discovery and 16 kHz PCM utilities."""

from __future__ import annotations

from array import array
import shutil
import subprocess
from dataclasses import dataclass
from typing import Optional


@dataclass
class PipeWireBluetoothDevices:
    source_name: Optional[str] = None
    sink_name: Optional[str] = None
    card_name: Optional[str] = None
    profile: Optional[str] = None


def check_pipewire_tools() -> dict:
    return {
        "pactl": shutil.which("pactl") is not None,
        "parec": shutil.which("parec") is not None,
        "pacat": shutil.which("pacat") is not None,
        "pw-cli": shutil.which("pw-cli") is not None,
    }


def find_bluetooth_hfp_devices() -> PipeWireBluetoothDevices:
    """Queries PipeWire-Pulse (`pactl`) for connected BlueZ HFP source & sink nodes."""
    if not shutil.which("pactl"):
        return PipeWireBluetoothDevices()

    result = PipeWireBluetoothDevices()
    try:
        sources = subprocess.check_output(["pactl", "list", "short", "sources"], text=True, timeout=3)
        for line in sources.splitlines():
            cols = line.split("\t")
            if len(cols) >= 2 and "bluez_input" in cols[1] and ".monitor" not in cols[1]:
                result.source_name = cols[1]
                break

        sinks = subprocess.check_output(["pactl", "list", "short", "sinks"], text=True, timeout=3)
        for line in sinks.splitlines():
            cols = line.split("\t")
            if len(cols) >= 2 and "bluez_output" in cols[1]:
                result.sink_name = cols[1]
                break

        cards = subprocess.check_output(["pactl", "list", "short", "cards"], text=True, timeout=3)
        for line in cards.splitlines():
            cols = line.split("\t")
            if len(cols) >= 2 and "bluez_card" in cols[1]:
                result.card_name = cols[1]
                break
    except Exception:
        pass
    return result


def resample_pcm16(pcm_bytes: bytes, src_rate: int, dst_rate: int) -> bytes:
    """Resamples 16-bit mono PCM between 8 kHz (CVSD), 16 kHz (Gemini in/mSBC), and 24 kHz (Gemini out)."""
    if not pcm_bytes or src_rate == dst_rate:
        return pcm_bytes
    src = array("h")
    src.frombytes(pcm_bytes[: len(pcm_bytes) - (len(pcm_bytes) % 2)])
    n = len(src)
    if n <= 1:
        return pcm_bytes
    ratio = src_rate / dst_rate
    out_len = max(1, int(n / ratio))
    dst = array("h")
    for i in range(out_len):
        pos = i * ratio
        idx = min(int(pos), n - 1)
        nxt = min(idx + 1, n - 1)
        frac = pos - idx
        dst.append(int(src[idx] + (src[nxt] - src[idx]) * frac))
    return dst.tobytes()
