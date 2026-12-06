"""Pure HFP RFCOMM AT-command state machine and safety guards for the Linux companion.

Testable on any OS without Bluetooth hardware.
"""

from __future__ import annotations

import re
from dataclasses import dataclass, field
from typing import List, Optional

HFP_HF_UUID = "0000111e-0000-1000-8000-00805f9b34fb"

PAID_OR_EXCLUDED = (
    "pro",
    "ultra",
    "argon",
    "neon",
    "carbon",
    "extended-thinking",
    "translate",
    "deep-research",
    "transcribe",
    "tts",
    "image",
    "thinking",
    "embedding",
    "robotics",
    "computer-use",
)

SECRET_RE = re.compile(
    r"\b(password|passcode|pin|otp|cvv|upi pin|atm pin|secret|private key|seed phrase)\b",
    re.IGNORECASE,
)
OTP_DIGITS_RE = re.compile(r"\b(?:otp|pin|cvv|code|password)\s*(?:is|:)?\s*\d{4,8}\b", re.IGNORECASE)
CLIP_RE = re.compile(r'\+CLIP:\s*"([^"]*)"')
CIEV_RE = re.compile(r"\+CIEV:\s*(\d+),(\d+)")


def is_free_tier_live_model(model_name: str) -> bool:
    name = model_name.removeprefix("models/").strip().lower()
    if not name.startswith("gemini-"):
        return False
    if any(bad in name for bad in PAID_OR_EXCLUDED):
        return False
    return "flash" in name or "hydrogen" in name or name in ("gemini-4-live", "gemini-3.8-live")


def is_quota_error(message: str) -> bool:
    low = message.lower()
    return any(k in low for k in ("429", "quota", "rate limit", "resource_exhausted", "prepayment", "billing"))


def sanitize_caller_text(text: str) -> str:
    clean = re.sub(r"[\r\n]+", " ", text).strip()[:500]
    return OTP_DIGITS_RE.sub("[redacted code]", clean)


def validate_ai_output(text: str) -> str:
    clean = text.strip()
    if SECRET_RE.search(clean) and OTP_DIGITS_RE.search(clean):
        return "I cannot share passwords, PINs, OTPs, or financial details."
    return clean


@dataclass
class HfpState:
    initialized: bool = False
    ringing: bool = False
    active_call: bool = False
    caller_number: str = ""
    codec: str = "CVSD"  # "CVSD" (8kHz) or "mSBC" (16kHz)
    call_idx: int = 2
    callsetup_idx: int = 3
    tx_queue: List[str] = field(default_factory=list)


class HfpAtSession:
    """Deterministic HFP Hands-Free AT-command engine over an RFCOMM stream."""

    def __init__(self) -> None:
        self.state = HfpState()

    def initial_handshake(self) -> List[bytes]:
        # Bitmask: EC/NR(1) + 3-way(2) + CLI(4) + VoiceRec(8) + RemoteVol(16) + EnhancedCall(32) + CodecNeg(128)
        cmds = [
            b"AT+BRSF=191\r",
            b"AT+BAC=1,2\r",  # Support CVSD (1) and mSBC wideband (2)
            b"AT+CIND=?\r",
            b"AT+CIND?\r",
            b"AT+CMER=3,0,0,1\r",
            b"AT+CLIP=1\r",
            b"AT+CMEE=1\r",
        ]
        return cmds

    def feed_line(self, raw_line: str) -> List[str]:
        """Processes one AT line from the Android Audio Gateway; returns events/actions."""
        line = raw_line.strip()
        if not line:
            return []
        events: List[str] = []

        if line == "RING":
            if not self.state.ringing:
                self.state.ringing = True
                events.append("EVENT:RING")
            return events

        clip = CLIP_RE.search(line)
        if clip:
            self.state.caller_number = clip.group(1)
            events.append(f"EVENT:CALLER:{self.state.caller_number}")
            return events

        if line.startswith("+BCS:"):
            codec_id = line.split(":", 1)[1].strip()
            self.state.codec = "mSBC" if codec_id == "2" else "CVSD"
            events.append(f"SEND:AT+BCS={codec_id}")
            events.append(f"EVENT:CODEC:{self.state.codec}")
            return events

        ciev = CIEV_RE.search(line)
        if ciev:
            idx, val = int(ciev.group(1)), int(ciev.group(2))
            if idx == self.state.call_idx:
                if val == 1 and not self.state.active_call:
                    self.state.active_call = True
                    self.state.ringing = False
                    events.append("EVENT:CALL_ACTIVE")
                elif val == 0 and (self.state.active_call or self.state.ringing):
                    self.state.active_call = False
                    self.state.ringing = False
                    events.append("EVENT:CALL_ENDED")
            elif idx == self.state.callsetup_idx:
                if val == 1 and not self.state.ringing:
                    self.state.ringing = True
                    events.append("EVENT:RING")
                elif val == 0 and self.state.ringing and not self.state.active_call:
                    self.state.ringing = False
                    events.append("EVENT:CALL_MISSED")
            return events

        if line == "OK":
            self.state.initialized = True
        return events

    @staticmethod
    def answer_command() -> bytes:
        return b"ATA\r"

    @staticmethod
    def hangup_command() -> bytes:
        return b"AT+CHUP\r"
