#!/usr/bin/env python3
"""
NetLock Tailscale Sync Server (zero external dependencies).

Synchronizes ALL_DEVICES schedules, delay policy, hardening settings,
Private DNS policy, and pending loosening intents across your Android devices
over your Tailscale network. Kill Switches are never stored or synced.
"""

from __future__ import annotations

import argparse
import hmac
import ipaddress
import json
import os
import secrets
import shutil
import subprocess
import threading
import time
from http import HTTPStatus
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import Any

TOMBSTONE_RETENTION_MS = 90 * 24 * 60 * 60 * 1000
TAILSCALE_IPV4_NET = ipaddress.ip_network("100.64.0.0/10")
TAILSCALE_IPV6_NET = ipaddress.ip_network("fd7a:115c:a1e0::/48")


def is_tailnet_or_loopback(ip_str: str) -> bool:
    """Return True if [ip_str] is loopback or within Tailscale CGNAT/ULA ranges."""
    try:
        raw = ip_str.split("%", 1)[0].strip()
        addr = ipaddress.ip_address(raw)
        if isinstance(addr, ipaddress.IPv6Address) and addr.ipv4_mapped is not None:
            addr = addr.ipv4_mapped
        if addr.is_loopback:
            return True
        if isinstance(addr, ipaddress.IPv4Address):
            return addr in TAILSCALE_IPV4_NET
        return addr in TAILSCALE_IPV6_NET
    except ValueError:
        return False


def now_epoch_ms() -> int:
    return int(time.time() * 1000)


def atomic_write_json(path: Path, data: dict[str, Any]) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp_path = path.with_suffix(path.suffix + ".tmp")
    tmp_path.write_text(json.dumps(data, indent=2, sort_keys=True), encoding="utf-8")
    os.replace(tmp_path, path)


def prune_tombstones(tombstones: dict[str, int], current_ms: int) -> dict[str, int]:
    cutoff = current_ms - TOMBSTONE_RETENTION_MS
    return {k: int(v) for k, v in tombstones.items() if int(v) >= cutoff}


class SyncStore:
    """Thread-safe JSON-backed state store for NetLock sync."""

    def __init__(
        self,
        data_dir: Path,
        token_override: str | None = None,
        auth_mode: str = "tailnet",
    ) -> None:
        self.data_dir = Path(data_dir)
        self.data_dir.mkdir(parents=True, exist_ok=True)
        self.state_path = self.data_dir / "sync_state.json"
        self.config_path = self.data_dir / "sync_config.json"
        self._lock = threading.Lock()
        self.auth_mode = auth_mode
        self.token = self._load_or_create_token(token_override)
        self.state = self._load_state()

    def _load_or_create_token(self, token_override: str | None) -> str:
        if token_override:
            token = token_override.strip()
            atomic_write_json(self.config_path, {"token": token})
            return token
        if self.config_path.exists():
            try:
                raw = json.loads(self.config_path.read_text(encoding="utf-8"))
                existing = str(raw.get("token", "")).strip()
                if existing:
                    return existing
            except Exception:
                pass
        token = secrets.token_urlsafe(24)
        atomic_write_json(self.config_path, {"token": token})
        return token

    def _default_state(self) -> dict[str, Any]:
        return {
            "revision": 0,
            "schedules": {},
            "deletedScheduleIds": {},
            "delayMinutes": None,
            "delayUpdatedAtEpochMs": 0,
            "hardening": None,
            "hardeningUpdatedAtEpochMs": 0,
            "privateDns": None,
            "privateDnsUpdatedAtEpochMs": 0,
            "allowedInternetPackages": None,
            "allowedInternetAppsUpdatedAtEpochMs": 0,
            "pendingIntents": {},
            "cancelledPendingIds": {},
            "knownDevices": {},
        }

    def _load_state(self) -> dict[str, Any]:
        if not self.state_path.exists():
            return self._default_state()
        try:
            loaded = json.loads(self.state_path.read_text(encoding="utf-8"))
            state = self._default_state()
            state.update(loaded)
            return state
        except Exception:
            return self._default_state()

    def health(self) -> dict[str, Any]:
        with self._lock:
            return {
                "ok": True,
                "serverTimeEpochMs": now_epoch_ms(),
                "revision": int(self.state["revision"]),
            }

    def get_bundle(self) -> dict[str, Any]:
        with self._lock:
            return self._bundle_unlocked(now_epoch_ms())

    def merge_push(self, payload: dict[str, Any]) -> dict[str, Any]:
        with self._lock:
            current_ms = now_epoch_ms()

            # 1. Merge deleted schedule tombstones
            deleted_scheds: dict[str, int] = dict(self.state["deletedScheduleIds"])
            for sched_id, ts in (payload.get("deletedScheduleIds") or {}).items():
                ts_int = int(ts)
                if sched_id not in deleted_scheds or ts_int > deleted_scheds[sched_id]:
                    deleted_scheds[sched_id] = ts_int
            deleted_scheds = prune_tombstones(deleted_scheds, current_ms)

            # 2. Merge ALL_DEVICES schedules
            schedules: dict[str, dict[str, Any]] = dict(self.state["schedules"])
            for sched in payload.get("schedules") or []:
                sched_id = str(sched.get("id", "")).strip()
                if not sched_id:
                    continue
                sched_copy = dict(sched)
                sched_copy["scope"] = "ALL_DEVICES"
                incoming_ts = int(sched_copy.get("updatedAtEpochMs", 0))
                tomb_ts = deleted_scheds.get(sched_id)
                if tomb_ts is not None and tomb_ts >= incoming_ts:
                    continue
                existing = schedules.get(sched_id)
                if existing is None or incoming_ts >= int(existing.get("updatedAtEpochMs", 0)):
                    schedules[sched_id] = sched_copy

            # Apply tombstones to stored schedules
            for sched_id in list(schedules.keys()):
                tomb_ts = deleted_scheds.get(sched_id)
                if tomb_ts is not None and tomb_ts >= int(schedules[sched_id].get("updatedAtEpochMs", 0)):
                    del schedules[sched_id]

            self.state["deletedScheduleIds"] = deleted_scheds
            self.state["schedules"] = schedules

            # 3. Merge delayMinutes (only when provided)
            incoming_delay = payload.get("delayMinutes")
            incoming_delay_ts = int(payload.get("delayUpdatedAtEpochMs") or 0)
            if incoming_delay is not None:
                if self.state["delayMinutes"] is None or incoming_delay_ts >= int(self.state["delayUpdatedAtEpochMs"]):
                    self.state["delayMinutes"] = int(incoming_delay)
                    self.state["delayUpdatedAtEpochMs"] = incoming_delay_ts

            # 4. Merge hardening (only when provided)
            incoming_hardening = payload.get("hardening")
            incoming_hardening_ts = int(payload.get("hardeningUpdatedAtEpochMs") or 0)
            if incoming_hardening is not None:
                if self.state["hardening"] is None or incoming_hardening_ts >= int(self.state["hardeningUpdatedAtEpochMs"]):
                    self.state["hardening"] = incoming_hardening
                    self.state["hardeningUpdatedAtEpochMs"] = incoming_hardening_ts

            # 5. Merge privateDns (only when provided)
            incoming_dns = payload.get("privateDns")
            incoming_dns_ts = int(payload.get("privateDnsUpdatedAtEpochMs") or 0)
            if incoming_dns is not None:
                if self.state["privateDns"] is None or incoming_dns_ts >= int(self.state["privateDnsUpdatedAtEpochMs"]):
                    self.state["privateDns"] = incoming_dns
                    self.state["privateDnsUpdatedAtEpochMs"] = incoming_dns_ts

            # 5b. Merge allowedInternetPackages (only when provided)
            incoming_allowed = payload.get("allowedInternetPackages")
            incoming_allowed_ts = int(payload.get("allowedInternetAppsUpdatedAtEpochMs") or 0)
            if incoming_allowed is not None:
                if (
                    self.state["allowedInternetPackages"] is None
                    or incoming_allowed_ts >= int(self.state["allowedInternetAppsUpdatedAtEpochMs"])
                ):
                    self.state["allowedInternetPackages"] = sorted({str(p) for p in incoming_allowed if str(p).strip()})
                    self.state["allowedInternetAppsUpdatedAtEpochMs"] = incoming_allowed_ts

            # 6. Merge cancelled pending tombstones + pending intents
            cancelled: dict[str, int] = dict(self.state["cancelledPendingIds"])
            for pid, ts in (payload.get("cancelledPendingIds") or {}).items():
                ts_int = int(ts)
                if pid not in cancelled or ts_int > cancelled[pid]:
                    cancelled[pid] = ts_int
            cancelled = prune_tombstones(cancelled, current_ms)

            intents: dict[str, dict[str, Any]] = dict(self.state["pendingIntents"])
            for intent in payload.get("pendingIntents") or []:
                pid = str(intent.get("id", "")).strip()
                if not pid or pid in cancelled:
                    continue
                if pid not in intents:
                    intents[pid] = dict(intent)

            for pid in list(intents.keys()):
                if pid in cancelled:
                    del intents[pid]

            self.state["cancelledPendingIds"] = cancelled
            self.state["pendingIntents"] = intents

            # 7. Track device check-in and bump revision
            dev_label = str(payload.get("deviceName") or payload.get("deviceId") or "unknown").strip()
            self.state["knownDevices"][dev_label] = current_ms
            self.state["revision"] = int(self.state["revision"]) + 1

            atomic_write_json(self.state_path, self.state)
            return self._bundle_unlocked(current_ms)

    def _bundle_unlocked(self, current_ms: int) -> dict[str, Any]:
        return {
            "revision": int(self.state["revision"]),
            "serverTimeEpochMs": current_ms,
            "schedules": list(self.state["schedules"].values()),
            "deletedScheduleIds": dict(self.state["deletedScheduleIds"]),
            "delayMinutes": self.state["delayMinutes"],
            "delayUpdatedAtEpochMs": int(self.state["delayUpdatedAtEpochMs"]),
            "hardening": self.state["hardening"],
            "hardeningUpdatedAtEpochMs": int(self.state["hardeningUpdatedAtEpochMs"]),
            "privateDns": self.state["privateDns"],
            "privateDnsUpdatedAtEpochMs": int(self.state["privateDnsUpdatedAtEpochMs"]),
            "allowedInternetPackages": self.state["allowedInternetPackages"],
            "allowedInternetAppsUpdatedAtEpochMs": int(self.state["allowedInternetAppsUpdatedAtEpochMs"]),
            "pendingIntents": list(self.state["pendingIntents"].values()),
            "cancelledPendingIds": dict(self.state["cancelledPendingIds"]),
            "knownDevices": dict(self.state["knownDevices"]),
        }


class NetLockRequestHandler(BaseHTTPRequestHandler):
    server_version = "NetLockSync/1.0"

    @property
    def store(self) -> SyncStore:
        return self.server.sync_store  # type: ignore[attr-defined]

    def log_message(self, format: str, *args: Any) -> None:
        timestamp = time.strftime("%Y-%m-%d %H:%M:%S")
        print(f"[{timestamp}] {self.address_string()} - {format % args}")

    def _check_auth(self) -> bool:
        if self.store.auth_mode == "tailnet" and is_tailnet_or_loopback(self.client_address[0]):
            return True
        auth_header = self.headers.get("Authorization", "")
        if not auth_header.startswith("Bearer "):
            self._send_json(HTTPStatus.UNAUTHORIZED, {"error": "Missing Bearer token"})
            return False
        provided = auth_header[len("Bearer "):].strip()
        if not hmac.compare_digest(provided, self.store.token):
            self._send_json(HTTPStatus.UNAUTHORIZED, {"error": "Invalid Bearer token"})
            return False
        return True

    def _send_json(self, status: HTTPStatus, payload: dict[str, Any]) -> None:
        encoded = json.dumps(payload).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(encoded)))
        self.end_headers()
        self.wfile.write(encoded)

    def do_GET(self) -> None:
        if not self._check_auth():
            return
        if self.path == "/health":
            self._send_json(HTTPStatus.OK, self.store.health())
        elif self.path == "/v1/sync":
            self._send_json(HTTPStatus.OK, self.store.get_bundle())
        else:
            self._send_json(HTTPStatus.NOT_FOUND, {"error": "Not found"})

    def do_POST(self) -> None:
        if not self._check_auth():
            return
        if self.path != "/v1/sync":
            self._send_json(HTTPStatus.NOT_FOUND, {"error": "Not found"})
            return
        try:
            length = int(self.headers.get("Content-Length", "0"))
        except ValueError:
            self._send_json(HTTPStatus.BAD_REQUEST, {"error": "Invalid Content-Length"})
            return
        if length <= 0 or length > 2 * 1024 * 1024:
            self._send_json(HTTPStatus.BAD_REQUEST, {"error": "Payload empty or too large"})
            return
        try:
            raw = self.rfile.read(length).decode("utf-8")
            payload = json.loads(raw)
            if not isinstance(payload, dict):
                raise ValueError("JSON body must be an object")
        except Exception as exc:
            self._send_json(HTTPStatus.BAD_REQUEST, {"error": f"Invalid JSON: {exc}"})
            return

        bundle = self.store.merge_push(payload)
        self._send_json(HTTPStatus.OK, bundle)


def create_server(
    host: str,
    port: int,
    data_dir: Path,
    token: str | None = None,
    auth_mode: str = "tailnet",
) -> ThreadingHTTPServer:
    store = SyncStore(data_dir=data_dir, token_override=token, auth_mode=auth_mode)
    httpd = ThreadingHTTPServer((host, port), NetLockRequestHandler)
    httpd.sync_store = store  # type: ignore[attr-defined]
    return httpd


def detect_tailscale_ip() -> str | None:
    ts = shutil.which("tailscale")
    if not ts:
        return None
    try:
        out = subprocess.check_output([ts, "ip", "-4"], text=True, timeout=3).strip()
        return out.splitlines()[0].strip() if out else None
    except Exception:
        return None


def main() -> None:
    default_data_dir = Path(__file__).resolve().parent / "data"
    parser = argparse.ArgumentParser(description="NetLock Tailscale Sync Server")
    parser.add_argument("--host", default="0.0.0.0", help="Bind address (default: 0.0.0.0)")
    parser.add_argument("--port", type=int, default=8765, help="TCP port (default: 8765)")
    parser.add_argument("--data-dir", type=Path, default=default_data_dir, help="Directory for state JSON files")
    parser.add_argument("--token", default=None, help="Optional fixed Bearer token")
    parser.add_argument(
        "--auth-mode",
        choices=["tailnet", "token"],
        default=None,
        help="Auth mode: 'tailnet' (default, trusts Tailscale/loopback IPs without token) or 'token'",
    )
    args = parser.parse_args()

    auth_mode = args.auth_mode or ("token" if args.token else "tailnet")
    httpd = create_server(args.host, args.port, args.data_dir, args.token, auth_mode=auth_mode)
    store: SyncStore = httpd.sync_store  # type: ignore[attr-defined]
    ts_ip = detect_tailscale_ip()

    print("=== NetLock Tailscale Sync Server ===")
    print(f"Data directory : {args.data_dir}")
    print(f"Listening on   : http://{args.host}:{args.port}")
    if ts_ip:
        print(f"Tailscale URL  : http://{ts_ip}:{args.port}")
    if auth_mode == "tailnet":
        print("Auth mode      : tailnet (Tailscale devices accepted automatically; no token required)")
    else:
        print("Auth mode      : token (Bearer token required)")
        print(f"Bearer Token   : {store.token}")
    print("Press Ctrl+C to stop.")
    try:
        httpd.serve_forever()
    except KeyboardInterrupt:
        print("\nShutting down NetLock sync server...")
    finally:
        httpd.server_close()


if __name__ == "__main__":
    main()
