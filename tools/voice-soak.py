#!/usr/bin/env python3
"""Autonomous emulator E2E soak test for Helm voice calls, UI controls, and Sync health.

Usage:
  tools/voice-soak.py [--serial emulator-5554] [--keep]

Requires an Android emulator running debug builds of dev.mandel.layer.helm and
dev.mandel.layer with Sync and speech configured. Never runs against a real phone.

What it verifies end-to-end through the real Compose UI (MainActivity on screen):
  1. Hang up button responsiveness: dial +999-555-0100, tap Approve & Dial,
     verify ACTIVE + CallDiagnosticsRecorder ticking, tap Hang up, assert
     ENDED in JSONL and RunService == 0 within 5s.
  2. Stop agents & servers responsiveness: dial +999-555-0100, tap Approve &
     Dial, tap More options -> Stop agents & servers,
     assert ENDED in JSONL and RunService == 0 within 5s.
  3. Multi-turn direct call against +999-555-0102 (Cedar Street Dental): tap
     Approve & Dial, send DTMF '1', wait for Maya audio, speak a turn, hang up,
     and grade the recorded WAV + JSONL (RX & TX present, zero overlap, clean
     ENDED).
  4. Sync preserves out-of-order entry timestamps and settles after self-echo.
  5. Continuous process health canary throughout all scenarios:
     - DefaultDispatcher thread count in dev.mandel.layer.helm stays < 32
       (catches Dispatchers.IO starvation storms).
"""

import argparse
import json
import math
import os
import re
import shlex
import struct
import subprocess
import tempfile
import threading
import time
import wave
import xml.etree.ElementTree as ET

HELM = "dev.mandel.layer.helm"
REC_DIR = f"/sdcard/Android/data/{HELM}/cache/call-recordings"


class SoakFailure(Exception):
    pass


class Emulator:
    def __init__(self, serial: str):
        if not re.fullmatch(r"emulator-\d+", serial):
            raise SystemExit(f"Refusing non-emulator target: {serial}")
        self.serial = serial
        self.adb_bin = os.path.join(
            os.environ.get("ANDROID_HOME", os.path.expanduser("~/Android/Sdk")),
            "platform-tools",
            "adb",
        )
        if not os.path.exists(self.adb_bin):
            self.adb_bin = "adb"

    def adb(self, *args: str, timeout: int = 30) -> str:
        r = subprocess.run(
            [self.adb_bin, "-s", self.serial, *args],
            capture_output=True,
            text=True,
            stdin=subprocess.DEVNULL,
            timeout=timeout,
        )
        if r.returncode != 0:
            raise SoakFailure(f"adb {' '.join(args)} failed ({r.returncode}): {(r.stderr or r.stdout).strip()[:300]}")
        return r.stdout

    def shell(self, cmd: str, timeout: int = 30, check: bool = True) -> str:
        r = subprocess.run(
            [self.adb_bin, "-s", self.serial, "shell", cmd],
            capture_output=True,
            text=True,
            stdin=subprocess.DEVNULL,
            timeout=timeout,
        )
        if check and r.returncode != 0:
            raise SoakFailure(f"shell failed ({r.returncode}): {cmd[:120]} -> {(r.stderr or r.stdout).strip()[:300]}")
        return r.stdout

    def verify_is_emulator(self) -> None:
        qemu = self.shell("getprop ro.boot.qemu; getprop ro.kernel.qemu").split()
        if "1" not in qemu:
            raise SystemExit(f"{self.serial} does not look like an emulator")

    def start_helm(self) -> None:
        self.shell("input keyevent WAKEUP; wm dismiss-keyguard")
        self.shell(f"pm grant {HELM} android.permission.POST_NOTIFICATIONS", check=False)
        self.shell(f"pm grant {HELM} android.permission.RECORD_AUDIO", check=False)
        self.shell(f"am start -W -n {HELM}/.MainActivity")

    def broadcast(self, op: str, **extras) -> dict:
        args = ["am", "broadcast", "-n", f"{HELM}/.VoiceSoakReceiver", "--es", "op", op]
        for key, value in extras.items():
            if isinstance(value, bool):
                args.extend(["--ez", key, str(value).lower()])
            else:
                args.extend(["--es", key, value])
        out = self.shell(shlex.join(args), timeout=60)
        match = re.search(r'Broadcast completed: .*?data="(.*)"', out)
        if not match:
            raise SoakFailure(f"{op}: missing debug receiver result: {out[:300]}")
        result = json.loads(match.group(1))
        if "error" in result:
            raise SoakFailure(f"{op}: {result['error']}")
        return result

    def wait_remote_turn(self, call_id: str, offset: int = 44) -> int:
        # The WAV header is finalized on hangup. Read new 20 ms stereo frames directly.
        deadline = time.monotonic() + 25
        voiced = quiet = 0
        while time.monotonic() < deadline:
            raw = subprocess.check_output([
                self.adb_bin, "-s", self.serial, "exec-out", "tail", "-c",
                f"+{offset + 1}", f"{REC_DIR}/{call_id}.wav",
            ], timeout=5)
            for i in range(0, len(raw) - 1279, 1280):
                rx = struct.unpack_from("<640h", raw, i)[::2]
                if sum(x * x for x in rx) > 320 * (32768 * .012) ** 2:
                    voiced += 1
                    quiet = 0
                else:
                    quiet += 1
                offset += 1280
            if voiced >= 15 and quiet >= 60:
                return offset
            time.sleep(.25)
        raise SoakFailure(f"{call_id}: no completed remote turn ({voiced} voiced frames)")

    def dump_ui(self) -> ET.Element:
        out = self.shell(
            "rm -f /data/local/tmp/soak_ui.xml && "
            "uiautomator dump /data/local/tmp/soak_ui.xml >/dev/null 2>&1 && "
            "cat /data/local/tmp/soak_ui.xml"
        )
        idx = out.find("<hierarchy")
        if idx < 0:
            raise SoakFailure(f"uiautomator dump returned no hierarchy: {out[:200]}")
        return ET.fromstring(out[idx:])

    def find_node(self, root: ET.Element, *, text: str | None = None, text_contains: str | None = None, desc_contains: str | None = None):
        for node in root.iter("node"):
            t = node.attrib.get("text", "")
            d = node.attrib.get("content-desc", "")
            if text is not None and t == text:
                return node
            if text_contains is not None and text_contains in t:
                return node
            if desc_contains is not None and desc_contains in d:
                return node
        return None

    def tap_node(self, node: ET.Element) -> tuple[int, int]:
        m = re.fullmatch(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", node.attrib.get("bounds", ""))
        if not m:
            raise SoakFailure(f"Node missing bounds: {node.attrib}")
        x = (int(m.group(1)) + int(m.group(3))) // 2
        y = (int(m.group(2)) + int(m.group(4))) // 2
        self.shell(f"input tap {x} {y}")
        return x, y

    def wait_and_tap(self, *, text: str | None = None, text_contains: str | None = None, desc_contains: str | None = None, timeout: float = 15.0) -> tuple[int, int]:
        deadline = time.time() + timeout
        last_texts = []
        while time.time() < deadline:
            try:
                root = self.dump_ui()
                node = self.find_node(root, text=text, text_contains=text_contains, desc_contains=desc_contains)
                if node is not None:
                    return self.tap_node(node)
                last_texts = [
                    n.attrib.get("text") or n.attrib.get("content-desc")
                    for n in root.iter("node")
                    if n.attrib.get("text") or n.attrib.get("content-desc")
                ][:25]
            except Exception:
                pass
            time.sleep(0.5)
        raise SoakFailure(
            f"Timed out waiting for UI node (text={text!r}, text_contains={text_contains!r}, desc_contains={desc_contains!r}); "
            f"visible={last_texts}"
        )

    def run_service_count(self) -> int:
        out = self.shell(f"dumpsys activity services {HELM} | grep -c 'ServiceRecord.*RunService' || true").strip()
        return int(out or "0")

    def helm_dispatch_threads(self) -> int:
        out = self.shell(f"pid=$(pidof {HELM}); [ -n \"$pid\" ] && ps -T -p $pid | grep -c DefaultDispatch || echo 0").strip()
        return int(out.splitlines()[-1] or "0")

    def read_jsonl(self, call_id: str) -> list[dict]:
        out = self.shell(f"cat {REC_DIR}/{call_id}.jsonl 2>/dev/null || true")
        rows = []
        for line in out.splitlines():
            line = line.strip()
            if line.startswith("{"):
                try:
                    rows.append(json.loads(line))
                except ValueError:
                    pass
        return rows

    def wait_jsonl_state(self, call_id: str, state: str, timeout: float = 10.0) -> list[dict]:
        deadline = time.time() + timeout
        while time.time() < deadline:
            rows = self.read_jsonl(call_id)
            if any(r.get("type") == "state" and r.get("state") == state for r in rows):
                return rows
            time.sleep(0.25)
        raise SoakFailure(f"Call {call_id} never reached JSONL state={state} within {timeout}s")

    def wait_run_service_idle(self, timeout: float = 6.0) -> float:
        t0 = time.time()
        while time.time() - t0 < timeout:
            if self.run_service_count() == 0:
                return time.time() - t0
            time.sleep(0.25)
        raise SoakFailure(f"RunService still active after {timeout}s")

    def pull_wav_metrics(self, call_id: str) -> dict:
        with tempfile.NamedTemporaryFile(suffix=".wav", delete=False) as f:
            local = f.name
        try:
            self.adb("pull", f"{REC_DIR}/{call_id}.wav", local)
            with wave.open(local, "rb") as w:
                n = w.getnframes()
                sr = w.getframerate()
                ch = w.getnchannels()
                raw = w.readframes(n)
                if (ch, sr, w.getsampwidth()) != (2, 16000, 2) or len(raw) != 4 * n:
                    raise SoakFailure("Expected intact 16 kHz stereo PCM16 recording")
            rx_peak = 0.0
            tx_peak = 0.0
            tx_frames = 0
            for sl in struct.iter_unpack("<640h", raw):
                rx = math.sqrt(sum(x * x for x in sl[0::2]) / (len(sl) / 2)) / 32768.0
                tx = math.sqrt(sum(x * x for x in sl[1::2]) / (len(sl) / 2)) / 32768.0
                tx_frames += tx > .012
                rx_peak = max(rx_peak, rx)
                tx_peak = max(tx_peak, tx)
            if tx_frames < 30:
                raise SoakFailure("Insufficient TX speech beyond the DTMF tone")
            return {"duration_sec": n / sr, "tx_voiced_sec": tx_frames / 50, "sr": sr, "channels": ch, "rx_peak": rx_peak, "tx_peak": tx_peak}
        finally:
            if os.path.exists(local):
                os.unlink(local)


class HealthMonitor:
    def __init__(self, emu: Emulator, max_threads: int = 32):
        self.emu = emu
        self.max_threads = max_threads
        self.stop_event = threading.Event()
        self.peak_threads = 0
        self.samples = 0
        self.errors: list[str] = []
        self.thread = threading.Thread(target=self._loop, daemon=True)

    def start(self) -> None:
        self.thread.start()

    def stop(self) -> None:
        self.stop_event.set()
        self.thread.join(timeout=5)

    def _loop(self) -> None:
        while not self.stop_event.is_set():
            try:
                count = self.emu.helm_dispatch_threads()
                self.samples += 1
                self.peak_threads = max(self.peak_threads, count)
                if count >= self.max_threads:
                    self.errors.append(f"DefaultDispatch thread spike: {count} >= {self.max_threads}")
            except Exception as error:
                self.errors.append(str(error))
            self.stop_event.wait(1.0)


def scenario_sync(emu: Emulator, keep: bool, require_sync: bool = False) -> dict:
    chat = emu.broadcast("seed_ooo", title="Soak: Sync entry order")["chatId"]
    try:
        deadline = time.monotonic() + 20
        while time.monotonic() < deadline:
            try:
                if emu.broadcast("sync_status", chatId=chat)["settled"]:
                    return {"scenario": "sync_ooo", "settled": True}
            except SoakFailure as e:
                if not require_sync and "join first" in str(e).lower():
                    return {"scenario": "sync_ooo", "skipped": True, "reason": "Layer vault not joined on emulator"}
                raise
            time.sleep(.5)
        raise SoakFailure("Out-of-order chat did not converge in Layer")
    finally:
        if not keep:
            emu.broadcast("purge", chatId=chat)


def open_chat_and_approve(emu: Emulator, chat: str, call: str, number: str) -> None:
    emu.shell(f"am start -W -n {HELM}/.MainActivity --es chat {shlex.quote(chat)}")
    deadline = time.monotonic() + 15
    verified = False
    while time.monotonic() < deadline:
        try:
            root = emu.dump_ui()
        except (SoakFailure, ET.ParseError):
            time.sleep(.3)
            continue
        button = emu.find_node(root, text="Approve & Dial")
        label = emu.find_node(root, text_contains=number.replace("-", ""))
        if label is not None and emu.find_node(root, text="+999 Test") is not None:
            verified = True
        if verified and button is not None:
            emu.tap_node(button)
            break
        if verified and label is not None:
            # Short screens may clip the buttons inside the scrollable consent card.
            x, y, right, bottom = map(int, re.findall(r"\d+", label.attrib["bounds"]))
            center = (x + right) // 2
            emu.shell(f"input swipe {center} {bottom} {center} {max(0, y - 350)} 300")
        time.sleep(.3)
    else:
        raise SoakFailure(f"Missing approval card for {number}")
    emu.wait_jsonl_state(call, "ACTIVE", timeout=15)
    if not emu.run_service_count():
        raise SoakFailure("RunService missing during active call")


def direct_maya(emu: Emulator, call: str) -> dict:
    offset = emu.wait_remote_turn(call)
    emu.broadcast("dtmf", callId=call, digits="1")
    offset = emu.wait_remote_turn(call, offset)
    emu.broadcast("say", callId=call,
                  text="Hello Maya, I need to reschedule a routine cleaning with Doctor Patel to Thursday morning.")
    emu.wait_remote_turn(call, offset)
    emu.broadcast("hangup", callId=call)
    rows = emu.wait_jsonl_state(call, "ENDED", timeout=6)
    stats = [r for r in rows if r["type"] == "stats"]
    finals = {r["speaker"] for r in rows if r["type"] == "transcript" and r["status"] == "FINAL"}
    if not stats or not {"TOOL", "AGENT"} <= finals or any("error" in r for r in rows):
        raise SoakFailure(f"Incomplete Direct diagnostics: {len(stats)} stats, finals={finals}")
    overlap = max(r["overlapFrames"] for r in stats)
    wav = emu.pull_wav_metrics(call)
    if overlap or min(wav["rx_peak"], wav["tx_peak"]) < .01:
        raise SoakFailure(f"Expected clean two-way audio, overlap={overlap}, wav={wav}")
    return {"overlap_frames": overlap, **wav}


def scenario_call(emu: Emulator, name: str, keep: bool) -> dict:
    title = f"Soak {name}"
    number = "+999-555-0102" if name == "direct_cedar_dental" else "+999-555-0100"
    result = emu.broadcast("dial", title=title, number=number, goal=title, driver="direct", wake=False)
    chat, call = result["chatId"], result["callId"]
    try:
        open_chat_and_approve(emu, chat, call, number)
        if name == "direct_cedar_dental":
            metrics = direct_maya(emu, call)
            metrics["idle_sec"] = emu.wait_run_service_idle()
        else:
            if name == "hangup_button":
                if emu.find_node(emu.dump_ui(), text="Hang up") is None:
                    emu.wait_and_tap(desc_contains="Call, ")
                button = "Hang up"
            else:
                emu.wait_and_tap(desc_contains=f"More options for {title}")
                button = "Stop agents & servers"
            emu.wait_and_tap(text=button)
            start = time.monotonic()
            emu.wait_jsonl_state(call, "ENDED", timeout=5)
            ended = time.monotonic() - start
            emu.wait_run_service_idle(timeout=5 - ended)
            idle = time.monotonic() - start
            if idle > 5:
                raise SoakFailure(f"{button} took {idle:.2f}s")
            metrics = {"ended_sec": ended, "idle_sec": idle}
        return {"scenario": name, "call_id": call, **metrics}
    finally:
        if keep:
            emu.broadcast("hangup", callId=call)
        else:
            emu.broadcast("purge", chatId=chat)


def main() -> None:
    ap = argparse.ArgumentParser(description="Autonomous emulator E2E soak test for Helm voice calls and Sync health.")
    ap.add_argument("--serial", default="emulator-5554", help="Emulator adb serial (default: emulator-5554)")
    ap.add_argument("--max-threads", type=int, default=32, help="Fail if DefaultDispatch threads reach this threshold")
    ap.add_argument("--keep", action="store_true", help="Keep test chats in Helm after run")
    ap.add_argument("--require-sync", action="store_true", help="Fail if Layer vault is not joined on emulator")
    args = ap.parse_args()

    emu = Emulator(args.serial)
    emu.verify_is_emulator()
    emu.start_helm()

    mon = HealthMonitor(emu, max_threads=args.max_threads)
    mon.start()
    results = []
    try:
        for name in ("sync_ooo", "hangup_button", "stop_agents_and_servers", "direct_cedar_dental"):
            res = scenario_sync(emu, args.keep, args.require_sync) if name == "sync_ooo" else scenario_call(emu, name, args.keep)
            print("PASS:", json.dumps(res), flush=True)
            results.append(res)
    finally:
        mon.stop()

    summary = {
        "status": "PASS" if not mon.errors else "FAIL",
        "scenarios": results,
        "peak_dispatch_threads": mon.peak_threads,
        "health_samples": mon.samples,
        "health_errors": mon.errors,
    }
    print("SUMMARY:", json.dumps(summary, indent=2))
    if mon.errors:
        raise SystemExit(1)


if __name__ == "__main__":
    main()
