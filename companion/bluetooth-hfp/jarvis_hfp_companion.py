"""Optional Linux BlueZ + PipeWire Bluetooth HFP Companion Prototype for JARVIS.

Acts as a Bluetooth Hands-Free (HF) unit paired with a standard Android phone (Audio Gateway),
enabling true zero-cost bidirectional cellular SCO audio with Gemini Live on Linux without
Android root or paid telephony providers.
"""

from __future__ import annotations

import argparse
import asyncio
import json
import os
import sys

from hfp_protocol import HFP_HF_UUID, HfpAtSession
from pipewire_audio import check_pipewire_tools, find_bluetooth_hfp_devices, resample_pcm16
from gemini_live_bridge import GeminiLiveHfpBridge


def print_diagnostics() -> int:
    tools = check_pipewire_tools()
    bt = find_bluetooth_hfp_devices()
    print("PipeWire / PulseAudio tools:", json.dumps(tools, indent=2))
    print("Detected BlueZ HFP nodes:", json.dumps(bt.__dict__, indent=2))
    if not tools["pactl"] or not tools["parec"] or not tools["pacat"]:
        print("Missing PipeWire-Pulse CLI tools (install pipewire-pulse / pulseaudio-utils).", file=sys.stderr)
        return 1
    return 0


async def run_pipewire_bridge(api_key: str, answer_delay: int, caller_number: str) -> None:
    devices = find_bluetooth_hfp_devices()
    if not devices.source_name or not devices.sink_name:
        raise RuntimeError(
            "No active BlueZ PipeWire HFP audio source/sink found. "
            "Pair your Android phone with Bluetooth and ensure an active HFP call / profile is open."
        )

    pacat = await asyncio.create_subprocess_exec(
        "pacat",
        f"--device={devices.sink_name}",
        "--rate=16000",
        "--channels=1",
        "--format=s16le",
        stdin=asyncio.subprocess.PIPE,
    )
    parec = await asyncio.create_subprocess_exec(
        "parec",
        f"--device={devices.source_name}",
        "--rate=16000",
        "--channels=1",
        "--format=s16le",
        stdout=asyncio.subprocess.PIPE,
    )

    async def play_out(pcm: bytes, rate: int) -> None:
        if pacat.stdin and not pacat.stdin.is_closing():
            pcm16 = resample_pcm16(pcm, rate, 16000)
            pacat.stdin.write(pcm16)
            await pacat.stdin.drain()

    async def on_interrupt() -> None:
        # Flush buffered audio cleanly.
        pass

    async def on_quota(msg: str) -> None:
        print(f"[QUOTA CIRCUIT BREAKER] Stopped Gemini Live immediately: {msg}", file=sys.stderr)

    bridge = GeminiLiveHfpBridge(api_key, play_out, on_interrupt, on_quota)
    if answer_delay > 0:
        print(f"Waiting {answer_delay}s before answering...")
        await asyncio.sleep(answer_delay)
    await bridge.start(caller_number)
    print("Gemini Live HFP bridge active. Streaming PipeWire <-> Gemini Live (Ctrl+C to stop)...")

    try:
        assert parec.stdout is not None
        while bridge.running:
            chunk = await parec.stdout.read(3200)  # 100 ms at 16 kHz mono s16le
            if not chunk:
                break
            await bridge.send_audio_16k(chunk)
    except KeyboardInterrupt:
        pass
    finally:
        summary = await bridge.close()
        parec.terminate()
        pacat.terminate()
        print("Call summary metadata:", json.dumps(summary, indent=2))


def run_bluez_dbus_daemon(api_key: str, answer_delay: int) -> None:
    """Registers BlueZ Profile1 HFP HF UUID and reacts to AT+CLIP / RING / ATA automatically."""
    try:
        import dbus
        import dbus.mainloop.glib
        import dbus.service
        from gi.repository import GLib
    except ImportError as exc:
        raise RuntimeError(
            "BlueZ D-Bus mode requires Linux packages python3-dbus and python3-gi."
        ) from exc

    dbus.mainloop.glib.DBusGMainLoop(set_as_default=True)
    bus = dbus.SystemBus()
    at = HfpAtSession()

    class JarvisHfProfile(dbus.service.Object):
        def __init__(self) -> None:
            super().__init__(bus, "/app/shilex/jarvis/hfp")

        @dbus.service.method("org.bluez.Profile1", in_signature="oha{sv}", out_signature="")
        def NewConnection(self, device, fd, properties) -> None:
            sock_fd = fd.take()
            print(f"BlueZ HFP Audio Gateway connected: {device}")
            for cmd in at.initial_handshake():
                os.write(sock_fd, cmd)

            def on_rfcomm_readable(source_fd, _cond) -> bool:
                raw = os.read(source_fd, 1024)
                if not raw:
                    return False
                for line in raw.decode("utf-8", errors="ignore").splitlines():
                    events = at.feed_line(line)
                    for ev in events:
                        print("HFP:", ev)
                        if ev.startswith("SEND:"):
                            os.write(source_fd, (ev.removeprefix("SEND:") + "\r").encode("ascii"))
                        elif ev == "EVENT:RING":
                            def auto_answer() -> bool:
                                if at.state.ringing and not at.state.active_call:
                                    os.write(source_fd, at.answer_command())
                                return False
                            GLib.timeout_add_seconds(answer_delay, auto_answer)
                        elif ev == "EVENT:CALL_ACTIVE":
                            asyncio.run(run_pipewire_bridge(api_key, 0, at.state.caller_number))
                return True

            GLib.io_add_watch(sock_fd, GLib.IO_IN, on_rfcomm_readable)

        @dbus.service.method("org.bluez.Profile1", in_signature="o", out_signature="")
        def RequestDisconnection(self, device) -> None:
            print(f"Disconnected: {device}")

    profile = JarvisHfProfile()
    mgr = dbus.Interface(bus.get_object("org.bluez", "/org/bluez"), "org.bluez.ProfileManager1")
    mgr.RegisterProfile(
        "/app/shilex/jarvis/hfp",
        HFP_HF_UUID,
        {"Role": "client", "Name": "JARVIS HFP Companion", "AutoConnect": True},
    )
    print("Registered BlueZ HFP Hands-Free profile. Pair Android phone and place an incoming call.")
    GLib.MainLoop().run()


def main() -> int:
    parser = argparse.ArgumentParser(description="JARVIS optional BlueZ/PipeWire Bluetooth HFP companion")
    parser.add_argument("--check", action="store_true", help="Check PipeWire/BlueZ devices without placing a call")
    parser.add_argument("--bridge-only", action="store_true", help="Bridge an already-active PipeWire HFP SCO call")
    parser.add_argument("--delay", type=int, default=5, help="Auto-answer delay in seconds")
    parser.add_argument("--caller", default="", help="Caller number label for bridge-only mode")
    args = parser.parse_args()

    if args.check:
        return print_diagnostics()

    api_key = os.environ.get("GEMINI_API_KEY", "").strip()
    if not api_key:
        print("Set GEMINI_API_KEY (free AI Studio key) in environment first.", file=sys.stderr)
        return 2

    if args.bridge_only:
        asyncio.run(run_pipewire_bridge(api_key, args.delay, args.caller))
        return 0

    run_bluez_dbus_daemon(api_key, args.delay)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
