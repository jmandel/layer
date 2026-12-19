#!/usr/bin/env python3
"""
Forensic Android battery-use audit & A/B diff tool for Pixel / Personal Layer devices.

STRICTLY READ-ONLY on target devices: never resets batterystats, kills apps, or modifies settings.
Works over either `layer phone shell` (Layer Remote Agent Door) or `adb [-s <serial>] shell`.

Usage:
  battery-audit.py snapshot [--label NAME] [--out-dir DIR] [--transport auto|layer|adb] [--serial SER] [--expect-model MODEL]
  battery-audit.py report <snapshot_dir>
  battery-audit.py diff <snapA_dir> <snapB_dir>
  battery-audit.py selftest
"""

from __future__ import annotations

import argparse
import csv
import datetime as dt
import gzip
import io
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
import unittest
from collections import defaultdict
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any, Callable, Dict, Iterable, List, Optional, Sequence, Tuple

DEFAULT_ARCHIVE_DIR = Path.home() / ".local" / "share" / "layer-battery-audit"
DEFAULT_LAYER_BIN = "/usr/local/bin/layer"

SPOTLIGHT_PACKAGES = [
    "dev.mandel.layer",
    "dev.mandel.layer.pods",
    "dev.mandel.layer.pass",
    "dev.mandel.layer.totp",
    "dev.mandel.antennapod",
    "dev.mandel.layer.nightstand",
    "com.tailscale.ipn",
    "dev.imranr.obtainium.fdroid",
]

HARDWARE_COMPONENT_LABELS = {
    "scrn": "Screen",
    "cell": "Cellular / 5G Modem",
    "wifi": "Wi-Fi",
    "cpu": "CPU",
    "idle": "Device Idle / Unaccounted",
    "aud": "Audio",
    "gnss": "GNSS / GPS",
    "blue": "Bluetooth",
    "snsr": "Sensors",
    "cam": "Camera",
    "flsh": "Flashlight",
    "ambd": "Ambient Display / AOD",
    "phn": "Phone Call",
    "mem": "Memory",
    "sys": "System Services",
    "reatt": "Reattributed",
}


# ---------------------------------------------------------------------------
# Transport (READ-ONLY shell execution via `layer phone shell` or `adb shell`)
# ---------------------------------------------------------------------------

class ShellTransport:
    def __init__(self, mode: str = "auto", serial: Optional[str] = None, layer_bin: str = DEFAULT_LAYER_BIN):
        self.layer_bin = layer_bin
        self.serial = serial
        self.mode = self._resolve_mode(mode)

    def _resolve_mode(self, mode: str) -> str:
        if mode in ("layer", "adb"):
            return mode
        if self.serial:
            return "adb"
        if Path(self.layer_bin).exists():
            proc = subprocess.run(
                [self.layer_bin, "phone", "status"],
                capture_output=True,
                text=True,
                timeout=10,
            )
            out = (proc.stdout + proc.stderr).lower()
            if proc.returncode == 0 and "no phones connected" not in out and "no phone connected" not in out:
                return "layer"
        if shutil.which("adb"):
            proc = subprocess.run(["adb", "devices"], capture_output=True, text=True, timeout=10)
            lines = [ln.strip() for ln in proc.stdout.splitlines()[1:] if ln.strip().endswith("\tdevice")]
            if lines:
                return "adb"
        raise RuntimeError(
            "No connected phone found via `layer phone status` or `adb devices`. "
            "Enable Remote Agent Access in Layer or connect USB/wireless ADB."
        )

    def run(self, remote_cmd: str, timeout: int = 120) -> str:
        if self.mode == "layer":
            argv = [self.layer_bin, "phone", "shell", remote_cmd]
        else:
            argv = ["adb"]
            if self.serial:
                argv += ["-s", self.serial]
            argv += ["shell", remote_cmd]
        proc = subprocess.run(argv, capture_output=True, text=True, errors="replace", timeout=timeout)
        if proc.returncode != 0:
            err = (proc.stderr or proc.stdout).strip()
            raise RuntimeError(f"Remote command failed ({self.mode}, rc={proc.returncode}): {remote_cmd}\n{err}")
        return proc.stdout


# ---------------------------------------------------------------------------
# Duration & formatting helpers
# ---------------------------------------------------------------------------

_DUR_RE = re.compile(
    r"(?:(?P<d>\d+)d)?"
    r"\s*(?:(?P<h>\d+)h)?"
    r"\s*(?:(?P<m>\d+)m(?!s))?"
    r"\s*(?:(?P<s>\d+)s)?"
    r"\s*(?:(?P<ms>\d+)ms)?"
)


def parse_android_duration_ms(text: str) -> Optional[int]:
    """Parse Android dumpsys durations like '1d 2h 3m 4s 56ms' or '45m 12s' -> milliseconds."""
    s = text.strip().lstrip("+")
    if not s or s == "0":
        return 0
    m = _DUR_RE.fullmatch(s)
    if not m or not any(m.group(k) for k in ("d", "h", "m", "s", "ms")):
        return None
    days = int(m.group("d") or 0)
    hours = int(m.group("h") or 0)
    mins = int(m.group("m") or 0)
    secs = int(m.group("s") or 0)
    ms = int(m.group("ms") or 0)
    return (((days * 24 + hours) * 60 + mins) * 60 + secs) * 1000 + ms


def fmt_duration(ms: float) -> str:
    sign = "-" if ms < 0 else ""
    rem = int(round(abs(ms)))
    if rem < 1000:
        return f"{sign}{rem}ms"
    secs, rem_ms = divmod(rem, 1000)
    mins, secs = divmod(secs, 60)
    hours, mins = divmod(mins, 60)
    days, hours = divmod(hours, 24)
    parts: List[str] = []
    if days:
        parts.append(f"{days}d")
    if hours:
        parts.append(f"{hours}h")
    if mins:
        parts.append(f"{mins}m")
    if secs or not parts:
        parts.append(f"{secs}s")
    if not days and not hours and not mins and rem_ms:
        parts.append(f"{rem_ms}ms")
    return sign + " ".join(parts)


def fmt_bytes(n: float) -> str:
    sign = "-" if n < 0 else ""
    v = abs(float(n))
    for unit in ("B", "KB", "MB", "GB"):
        if v < 1024.0 or unit == "GB":
            return f"{sign}{v:.1f}{unit}" if unit != "B" else f"{sign}{int(v)}B"
        v /= 1024.0
    return f"{sign}{v:.1f}GB"


def safe_float(val: str, default: float = 0.0) -> float:
    try:
        return float(val)
    except (TypeError, ValueError):
        return default


def safe_int(val: str, default: int = 0) -> int:
    try:
        return int(float(val))
    except (TypeError, ValueError):
        return default


def read_maybe_gz(path: Path) -> str:
    gz_path = path if path.suffix == ".gz" else Path(str(path) + ".gz")
    if gz_path.exists():
        with gzip.open(gz_path, "rt", encoding="utf-8", errors="replace") as f:
            return f.read()
    if path.exists():
        return path.read_text(encoding="utf-8", errors="replace")
    return ""


def write_gz(path: Path, content: str) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    with gzip.open(path, "wt", encoding="utf-8", compresslevel=6) as f:
        f.write(content)


# ---------------------------------------------------------------------------
# Parsers
# ---------------------------------------------------------------------------

def parse_battery(text: str) -> Dict[str, Any]:
    out: Dict[str, Any] = {}
    for line in text.splitlines():
        if ":" not in line:
            continue
        k, v = line.split(":", 1)
        k = k.strip().lower().replace(" ", "_")
        v = v.strip()
        if k in ("level", "scale", "voltage", "temperature", "charge_counter", "status", "health", "cycle_count"):
            out[k] = safe_int(v)
        elif k in ("ac_powered", "usb_powered", "wireless_powered", "present"):
            out[k] = v.lower() == "true"
        elif k == "technology":
            out[k] = v
    if "temperature" in out:
        out["temperature_c"] = round(out["temperature"] / 10.0, 1)
    if "voltage" in out:
        out["voltage_v"] = round(out["voltage"] / 1000.0, 3) if out["voltage"] > 100 else out["voltage"]
    if "charge_counter" in out:
        out["charge_mah"] = round(out["charge_counter"] / 1000.0, 1)
    return out


def parse_checkin(text: str) -> Dict[str, Any]:
    """
    Parse `dumpsys batterystats --checkin` (aggregation 'l' = since last charged).
    Returns structured numeric counters suitable for both reporting and exact A/B diffing.
    """
    uid_to_pkgs: Dict[int, List[str]] = defaultdict(list)
    bt: Dict[str, Any] = {}
    dc: Dict[str, Any] = {}
    power_components: Dict[str, float] = defaultdict(float)
    uid_power_mah: Dict[int, float] = defaultdict(float)
    uid_partial_wl: Dict[int, Dict[str, Dict[str, int]]] = defaultdict(lambda: defaultdict(lambda: {"ms": 0, "count": 0}))
    kernel_wl: Dict[str, Dict[str, int]] = defaultdict(lambda: {"ms": 0, "count": 0})
    wakeup_reasons: Dict[str, Dict[str, int]] = defaultdict(lambda: {"ms": 0, "count": 0})
    uid_wakeup_alarms: Dict[int, Dict[str, int]] = defaultdict(lambda: defaultdict(int))
    uid_network: Dict[int, Dict[str, int]] = defaultdict(lambda: {
        "mob_rx_bytes": 0,
        "mob_tx_bytes": 0,
        "wifi_rx_bytes": 0,
        "wifi_tx_bytes": 0,
        "mob_active_ms": 0,
        "mob_active_count": 0,
    })
    uid_cpu: Dict[int, Dict[str, int]] = defaultdict(lambda: {"user_ms": 0, "sys_ms": 0})
    screen_on_ms_checkin: Optional[int] = None
    deep_doze_ms_checkin: Optional[int] = None
    light_doze_ms_checkin: Optional[int] = None

    reader = csv.reader(io.StringIO(text))
    for row in reader:
        if len(row) < 4:
            continue
        _ver, uid_str, agg, sec = row[0], row[1], row[2], row[3]
        fields = row[4:]

        if sec == "uid" and len(fields) >= 2:
            u = safe_int(fields[0], -1)
            pkg = fields[1].strip()
            if u >= 0 and pkg and pkg not in uid_to_pkgs[u]:
                uid_to_pkgs[u].append(pkg)
            continue

        # Only aggregate since-last-charged ('l') rows for metrics
        if agg != "l":
            continue

        uid = safe_int(uid_str, 0)

        if sec == "bt" and len(fields) >= 8:
            bt = {
                "start_count": safe_int(fields[0]),
                "battery_realtime_ms": safe_int(fields[1]),
                "battery_uptime_ms": safe_int(fields[2]),
                "total_realtime_ms": safe_int(fields[3]),
                "total_uptime_ms": safe_int(fields[4]),
                "start_clock_ms": safe_int(fields[5]),
                "screen_off_realtime_ms": safe_int(fields[6]),
                "screen_off_uptime_ms": safe_int(fields[7]),
                "capacity_mah": safe_float(fields[8]) if len(fields) > 8 else 0.0,
            }
            screen_on_ms_checkin = max(0, bt["battery_realtime_ms"] - bt["screen_off_realtime_ms"])

        elif sec == "dc" and len(fields) >= 4:
            dc = {
                "discharge_low_pct": safe_int(fields[0]),
                "discharge_high_pct": safe_int(fields[1]),
                "screen_on_discharge_pct": safe_int(fields[2]),
                "screen_off_discharge_pct": safe_int(fields[3]),
            }
            if len(fields) >= 8:
                dc["discharge_min_uah"] = safe_int(fields[4])
                dc["discharge_max_uah"] = safe_int(fields[5])
                dc["screen_off_discharge_uah"] = safe_int(fields[6])
                dc["doze_discharge_uah"] = safe_int(fields[7])

        elif sec == "pwi" and len(fields) >= 2:
            comp = fields[0].strip()
            mah = safe_float(fields[1])
            if comp == "uid":
                uid_power_mah[uid] += mah
            else:
                power_components[comp] += mah

        elif sec == "wl" and len(fields) >= 4:
            wl_name = fields[0]
            # Scan triplets (duration_ms, flag, count) where flag == 'p' (partial)
            i = 1
            while i + 2 < len(fields):
                dur = safe_int(fields[i])
                flag = fields[i + 1].strip()
                cnt = safe_int(fields[i + 2])
                if flag == "p" and (dur > 0 or cnt > 0):
                    uid_partial_wl[uid][wl_name]["ms"] += dur
                    uid_partial_wl[uid][wl_name]["count"] += cnt
                i += 3

        elif sec == "kwl" and len(fields) >= 3:
            name = fields[0]
            dur = safe_int(fields[1])
            cnt = safe_int(fields[2])
            if dur > 0 or cnt > 0:
                kernel_wl[name]["ms"] += dur
                kernel_wl[name]["count"] += cnt

        elif sec == "wr" and len(fields) >= 3:
            name = fields[0]
            dur = safe_int(fields[1])
            cnt = safe_int(fields[2])
            if dur > 0 or cnt > 0:
                wakeup_reasons[name]["ms"] += dur
                wakeup_reasons[name]["count"] += cnt

        elif sec == "wua" and len(fields) >= 2:
            # Format: wua,<tag>,<count>
            tag = fields[0]
            cnt = safe_int(fields[1])
            if cnt > 0:
                uid_wakeup_alarms[uid][tag] += cnt

        elif sec == "nt" and len(fields) >= 4:
            net = uid_network[uid]
            net["mob_rx_bytes"] += safe_int(fields[0])
            net["mob_tx_bytes"] += safe_int(fields[1])
            net["wifi_rx_bytes"] += safe_int(fields[2])
            net["wifi_tx_bytes"] += safe_int(fields[3])
            if len(fields) >= 10:
                # Android batterystats --checkin reports mobile_radio_active_time in microseconds
                net["mob_active_ms"] += safe_int(fields[8]) // 1000
                net["mob_active_count"] += safe_int(fields[9])

        elif sec == "cpu" and len(fields) >= 2:
            uid_cpu[uid]["user_ms"] += safe_int(fields[0])
            uid_cpu[uid]["sys_ms"] += safe_int(fields[1])

    def uid_label(u: int) -> str:
        pkgs = uid_to_pkgs.get(u)
        if pkgs:
            return pkgs[0] if len(pkgs) == 1 else f"{pkgs[0]} (+{len(pkgs)-1})"
        if u == 0:
            return "root (uid 0)"
        if u == 1000:
            return "android.uid.system (uid 1000)"
        if u == 2000:
            return "com.android.shell (uid 2000)"
        return f"uid_{u}"

    return {
        "uid_to_pkgs": {str(k): v for k, v in uid_to_pkgs.items()},
        "uid_labels": {str(u): uid_label(u) for u in set(
            list(uid_to_pkgs.keys())
            + list(uid_power_mah.keys())
            + list(uid_partial_wl.keys())
            + list(uid_wakeup_alarms.keys())
            + list(uid_network.keys())
            + list(uid_cpu.keys())
        )},
        "bt": bt,
        "dc": dc,
        "screen_on_ms": screen_on_ms_checkin,
        "deep_doze_ms": deep_doze_ms_checkin,
        "light_doze_ms": light_doze_ms_checkin,
        "power_components_mah": dict(power_components),
        "uid_power_mah": {str(k): round(v, 3) for k, v in uid_power_mah.items()},
        "uid_partial_wl": {str(k): dict(v) for k, v in uid_partial_wl.items()},
        "kernel_wl": dict(kernel_wl),
        "wakeup_reasons": dict(wakeup_reasons),
        "uid_wakeup_alarms": {str(k): dict(v) for k, v in uid_wakeup_alarms.items()},
        "uid_network": {str(k): v for k, v in uid_network.items()},
        "uid_cpu": {str(k): v for k, v in uid_cpu.items()},
    }


def _android_uid_token_to_int(tok: str) -> Optional[int]:
    """Convert '1000' or 'u0a222' or 'u10a50' -> numeric UID (1000, 10222, 1010050)."""
    tok = tok.strip()
    if tok.isdigit():
        return int(tok)
    m = re.fullmatch(r"u(\d+)a(\d+)", tok)
    if m:
        return int(m.group(1)) * 100000 + 10000 + int(m.group(2))
    m = re.fullmatch(r"u(\d+)i(\d+)", tok)
    if m:
        return int(m.group(1)) * 100000 + 99000 + int(m.group(2))
    return None


def parse_charged_text(text: str) -> Dict[str, Any]:
    """
    Parse human-readable `dumpsys batterystats --charged` for Doze residency,
    screen-on/off discharge rates, cellular/Wi-Fi radio summary, and Android 14-17
    `Estimated power use (mAh):` (global + per-UID total & screen-off/doze).
    """
    info: Dict[str, Any] = {}

    def match_dur(pattern: str) -> Optional[int]:
        m = re.search(pattern, text)
        if not m:
            return None
        return parse_android_duration_ms(m.group(1))

    info["time_on_battery_ms"] = match_dur(r"Time on battery:\s*([0-9dhms ]+?)\s*\(")
    info["time_screen_off_ms"] = match_dur(r"Time on battery screen off:\s*([0-9dhms ]+?)\s*\(")
    info["screen_on_ms"] = match_dur(r"Screen on:\s*([0-9dhms ]+?)\s*\(")
    info["deep_doze_ms"] = (
        match_dur(r"Device idle mode enabled time:\s*([0-9dhms ]+?)\s*\(")
        or match_dur(r"Device full idling:\s*([0-9dhms ]+?)\s*\(")
        or match_dur(r"Idle mode full time:\s*([0-9dhms ]+?)\s*\(")
    )
    info["light_doze_ms"] = (
        match_dur(r"Device light idle mode enabled time:\s*([0-9dhms ]+?)\s*\(")
        or match_dur(r"Device light idling:\s*([0-9dhms ]+?)\s*\(")
        or match_dur(r"Idle mode light time:\s*([0-9dhms ]+?)\s*\(")
    )
    info["mobile_radio_active_ms"] = (
        match_dur(r"Mobile radio active time:\s*([0-9dhms ]+?)\s*\(")
        or match_dur(r"Cellular kernel active time:\s*([0-9dhms ]+?)\s*\(")
    )
    info["cellular_rx_ms"] = match_dur(r"Cellular Rx time:\s*([0-9dhms ]+?)\s*\(")
    info["cellular_sleep_ms"] = match_dur(r"Cellular Sleep time:\s*([0-9dhms ]+?)\s*\(")
    info["wifi_running_ms"] = (
        match_dur(r"Wi-Fi running time:\s*([0-9dhms ]+?)\s*\(")
        or match_dur(r"Wifi kernel active time:\s*([0-9dhms ]+?)\s*\(")
    )

    m = re.search(r"Device idle mode enabled count:\s*(\d+)", text) or re.search(r"Device full idling:\s*[^(\n]+\([^)]+\)\s*(\d+)x", text)
    if m:
        info["deep_doze_count"] = int(m.group(1))
    m = re.search(r"Device light idle mode enabled count:\s*(\d+)", text) or re.search(r"Device light idling:\s*[^(\n]+\([^)]+\)\s*(\d+)x", text)
    if m:
        info["light_doze_count"] = int(m.group(1))

    m = re.search(r"Estimated battery capacity:\s*([0-9.]+)\s*mAh", text)
    if m:
        info["capacity_mah"] = safe_float(m.group(1))
    m = re.search(r"Discharge:\s*([0-9.]+)\s*mAh", text)
    if m:
        info["discharge_mah_reported"] = safe_float(m.group(1))
    m = re.search(r"Screen off discharge:\s*([0-9.]+)\s*mAh", text)
    if m:
        info["screen_off_discharge_mah"] = safe_float(m.group(1))
    else:
        m = re.search(r"Screen off discharge:\s*(\d+)\s*\(?(?:.*?)\)?\s*$", text, re.MULTILINE)
        if m:
            info["screen_off_discharge_pct"] = int(m.group(1))
    m = re.search(r"Screen on discharge:\s*([0-9.]+)\s*mAh", text)
    if m:
        info["screen_on_discharge_mah"] = safe_float(m.group(1))
    else:
        m = re.search(r"Screen on discharge:\s*(\d+)", text)
        if m:
            info["screen_on_discharge_pct"] = int(m.group(1))
    m = re.search(r"Device deep doze discharge:\s*([0-9.]+)\s*mAh", text)
    if m:
        info["deep_doze_discharge_mah"] = safe_float(m.group(1))
    m = re.search(r"Cellular Battery drain:\s*([0-9.]+)\s*mAh", text)
    if m:
        info["cellular_battery_drain_mah"] = safe_float(m.group(1))
    m = re.search(r"Wifi Battery drain:\s*([0-9.]+)\s*mAh", text)
    if m:
        info["wifi_battery_drain_mah"] = safe_float(m.group(1))
    m = re.search(r"Screen off discharge rate \(%/hr\):\s*([0-9.]+)", text)
    if m:
        info["screen_off_pct_per_hr"] = safe_float(m.group(1))
    m = re.search(r"Screen on discharge rate \(%/hr\):\s*([0-9.]+)", text)
    if m:
        info["screen_on_pct_per_hr"] = safe_float(m.group(1))
    m = re.search(r"Signal levels:\s*(.+)", text)
    if m:
        info["signal_levels"] = m.group(1).strip()
    m = re.search(r"Radio types:\s*(.+)", text)
    if m:
        info["radio_types"] = m.group(1).strip()

    # Parse Android 14-17 `Estimated power use (mAh):` block
    charged_components: Dict[str, float] = {}
    charged_components_screen_off: Dict[str, float] = {}
    charged_uid_mah: Dict[str, float] = {}
    charged_uid_screen_off_mah: Dict[str, float] = {}

    in_est = False
    mode = None  # "global", "global_scroff", "uid"
    cur_uid: Optional[str] = None
    for line in text.splitlines():
        if "Estimated power use (mAh):" in line:
            in_est = True
            mode = None
            continue
        if not in_est:
            continue
        if not line.strip():
            break
        s = line.strip()
        if s == "Global":
            mode = "global"
            cur_uid = None
            continue
        if s == "(on battery, screen off/doze)":
            if cur_uid is None:
                mode = "global_scroff"
            continue
        if s.startswith("(on battery, screen on)") or s.startswith("(not on battery"):
            if cur_uid is None:
                mode = "global_other"
            continue
        m_uid = re.match(r"^UID\s+(\S+):\s+([0-9.eE+-]+)", s)
        if m_uid:
            uid_int = _android_uid_token_to_int(m_uid.group(1))
            cur_uid = str(uid_int) if uid_int is not None else m_uid.group(1)
            charged_uid_mah[cur_uid] = safe_float(m_uid.group(2))
            mode = "uid"
            continue
        if mode == "uid" and cur_uid is not None and s.startswith("(on battery, screen off/doze)"):
            # Sum all top-level component=val pairs (skipping sub-scopes like cpu:bg=)
            tot = 0.0
            for k, v in re.findall(r"\b([a-zA-Z0-9_]+)=([0-9.eE+-]+)", s):
                tot += safe_float(v)
            charged_uid_screen_off_mah[cur_uid] = round(tot, 3)
            continue
        if mode in ("global", "global_scroff"):
            m_comp = re.match(r"^([a-zA-Z0-9_]+):\s+([0-9.eE+-]+)", s)
            if m_comp and m_comp.group(1) != "Capacity":
                if mode == "global":
                    charged_components[m_comp.group(1)] = safe_float(m_comp.group(2))
                else:
                    charged_components_screen_off[m_comp.group(1)] = safe_float(m_comp.group(2))

    if charged_components:
        info["charged_power_components_mah"] = charged_components
    if charged_components_screen_off:
        info["charged_power_components_screen_off_mah"] = charged_components_screen_off
    if charged_uid_mah:
        info["charged_uid_power_mah"] = charged_uid_mah
    if charged_uid_screen_off_mah:
        info["charged_uid_screen_off_mah"] = charged_uid_screen_off_mah

    return {k: v for k, v in info.items() if v is not None}


def parse_deviceidle(text: str) -> Dict[str, Any]:
    state = None
    light_state = None
    user_whitelist: List[str] = []
    sys_whitelist_count = 0
    section = None
    for line in text.splitlines():
        s = line.strip()
        if s.startswith("mState="):
            state = s.split("=", 1)[1].split()[0]
        elif s.startswith("mLightState="):
            light_state = s.split("=", 1)[1].split()[0]
        elif s.startswith("Whitelist user apps:"):
            section = "user"
            continue
        elif s.startswith("Whitelist system apps:") or s.startswith("Whitelist (except idle) system apps:"):
            section = "sys"
            continue
        elif s.startswith("Whitelist ") or (s and not line.startswith("  ")):
            section = None
        if section == "user" and s:
            user_whitelist.append(s)
        elif section == "sys" and s:
            sys_whitelist_count += 1
    return {
        "state": state,
        "light_state": light_state,
        "user_whitelist": user_whitelist,
        "system_whitelist_count": sys_whitelist_count,
    }


def parse_power_wakelocks(text: str) -> List[str]:
    locks: List[str] = []
    in_wl = False
    for line in text.splitlines():
        if line.strip().startswith("Wake Locks:"):
            in_wl = True
            continue
        if in_wl:
            if not line.startswith("  ") or not line.strip():
                in_wl = False
                continue
            locks.append(line.strip())
    return locks


def parse_jobscheduler(text: str, spotlight: Sequence[str] = SPOTLIGHT_PACKAGES) -> Dict[str, Any]:
    """Extract job counts per package and full job details for spotlight packages."""
    pkg_counts: Dict[str, int] = defaultdict(int)
    spotlight_jobs: List[Dict[str, Any]] = []
    spot_set = set(spotlight)

    current_job: Optional[Dict[str, Any]] = None
    in_registered = False
    for line in text.splitlines():
        if line.startswith("Registered ") and "jobs:" in line:
            in_registered = True
            continue
        if in_registered and line and not line.startswith(" ") and not line.startswith("\t"):
            in_registered = False
        if not in_registered:
            continue
        m = re.match(r"^\s+JOB\s+#(u\d+a\d+|\d+)/(-?\d+):\s+\S+\s+([a-zA-Z0-9._]+)/(\S+)", line)
        if m:
            pkg = m.group(3)
            pkg_counts[pkg] += 1
            if pkg in spot_set:
                current_job = {
                    "uid": m.group(1),
                    "job_id": m.group(2),
                    "package": pkg,
                    "service": m.group(4),
                    "constraints": [],
                    "periodic": None,
                }
                spotlight_jobs.append(current_job)
            else:
                current_job = None
            continue
        if re.match(r"^\s+JOB\s+#", line):
            current_job = None
            continue
        if current_job is not None:
            s = line.strip()
            if s.startswith("Required constraints:"):
                current_job["constraints"].append(s.split(":", 1)[1].strip())
            elif s.startswith("Periodic:"):
                current_job["periodic"] = s.split(":", 1)[1].strip()
            elif s.startswith("Tag:"):
                current_job["tag"] = s.split(":", 1)[1].strip()

    top_pkgs = sorted(pkg_counts.items(), key=lambda kv: kv[1], reverse=True)[:15]
    return {
        "total_registered_jobs": sum(pkg_counts.values()),
        "top_packages": [{"package": k, "jobs": v} for k, v in top_pkgs],
        "spotlight_jobs": spotlight_jobs,
    }


def parse_ps_helper(ps_text: str) -> List[str]:
    hits = []
    for line in ps_text.splitlines():
        if "layer-agent-helper" in line or "AgentHelperMain" in line or "dev.mandel.layer" in line:
            hits.append(line.strip())
    return hits


# ---------------------------------------------------------------------------
# Summary & Markdown report generation
# ---------------------------------------------------------------------------

def build_summary(snap_dir: Path) -> Dict[str, Any]:
    meta_path = snap_dir / "meta.json"
    meta = json.loads(meta_path.read_text()) if meta_path.exists() else {"label": snap_dir.name}

    battery = parse_battery(read_maybe_gz(snap_dir / "battery.txt"))
    checkin = parse_checkin(read_maybe_gz(snap_dir / "batterystats_checkin.txt"))
    charged = parse_charged_text(read_maybe_gz(snap_dir / "batterystats_charged.txt"))
    deviceidle = parse_deviceidle(read_maybe_gz(snap_dir / "deviceidle.txt"))
    active_wakelocks = parse_power_wakelocks(read_maybe_gz(snap_dir / "power.txt"))
    jobs = parse_jobscheduler(read_maybe_gz(snap_dir / "jobscheduler.txt"))
    ps_hits = parse_ps_helper(read_maybe_gz(snap_dir / "ps.txt"))

    bt = checkin.get("bt", {})
    # Prefer --charged window when present (matches current unplug/charge cycle on Android 17)
    batt_rt_ms = charged.get("time_on_battery_ms") or bt.get("battery_realtime_ms") or 0
    scr_off_ms = charged.get("time_screen_off_ms") or bt.get("screen_off_realtime_ms") or 0
    scr_on_ms = charged.get("screen_on_ms")
    if scr_on_ms is None:
        scr_on_ms = checkin.get("screen_on_ms")
    if scr_on_ms is None:
        scr_on_ms = max(0, batt_rt_ms - scr_off_ms)

    capacity_mah = charged.get("capacity_mah") or bt.get("capacity_mah") or 0.0
    dc = checkin.get("dc", {})
    scr_on_mah = charged.get("screen_on_discharge_mah")
    scr_off_mah = charged.get("screen_off_discharge_mah")
    scr_on_pct = (
        round(100.0 * scr_on_mah / capacity_mah, 2)
        if (scr_on_mah is not None and capacity_mah > 0)
        else dc.get("screen_on_discharge_pct", charged.get("screen_on_discharge_pct"))
    )
    scr_off_pct = (
        round(100.0 * scr_off_mah / capacity_mah, 2)
        if (scr_off_mah is not None and capacity_mah > 0)
        else dc.get("screen_off_discharge_pct", charged.get("screen_off_discharge_pct"))
    )
    scr_on_rate = charged.get("screen_on_pct_per_hr")
    if scr_on_rate is None and scr_on_pct is not None and scr_on_ms > 0:
        scr_on_rate = round(scr_on_pct / (scr_on_ms / 3_600_000.0), 2)
    scr_off_rate = charged.get("screen_off_pct_per_hr")
    if scr_off_rate is None and scr_off_pct is not None and scr_off_ms > 0:
        scr_off_rate = round(scr_off_pct / (scr_off_ms / 3_600_000.0), 2)

    # On Android 17+, --checkin pwi values can be 0; merge --charged Estimated power use (mAh)
    if sum(checkin.get("power_components_mah", {}).values()) < 0.01 and charged.get("charged_power_components_mah"):
        checkin["power_components_mah"] = charged["charged_power_components_mah"]
    if sum(checkin.get("uid_power_mah", {}).values()) < 0.01 and charged.get("charged_uid_power_mah"):
        checkin["uid_power_mah"] = charged["charged_uid_power_mah"]
        for u in charged["charged_uid_power_mah"]:
            checkin["uid_labels"].setdefault(u, f"uid_{u}")
    if charged.get("charged_uid_screen_off_mah"):
        checkin["uid_screen_off_mah"] = charged["charged_uid_screen_off_mah"]
    if charged.get("charged_power_components_screen_off_mah"):
        checkin["power_components_screen_off_mah"] = charged["charged_power_components_screen_off_mah"]

    deep_doze_ms = charged.get("deep_doze_ms", 0)
    light_doze_ms = charged.get("light_doze_ms", 0)
    deep_doze_pct = round(100.0 * deep_doze_ms / scr_off_ms, 1) if scr_off_ms > 0 else 0.0
    light_doze_pct = round(100.0 * light_doze_ms / scr_off_ms, 1) if scr_off_ms > 0 else 0.0

    standby_buckets: Dict[str, str] = {}
    sb_text = read_maybe_gz(snap_dir / "standby_buckets.txt")
    for line in sb_text.splitlines():
        if "=" in line:
            p, b = line.split("=", 1)
            standby_buckets[p.strip()] = b.strip()

    return {
        "meta": meta,
        "battery": battery,
        "overview": {
            "battery_realtime_ms": batt_rt_ms,
            "screen_on_ms": scr_on_ms,
            "screen_off_ms": scr_off_ms,
            "screen_on_discharge_pct": scr_on_pct,
            "screen_off_discharge_pct": scr_off_pct,
            "screen_on_discharge_mah": scr_on_mah,
            "screen_off_discharge_mah": scr_off_mah,
            "deep_doze_discharge_mah": charged.get("deep_doze_discharge_mah"),
            "screen_on_pct_per_hr": scr_on_rate,
            "screen_off_pct_per_hr": scr_off_rate,
            "deep_doze_ms": deep_doze_ms,
            "deep_doze_pct_of_screen_off": deep_doze_pct,
            "deep_doze_count": charged.get("deep_doze_count"),
            "light_doze_ms": light_doze_ms,
            "light_doze_pct_of_screen_off": light_doze_pct,
            "light_doze_count": charged.get("light_doze_count"),
            "mobile_radio_active_ms": charged.get("mobile_radio_active_ms"),
            "cellular_rx_ms": charged.get("cellular_rx_ms"),
            "cellular_battery_drain_mah": charged.get("cellular_battery_drain_mah"),
            "wifi_battery_drain_mah": charged.get("wifi_battery_drain_mah"),
            "signal_levels": charged.get("signal_levels"),
            "radio_types": charged.get("radio_types"),
            "capacity_mah": capacity_mah or None,
        },
        "checkin": checkin,
        "deviceidle": deviceidle,
        "active_wakelocks": active_wakelocks,
        "jobs": jobs,
        "standby_buckets": standby_buckets,
        "ps_layer_hits": ps_hits,
    }


def _find_uids_for_package(checkin: Dict[str, Any], pkg: str) -> List[str]:
    hits = []
    for uid_str, pkgs in checkin.get("uid_to_pkgs", {}).items():
        if pkg in pkgs:
            hits.append(uid_str)
    return hits


def render_report_markdown(summary: Dict[str, Any]) -> str:
    meta = summary["meta"]
    bat = summary["battery"]
    ov = summary["overview"]
    ck = summary["checkin"]
    labels = ck.get("uid_labels", {})
    batt_hr = max(ov["battery_realtime_ms"] / 3_600_000.0, 1e-6)

    lines: List[str] = []
    lines.append(f"# Forensic Battery Audit — {meta.get('model', 'Unknown Device')} (`{meta.get('label', 'snapshot')}`)")
    lines.append(f"- **Captured:** {meta.get('captured_utc', 'unknown')} via `{meta.get('transport', 'unknown')}`")
    if meta.get("fingerprint"):
        lines.append(f"- **Build:** `{meta['fingerprint']}`")
    lines.append(
        f"- **Battery Now:** {bat.get('level', '?')}% | {bat.get('charge_mah', '?')} mAh | "
        f"{bat.get('voltage_v', '?')} V | {bat.get('temperature_c', '?')} °C | "
        f"cycles={bat.get('cycle_count', '?')}"
    )
    lines.append("")

    lines.append("## 1. Drain Rates & Doze Residency (Since Last Charge)")
    lines.append(f"- **Time on battery:** {fmt_duration(ov['battery_realtime_ms'])} "
                 f"(Screen ON: {fmt_duration(ov['screen_on_ms'])}, Screen OFF: {fmt_duration(ov['screen_off_ms'])})")
    lines.append(f"- **Screen-ON drain:** {ov.get('screen_on_pct_per_hr', '?')} %/hr "
                 f"(total {ov.get('screen_on_discharge_pct', '?')}%)")
    lines.append(f"- **Screen-OFF drain:** **{ov.get('screen_off_pct_per_hr', '?')} %/hr** "
                 f"(total {ov.get('screen_off_discharge_pct', '?')}%)")
    lines.append(f"- **Deep Doze:** {fmt_duration(ov['deep_doze_ms'])} "
                 f"(**{ov['deep_doze_pct_of_screen_off']}%** of screen-off, count={ov.get('deep_doze_count', '?')})")
    lines.append(f"- **Light Doze:** {fmt_duration(ov['light_doze_ms'])} "
                 f"({ov['light_doze_pct_of_screen_off']}% of screen-off, count={ov.get('light_doze_count', '?')})")
    if ov.get("mobile_radio_active_ms") is not None:
        mob_pct = round(100.0 * ov["mobile_radio_active_ms"] / max(ov["battery_realtime_ms"], 1), 1)
        lines.append(f"- **Cellular radio active:** {fmt_duration(ov['mobile_radio_active_ms'])} ({mob_pct}% of battery time)")
    if ov.get("signal_levels"):
        lines.append(f"- **Signal levels:** {ov['signal_levels']}")
    if ov.get("radio_types"):
        lines.append(f"- **Radio types:** {ov['radio_types']}")
    lines.append("")

    # Hardware power components
    comps = sorted(ck.get("power_components_mah", {}).items(), key=lambda kv: kv[1], reverse=True)
    if comps:
        lines.append("## 2. Hardware Component Power (mAh)")
        lines.append("| Component | mAh | mAh/hr |")
        lines.append("|---|---:|---:|")
        for comp, mah in comps[:15]:
            name = HARDWARE_COMPONENT_LABELS.get(comp, comp)
            lines.append(f"| {name} (`{comp}`) | {mah:.1f} | {mah / batt_hr:.1f} |")
        lines.append("")

    # Top 20 UIDs by mAh
    uids = sorted(ck.get("uid_power_mah", {}).items(), key=lambda kv: kv[1], reverse=True)
    if uids:
        lines.append("## 3. Top 20 Apps / UIDs by Estimated Power (mAh)")
        lines.append("| Rank | App / UID | mAh | mAh/hr | Partial WL | Wakeups | Mob Active | Mob Data |")
        lines.append("|---:|---|---:|---:|---:|---:|---:|---:|")
        for idx, (uid_str, mah) in enumerate(uids[:20], 1):
            wl_ms = sum(v["ms"] for v in ck.get("uid_partial_wl", {}).get(uid_str, {}).values())
            wua_cnt = sum(ck.get("uid_wakeup_alarms", {}).get(uid_str, {}).values())
            net = ck.get("uid_network", {}).get(uid_str, {})
            mob_act = net.get("mob_active_ms", 0)
            mob_bytes = net.get("mob_rx_bytes", 0) + net.get("mob_tx_bytes", 0)
            lines.append(
                f"| {idx} | `{labels.get(uid_str, uid_str)}` | {mah:.1f} | {mah / batt_hr:.2f} | "
                f"{fmt_duration(wl_ms)} | {wua_cnt} | {fmt_duration(mob_act)} | {fmt_bytes(mob_bytes)} |"
            )
        lines.append("")

    # Top 20 Partial Wakelocks
    all_pwl: List[Tuple[int, int, str, str]] = []
    for uid_str, wls in ck.get("uid_partial_wl", {}).items():
        for wl_name, d in wls.items():
            all_pwl.append((d["ms"], d["count"], labels.get(uid_str, uid_str), wl_name))
    all_pwl.sort(reverse=True)
    if all_pwl:
        lines.append("## 4. Top 20 Userspace Partial Wakelocks")
        lines.append("| Rank | App / UID | Wakelock | Duration | Count |")
        lines.append("|---:|---|---|---:|---:|")
        for idx, (ms, cnt, app_lbl, wl_name) in enumerate(all_pwl[:20], 1):
            lines.append(f"| {idx} | `{app_lbl}` | `{wl_name[:60]}` | {fmt_duration(ms)} | {cnt} |")
        lines.append("")

    # Top 20 Kernel Wakelocks
    kwls = sorted(ck.get("kernel_wl", {}).items(), key=lambda kv: kv[1]["ms"], reverse=True)
    if kwls:
        lines.append("## 5. Top 20 Kernel Wakelocks")
        lines.append("| Rank | Kernel Wakelock | Duration | Count |")
        lines.append("|---:|---|---:|---:|")
        for idx, (name, d) in enumerate(kwls[:20], 1):
            lines.append(f"| {idx} | `{name[:65]}` | {fmt_duration(d['ms'])} | {d['count']} |")
        lines.append("")

    # Top 20 Wakeup Alarms
    all_wua: List[Tuple[int, str, str]] = []
    for uid_str, tags in ck.get("uid_wakeup_alarms", {}).items():
        for tag, cnt in tags.items():
            all_wua.append((cnt, labels.get(uid_str, uid_str), tag))
    all_wua.sort(reverse=True)
    if all_wua:
        lines.append("## 6. Top 20 Alarm Wakeups")
        lines.append("| Rank | App / UID | Alarm Tag | Wakeups | /hr |")
        lines.append("|---:|---|---|---:|---:|")
        for idx, (cnt, app_lbl, tag) in enumerate(all_wua[:20], 1):
            lines.append(f"| {idx} | `{app_lbl}` | `{tag[:60]}` | {cnt} | {cnt / batt_hr:.1f} |")
        lines.append("")

    # Spotlight on Josh's apps + key background stack
    lines.append("## 7. Spotlight: Josh's Apps & Background Stack")
    lines.append("| Package | UID | mAh | Partial WL | Wakeups | Mob Active | Mob+WiFi Data | Bucket | Doze Exempt |")
    lines.append("|---|---|---:|---:|---:|---:|---:|---|---|")
    exempt = set(summary.get("deviceidle", {}).get("user_whitelist", []))
    buckets = summary.get("standby_buckets", {})
    for pkg in SPOTLIGHT_PACKAGES:
        uid_list = _find_uids_for_package(ck, pkg)
        if not uid_list:
            lines.append(f"| `{pkg}` | *(not in stats)* | — | — | — | — | — | {buckets.get(pkg, '?')} | {'YES' if pkg in exempt else 'no'} |")
            continue
        u = uid_list[0]
        mah = ck.get("uid_power_mah", {}).get(u, 0.0)
        wl_ms = sum(v["ms"] for v in ck.get("uid_partial_wl", {}).get(u, {}).values())
        wua = sum(ck.get("uid_wakeup_alarms", {}).get(u, {}).values())
        net = ck.get("uid_network", {}).get(u, {})
        mob_act = net.get("mob_active_ms", 0)
        tot_b = net.get("mob_rx_bytes", 0) + net.get("mob_tx_bytes", 0) + net.get("wifi_rx_bytes", 0) + net.get("wifi_tx_bytes", 0)
        lines.append(
            f"| `{pkg}` | `{u}` | {mah:.2f} | {fmt_duration(wl_ms)} | {wua} | "
            f"{fmt_duration(mob_act)} | {fmt_bytes(tot_b)} | {buckets.get(pkg, '?')} | {'YES' if pkg in exempt else 'no'} |"
        )
    lines.append("")

    # Doze allowlist + Active wakelocks + Jobs
    di = summary.get("deviceidle", {})
    lines.append("## 8. Doze Allowlist, Active Wakelocks & Scheduled Jobs")
    lines.append(f"- **Doze state now:** deep=`{di.get('state')}`, light=`{di.get('light_state')}`")
    lines.append(f"- **User Doze allowlist ({len(di.get('user_whitelist', []))} apps):** "
                 + (", ".join(f"`{p}`" for p in di.get("user_whitelist", [])) or "*(none)*"))
    lines.append(f"- **Active wakelocks right now ({len(summary.get('active_wakelocks', []))}):**")
    for wl in summary.get("active_wakelocks", [])[:15]:
        lines.append(f"  - `{wl}`")
    jb = summary.get("jobs", {})
    lines.append(f"- **Registered JobScheduler jobs:** {jb.get('total_registered_jobs', 0)} total")
    for sj in jb.get("spotlight_jobs", []):
        lines.append(
            f"  - `{sj['package']}` job #{sj['job_id']} ({sj['service']}) "
            f"periodic={sj.get('periodic')} constraints={sj.get('constraints')}"
        )
    if summary.get("ps_layer_hits"):
        lines.append("- **Layer / helper processes right now:**")
        for hit in summary["ps_layer_hits"][:10]:
            lines.append(f"  - `{hit}`")

    return "\n".join(lines) + "\n"


# ---------------------------------------------------------------------------
# Diff engine (A/B experiments without resetting batterystats!)
# ---------------------------------------------------------------------------

def compute_diff(sum_a: Dict[str, Any], sum_b: Dict[str, Any]) -> Dict[str, Any]:
    """Compute exact per-hour deltas between snapshot A (earlier) and snapshot B (later)."""
    ck_a, ck_b = sum_a["checkin"], sum_b["checkin"]
    ov_a, ov_b = sum_a["overview"], sum_b["overview"]
    bat_a, bat_b = sum_a["battery"], sum_b["battery"]

    dt_batt_ms = ov_b["battery_realtime_ms"] - ov_a["battery_realtime_ms"]
    if dt_batt_ms <= 0:
        # Fallback to wall clock timestamps if battery stats were reset between snapshots
        t_a = sum_a["meta"].get("epoch_ms", 0)
        t_b = sum_b["meta"].get("epoch_ms", 0)
        dt_batt_ms = max(t_b - t_a, 1)
        stats_reset = True
    else:
        stats_reset = False

    dt_hr = dt_batt_ms / 3_600_000.0
    dt_scr_on_ms = max(0, ov_b["screen_on_ms"] - ov_a["screen_on_ms"]) if not stats_reset else ov_b["screen_on_ms"]
    dt_scr_off_ms = max(0, ov_b["screen_off_ms"] - ov_a["screen_off_ms"]) if not stats_reset else ov_b["screen_off_ms"]
    dt_deep_doze_ms = max(0, ov_b["deep_doze_ms"] - ov_a["deep_doze_ms"]) if not stats_reset else ov_b["deep_doze_ms"]
    dt_light_doze_ms = max(0, ov_b["light_doze_ms"] - ov_a["light_doze_ms"]) if not stats_reset else ov_b["light_doze_ms"]

    pct_drop = (bat_a.get("level", 0) - bat_b.get("level", 0)) if ("level" in bat_a and "level" in bat_b) else None
    mah_drop = None
    if "charge_mah" in bat_a and "charge_mah" in bat_b:
        mah_drop = round(bat_a["charge_mah"] - bat_b["charge_mah"], 1)

    scr_off_pct_a = ov_a.get("screen_off_discharge_pct")
    scr_off_pct_b = ov_b.get("screen_off_discharge_pct")
    dt_scr_off_pct = (
        (scr_off_pct_b - scr_off_pct_a)
        if (scr_off_pct_a is not None and scr_off_pct_b is not None and not stats_reset)
        else None
    )

    labels = {**ck_a.get("uid_labels", {}), **ck_b.get("uid_labels", {})}
    all_uids = set(ck_a.get("uid_power_mah", {}).keys()) | set(ck_b.get("uid_power_mah", {}).keys()) | \
        set(ck_a.get("uid_partial_wl", {}).keys()) | set(ck_b.get("uid_partial_wl", {}).keys()) | \
        set(ck_a.get("uid_wakeup_alarms", {}).keys()) | set(ck_b.get("uid_wakeup_alarms", {}).keys())

    uid_deltas: List[Dict[str, Any]] = []
    for u in all_uids:
        mah_a = 0.0 if stats_reset else ck_a.get("uid_power_mah", {}).get(u, 0.0)
        mah_b = ck_b.get("uid_power_mah", {}).get(u, 0.0)
        d_mah = mah_b - mah_a

        wl_a = 0 if stats_reset else sum(v["ms"] for v in ck_a.get("uid_partial_wl", {}).get(u, {}).values())
        wl_b = sum(v["ms"] for v in ck_b.get("uid_partial_wl", {}).get(u, {}).values())
        d_wl_ms = wl_b - wl_a

        wua_a = 0 if stats_reset else sum(ck_a.get("uid_wakeup_alarms", {}).get(u, {}).values())
        wua_b = sum(ck_b.get("uid_wakeup_alarms", {}).get(u, {}).values())
        d_wua = wua_b - wua_a

        net_a = {} if stats_reset else ck_a.get("uid_network", {}).get(u, {})
        net_b = ck_b.get("uid_network", {}).get(u, {})
        d_mob_act = net_b.get("mob_active_ms", 0) - net_a.get("mob_active_ms", 0)
        d_mob_bytes = (net_b.get("mob_rx_bytes", 0) + net_b.get("mob_tx_bytes", 0)) - (
            net_a.get("mob_rx_bytes", 0) + net_a.get("mob_tx_bytes", 0)
        )
        d_wifi_bytes = (net_b.get("wifi_rx_bytes", 0) + net_b.get("wifi_tx_bytes", 0)) - (
            net_a.get("wifi_rx_bytes", 0) + net_a.get("wifi_tx_bytes", 0)
        )

        if abs(d_mah) < 1e-4 and d_wl_ms == 0 and d_wua == 0 and d_mob_act == 0:
            continue

        uid_deltas.append({
            "uid": u,
            "label": labels.get(u, f"uid_{u}"),
            "delta_mah": round(d_mah, 2),
            "mah_per_hr": round(d_mah / dt_hr, 2),
            "delta_wl_ms": d_wl_ms,
            "wl_ms_per_hr": round(d_wl_ms / dt_hr, 1),
            "delta_wakeups": d_wua,
            "wakeups_per_hr": round(d_wua / dt_hr, 2),
            "delta_mob_active_ms": d_mob_act,
            "mob_active_pct": round(100.0 * d_mob_act / dt_batt_ms, 2),
            "delta_mob_bytes": d_mob_bytes,
            "delta_wifi_bytes": d_wifi_bytes,
        })

    uid_deltas.sort(key=lambda r: (r["delta_mah"], r["delta_wl_ms"]), reverse=True)

    # Kernel wakelock deltas
    kwl_deltas: List[Dict[str, Any]] = []
    all_kwls = set(ck_a.get("kernel_wl", {}).keys()) | set(ck_b.get("kernel_wl", {}).keys())
    for name in all_kwls:
        a = {"ms": 0, "count": 0} if stats_reset else ck_a.get("kernel_wl", {}).get(name, {"ms": 0, "count": 0})
        b = ck_b.get("kernel_wl", {}).get(name, {"ms": 0, "count": 0})
        d_ms = b["ms"] - a["ms"]
        d_cnt = b["count"] - a["count"]
        if d_ms > 0 or d_cnt > 0:
            kwl_deltas.append({
                "name": name,
                "delta_ms": d_ms,
                "ms_per_hr": round(d_ms / dt_hr, 1),
                "delta_count": d_cnt,
            })
    kwl_deltas.sort(key=lambda r: r["delta_ms"], reverse=True)

    return {
        "snap_a": sum_a["meta"].get("label", "A"),
        "snap_b": sum_b["meta"].get("label", "B"),
        "stats_reset_detected": stats_reset,
        "dt_battery_ms": dt_batt_ms,
        "dt_hours": round(dt_hr, 3),
        "dt_screen_on_ms": dt_scr_on_ms,
        "dt_screen_off_ms": dt_scr_off_ms,
        "pct_drop": pct_drop,
        "pct_per_hr": round(pct_drop / dt_hr, 2) if pct_drop is not None else None,
        "mah_drop": mah_drop,
        "mah_per_hr": round(mah_drop / dt_hr, 1) if mah_drop is not None else None,
        "screen_off_pct_per_hr": round(dt_scr_off_pct / (dt_scr_off_ms / 3_600_000.0), 2)
        if (dt_scr_off_pct is not None and dt_scr_off_ms > 0) else None,
        "deep_doze_pct_of_screen_off": round(100.0 * dt_deep_doze_ms / dt_scr_off_ms, 1) if dt_scr_off_ms > 0 else 0.0,
        "light_doze_pct_of_screen_off": round(100.0 * dt_light_doze_ms / dt_scr_off_ms, 1) if dt_scr_off_ms > 0 else 0.0,
        "uid_deltas": uid_deltas,
        "kwl_deltas": kwl_deltas,
    }


def render_diff_markdown(diff: Dict[str, Any]) -> str:
    lines: List[str] = []
    lines.append(f"# Battery Audit Diff: `{diff['snap_a']}` -> `{diff['snap_b']}`")
    if diff["stats_reset_detected"]:
        lines.append("> **Note:** `batterystats` reset detected between snapshots; showing Snapshot B cumulative values over elapsed wall time.")
    lines.append(
        f"- **Window:** {fmt_duration(diff['dt_battery_ms'])} ({diff['dt_hours']:.2f} hr) | "
        f"Screen ON: {fmt_duration(diff['dt_screen_on_ms'])} | Screen OFF: {fmt_duration(diff['dt_screen_off_ms'])}"
    )
    lines.append(
        f"- **Battery Drop:** {diff.get('pct_drop', '?')}% (**{diff.get('pct_per_hr', '?')} %/hr**) | "
        f"Charge Counter: {diff.get('mah_drop', '?')} mAh (**{diff.get('mah_per_hr', '?')} mAh/hr**)"
    )
    lines.append(
        f"- **Screen-OFF Drain:** {diff.get('screen_off_pct_per_hr', '?')} %/hr | "
        f"**Deep Doze:** {diff['deep_doze_pct_of_screen_off']}% | **Light Doze:** {diff['light_doze_pct_of_screen_off']}%"
    )
    lines.append("")
    lines.append("## Top App / UID Deltas")
    lines.append("| App / UID | Δ mAh | mAh/hr | Δ Partial WL | WL/hr | Δ Wakeups | /hr | Mob Active % | Δ Mob Data |")
    lines.append("|---|---:|---:|---:|---:|---:|---:|---:|---:|")
    for r in diff["uid_deltas"][:20]:
        lines.append(
            f"| `{r['label']}` | {r['delta_mah']:.2f} | {r['mah_per_hr']:.2f} | "
            f"{fmt_duration(r['delta_wl_ms'])} | {fmt_duration(r['wl_ms_per_hr'])} | "
            f"{r['delta_wakeups']} | {r['wakeups_per_hr']:.1f} | {r['mob_active_pct']:.1f}% | "
            f"{fmt_bytes(r['delta_mob_bytes'])} |"
        )
    lines.append("")
    if diff["kwl_deltas"]:
        lines.append("## Top Kernel Wakelock Deltas")
        lines.append("| Kernel Wakelock | Δ Duration | /hr | Δ Count |")
        lines.append("|---|---:|---:|---:|")
        for r in diff["kwl_deltas"][:15]:
            lines.append(f"| `{r['name'][:65]}` | {fmt_duration(r['delta_ms'])} | {fmt_duration(r['ms_per_hr'])} | {r['delta_count']} |")
    return "\n".join(lines) + "\n"


# ---------------------------------------------------------------------------
# Snapshot capture command (STRICTLY READ-ONLY)
# ---------------------------------------------------------------------------

def cmd_snapshot(args: argparse.Namespace) -> int:
    transport = ShellTransport(mode=args.transport, serial=args.serial, layer_bin=args.layer_bin)

    model = transport.run("getprop ro.product.model", timeout=15).strip()
    device = transport.run("getprop ro.product.device", timeout=15).strip()
    fingerprint = transport.run("getprop ro.build.fingerprint", timeout=15).strip()

    if args.expect_model and model != args.expect_model:
        raise RuntimeError(
            f"Safety guard tripped: expected model {args.expect_model!r}, got {model!r} (device={device!r}). Aborting!"
        )

    now_utc = dt.datetime.now(dt.timezone.utc)
    ts = now_utc.strftime("%Y%m%d-%H%M%S")
    safe_label = re.sub(r"[^a-zA-Z0-9._-]+", "-", args.label or "snap").strip("-") or "snap"
    out_root = Path(args.out_dir).expanduser()
    snap_dir = out_root / f"{ts}-{safe_label}"
    snap_dir.mkdir(parents=True, exist_ok=True)

    captures: List[Tuple[str, str, int]] = [
        ("battery.txt.gz", "dumpsys battery", 20),
        ("batterystats_charged.txt.gz", "dumpsys batterystats --charged", 90),
        ("batterystats_checkin.txt.gz", "dumpsys batterystats --checkin", 90),
        ("jobscheduler.txt.gz", "dumpsys jobscheduler", 45),
        ("alarm.txt.gz", "dumpsys alarm", 45),
        ("power.txt.gz", "dumpsys power", 30),
        ("deviceidle.txt.gz", "dumpsys deviceidle", 30),
        ("services.txt.gz", "dumpsys activity services", 45),
        ("ps.txt.gz", "ps -ef; echo '---TOP---'; top -b -n 1 2>/dev/null || true", 30),
    ]

    for fname, cmd, timeout in captures:
        sys.stderr.write(f"[battery-audit] capturing {fname} ...\n")
        data = transport.run(cmd, timeout=timeout)
        write_gz(snap_dir / fname, data)

    # Standby buckets for spotlight packages (read-only)
    sb_cmds = " ; ".join(f"echo -n '{p}='; am get-standby-bucket {p} 2>/dev/null || echo unknown" for p in SPOTLIGHT_PACKAGES)
    sb_out = transport.run(sb_cmds, timeout=30)
    write_gz(snap_dir / "standby_buckets.txt.gz", sb_out)

    meta = {
        "label": safe_label,
        "captured_utc": now_utc.isoformat(),
        "epoch_ms": int(now_utc.timestamp() * 1000),
        "transport": transport.mode,
        "model": model,
        "device": device,
        "fingerprint": fingerprint,
    }
    (snap_dir / "meta.json").write_text(json.dumps(meta, indent=2) + "\n")

    summary = build_summary(snap_dir)
    (snap_dir / "summary.json").write_text(json.dumps(summary, indent=2) + "\n")
    report_md = render_report_markdown(summary)
    (snap_dir / "report.md").write_text(report_md)

    print(report_md)
    sys.stderr.write(f"[battery-audit] saved snapshot to {snap_dir}\n")
    return 0


def cmd_report(args: argparse.Namespace) -> int:
    snap_dir = Path(args.snapshot_dir).expanduser()
    summary = build_summary(snap_dir)
    print(render_report_markdown(summary))
    return 0


def cmd_diff(args: argparse.Namespace) -> int:
    sum_a = build_summary(Path(args.snap_a).expanduser())
    sum_b = build_summary(Path(args.snap_b).expanduser())
    diff = compute_diff(sum_a, sum_b)
    if args.json:
        print(json.dumps(diff, indent=2))
    else:
        print(render_diff_markdown(diff))
    return 0


# ---------------------------------------------------------------------------
# Built-in unit tests (`battery-audit.py selftest`)
# ---------------------------------------------------------------------------

class _SelfTests(unittest.TestCase):
    SAMPLE_BATTERY_A = """Current Battery Service state:
  AC powered: false
  USB powered: false
  Wireless powered: false
  status: 3
  health: 2
  present: true
  level: 82
  scale: 100
  voltage: 4120
  temperature: 295
  technology: Li-ion
  Charge counter: 3800000
  Cycle count: 14
"""
    SAMPLE_BATTERY_B = """Current Battery Service state:
  AC powered: false
  USB powered: false
  status: 3
  level: 74
  scale: 100
  voltage: 4010
  temperature: 280
  Charge counter: 3400000
  Cycle count: 14
"""
    SAMPLE_CHECKIN_A = "\n".join([
        "9,0,i,uid,10250,dev.mandel.layer",
        "9,0,i,uid,10251,dev.mandel.layer.pods",
        "9,0,i,uid,10300,com.tailscale.ipn",
        "9,0,l,bt,1,3600000,1200000,3600000,1200000,1700000000000,3000000,600000,4650",
        "9,0,l,dc,8,8,5,3,370000,370000,140000,40000",
        "9,0,l,pwi,cell,60.0",
        "9,0,l,pwi,scrn,90.0",
        "9,10250,l,pwi,uid,25.5",
        "9,10251,l,pwi,uid,12.0",
        "9,10300,l,pwi,uid,18.0",
        "9,10250,l,wl,RemoteDoorTunnel,0,f,0,120000,p,40,0,w,0",
        "9,10251,l,wl,ExoPlayer:WakeLock,0,f,0,60000,p,10,0,w,0",
        "9,0,l,kwl,rmnet_ipa,240000,150",
        "9,10250,l,wua,*walarm*:dev.mandel.layer.NIGHTLY,1",
        "9,10250,l,nt,100000,50000,0,0,200,150,0,0,180000,30",
    ])
    SAMPLE_CHECKIN_B = "\n".join([
        "9,0,i,uid,10250,dev.mandel.layer",
        "9,0,i,uid,10251,dev.mandel.layer.pods",
        "9,0,i,uid,10300,com.tailscale.ipn",
        "9,0,l,bt,1,10800000,2400000,10800000,2400000,1700000000000,10200000,1800000,4650",
        "9,0,l,dc,16,16,5,11,740000,740000,510000,120000",
        "9,0,l,pwi,cell,190.0",
        "9,0,l,pwi,scrn,90.0",
        "9,10250,l,pwi,uid,85.5",
        "9,10251,l,pwi,uid,22.0",
        "9,10300,l,pwi,uid,48.0",
        "9,10250,l,wl,RemoteDoorTunnel,0,f,0,720000,p,240,0,w,0",
        "9,10251,l,wl,ExoPlayer:WakeLock,0,f,0,60000,p,10,0,w,0",
        "9,0,l,kwl,rmnet_ipa,840000,650",
        "9,10250,l,wua,*walarm*:dev.mandel.layer.NIGHTLY,1",
        "9,10250,l,wua,*walarm*:remote-door-expiry,2",
        "9,10250,l,nt,500000,250000,0,0,900,700,0,0,1980000,330",
    ])
    SAMPLE_CHARGED_A = """
  Time on battery: 1h 0m 0s 0ms (100.0%) realtime, 20m 0s 0ms (33.3%) uptime
  Time on battery screen off: 50m 0s 0ms (83.3%) realtime, 10m 0s 0ms (16.7%) uptime
  Screen on: 10m 0s 0ms (16.7%) 1x, Interactive: 10m 0s 0ms (16.7%)
  Device idle mode enabled time: 25m 0s 0ms (41.7%)
  Device idle mode enabled count: 1
  Device light idle mode enabled time: 10m 0s 0ms (16.7%)
  Device light idle mode enabled count: 2
  Mobile radio active time: 12m 0s 0ms (20.0%) 30x
  Screen off discharge: 3 (3.6%/hr)
  Screen off discharge rate (%/hr): 3.60
  Screen on discharge rate (%/hr): 30.00
"""
    SAMPLE_CHARGED_B = """
  Time on battery: 3h 0m 0s 0ms (100.0%) realtime, 40m 0s 0ms (22.2%) uptime
  Time on battery screen off: 2h 50m 0s 0ms (94.4%) realtime, 30m 0s 0ms (16.7%) uptime
  Screen on: 10m 0s 0ms (5.6%) 1x, Interactive: 10m 0s 0ms (5.6%)
  Device idle mode enabled time: 1h 25m 0s 0ms (47.2%)
  Device idle mode enabled count: 3
  Device light idle mode enabled time: 40m 0s 0ms (22.2%)
  Device light idle mode enabled count: 5
  Mobile radio active time: 1h 12m 0s 0ms (40.0%) 330x
  Screen off discharge: 11 (3.88%/hr)
  Screen off discharge rate (%/hr): 3.88
  Screen on discharge rate (%/hr): 30.00
"""

    def test_duration_parser(self) -> None:
        self.assertEqual(parse_android_duration_ms("1d 2h 3m 4s 56ms"), 93784056)
        self.assertEqual(parse_android_duration_ms("45m 12s"), 2712000)
        self.assertEqual(parse_android_duration_ms("0"), 0)

    def test_snapshot_report_and_diff(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            dir_a = root / "snap-a"
            dir_b = root / "snap-b"
            for d, bat, ck, ch, lbl in [
                (dir_a, self.SAMPLE_BATTERY_A, self.SAMPLE_CHECKIN_A, self.SAMPLE_CHARGED_A, "door-off"),
                (dir_b, self.SAMPLE_BATTERY_B, self.SAMPLE_CHECKIN_B, self.SAMPLE_CHARGED_B, "door-on"),
            ]:
                d.mkdir()
                (d / "meta.json").write_text(json.dumps({"label": lbl, "model": "Pixel 11 Pro Fold", "captured_utc": "2026-12-19T00:00:00Z"}))
                write_gz(d / "battery.txt.gz", bat)
                write_gz(d / "batterystats_checkin.txt.gz", ck)
                write_gz(d / "batterystats_charged.txt.gz", ch)
                write_gz(d / "deviceidle.txt.gz", "mState=IDLE\nmLightState=IDLE\nWhitelist user apps:\n  dev.mandel.layer\n")
                write_gz(d / "power.txt.gz", "Wake Locks: size=1\n  PARTIAL_WAKE_LOCK 'RemoteDoor' ACQ=-10s\n")
                write_gz(d / "jobscheduler.txt.gz", "Registered 1 jobs:\n  JOB #u0a250/1: abcd dev.mandel.layer/.SyncWorker\n    Required constraints: CONNECTIVITY\n")
                write_gz(d / "standby_buckets.txt.gz", "dev.mandel.layer=10\ndev.mandel.layer.pods=20\n")

            sum_a = build_summary(dir_a)
            sum_b = build_summary(dir_b)
            md = render_report_markdown(sum_b)
            self.assertIn("Pixel 11 Pro Fold", md)
            self.assertIn("dev.mandel.layer", md)
            self.assertIn("rmnet_ipa", md)

            diff = compute_diff(sum_a, sum_b)
            self.assertFalse(diff["stats_reset_detected"])
            self.assertAlmostEqual(diff["dt_hours"], 2.0, places=3)
            self.assertEqual(diff["pct_drop"], 8)
            self.assertAlmostEqual(diff["pct_per_hr"], 4.0, places=2)
            self.assertAlmostEqual(diff["mah_drop"], 400.0, places=1)
            self.assertAlmostEqual(diff["mah_per_hr"], 200.0, places=1)
            self.assertAlmostEqual(diff["deep_doze_pct_of_screen_off"], 50.0, places=1)

            top = diff["uid_deltas"][0]
            self.assertEqual(top["label"], "dev.mandel.layer")
            self.assertAlmostEqual(top["delta_mah"], 60.0, places=2)
            self.assertAlmostEqual(top["mah_per_hr"], 30.0, places=2)
            self.assertEqual(top["delta_wl_ms"], 600000)
            self.assertEqual(top["delta_wakeups"], 2)

            diff_md = render_diff_markdown(diff)
            self.assertIn("door-off", diff_md)
            self.assertIn("door-on", diff_md)
            self.assertIn("dev.mandel.layer", diff_md)


def cmd_selftest(_args: argparse.Namespace) -> int:
    suite = unittest.defaultTestLoader.loadTestsFromTestCase(_SelfTests)
    runner = unittest.TextTestRunner(verbosity=2)
    res = runner.run(suite)
    return 0 if res.wasSuccessful() else 1


def main(argv: Optional[Sequence[str]] = None) -> int:
    parser = argparse.ArgumentParser(description="Read-only forensic Android battery audit & A/B diff tool")
    sub = parser.add_subparsers(dest="cmd", required=True)

    p_snap = sub.add_parser("snapshot", help="Capture a read-only forensic battery snapshot")
    p_snap.add_argument("--label", default="snap", help="Short label for this snapshot (e.g. overnight-1)")
    p_snap.add_argument("--out-dir", default=str(DEFAULT_ARCHIVE_DIR), help="Directory to store snapshots")
    p_snap.add_argument("--transport", choices=["auto", "layer", "adb"], default="auto")
    p_snap.add_argument("--serial", default=None, help="ADB serial (implies --transport adb)")
    p_snap.add_argument("--layer-bin", default=DEFAULT_LAYER_BIN, help="Path to layer CLI binary")
    p_snap.add_argument("--expect-model", default=None, help="Safety check: abort if ro.product.model != this")
    p_snap.set_defaults(func=cmd_snapshot)

    p_rep = sub.add_parser("report", help="Render Markdown report from a saved snapshot directory")
    p_rep.add_argument("snapshot_dir", help="Path to saved snapshot directory")
    p_rep.set_defaults(func=cmd_report)

    p_diff = sub.add_parser("diff", help="Compute exact per-hour deltas between two snapshots")
    p_diff.add_argument("snap_a", help="Earlier snapshot directory")
    p_diff.add_argument("snap_b", help="Later snapshot directory")
    p_diff.add_argument("--json", action="store_true", help="Emit JSON instead of Markdown")
    p_diff.set_defaults(func=cmd_diff)

    p_test = sub.add_parser("selftest", help="Run built-in parser & diff unit tests")
    p_test.set_defaults(func=cmd_selftest)

    args = parser.parse_args(argv)
    return args.func(args)


if __name__ == "__main__":
    sys.exit(main())
