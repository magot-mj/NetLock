import json
import tempfile
import threading
import unittest
import urllib.error
import urllib.request
from pathlib import Path

from netlock_sync_server import create_server, is_tailnet_or_loopback


class NetLockSyncServerTest(unittest.TestCase):
    def setUp(self) -> None:
        self.tmp_dir = tempfile.TemporaryDirectory()
        self.data_dir = Path(self.tmp_dir.name)
        self.server = create_server(
            "127.0.0.1",
            0,
            self.data_dir,
            token="test-secret-token",
            auth_mode="token",
        )
        self.port = self.server.server_address[1]
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)
        self.thread.start()
        self.base_url = f"http://127.0.0.1:{self.port}"

    def tearDown(self) -> None:
        self.server.shutdown()
        self.server.server_close()
        self.tmp_dir.cleanup()

    def _request(self, path: str, method: str = "GET", body: dict | None = None, token: str | None = "test-secret-token"):
        data = json.dumps(body).encode("utf-8") if body is not None else None
        req = urllib.request.Request(f"{self.base_url}{path}", data=data, method=method)
        req.add_header("Content-Type", "application/json")
        if token is not None:
            req.add_header("Authorization", f"Bearer {token}")
        with urllib.request.urlopen(req, timeout=5) as resp:
            return resp.status, json.loads(resp.read().decode("utf-8"))

    def test_auth_required_on_health_and_sync(self) -> None:
        with self.assertRaises(urllib.error.HTTPError) as ctx:
            self._request("/health", token=None)
        self.assertEqual(ctx.exception.code, 401)

        with self.assertRaises(urllib.error.HTTPError) as ctx2:
            self._request("/v1/sync", method="POST", body={}, token="wrong-token")
        self.assertEqual(ctx2.exception.code, 401)

        status, health = self._request("/health")
        self.assertEqual(status, 200)
        self.assertTrue(health["ok"])

    def test_two_device_schedule_and_tombstone_sync(self) -> None:
        # Device A pushes an ALL_DEVICES schedule and delay
        status, bundle_a = self._request(
            "/v1/sync",
            method="POST",
            body={
                "deviceId": "dev-a",
                "deviceName": "S24",
                "pushedAtEpochMs": 2_000_000_000_000,
                "schedules": [
                    {
                        "id": "sched-bedtime",
                        "name": "Bedtime",
                        "enabled": True,
                        "daysOfWeek": [1, 2, 3],
                        "startMinuteOfDay": 1320,
                        "endMinuteOfDay": 420,
                        "blockAllInternet": True,
                        "blockedPackages": [],
                        "scope": "ALL_DEVICES",
                        "updatedAtEpochMs": 2_000_000_000_000,
                    }
                ],
                "deletedScheduleIds": {},
                "delayMinutes": 90,
                "delayUpdatedAtEpochMs": 2_000_000_000_000,
            },
        )
        self.assertEqual(status, 200)
        self.assertEqual(bundle_a["revision"], 1)
        self.assertEqual(len(bundle_a["schedules"]), 1)
        self.assertEqual(bundle_a["delayMinutes"], 90)

        # Device B uses LOCAL delay (sends null) and receives Device A's schedule without overwriting delay
        status, bundle_b = self._request(
            "/v1/sync",
            method="POST",
            body={
                "deviceId": "dev-b",
                "deviceName": "S23",
                "pushedAtEpochMs": 2_000_000_005_000,
                "schedules": [],
                "deletedScheduleIds": {},
                "delayMinutes": None,
                "delayUpdatedAtEpochMs": None,
            },
        )
        self.assertEqual(status, 200)
        self.assertEqual(bundle_b["revision"], 2)
        self.assertEqual(bundle_b["delayMinutes"], 90)
        self.assertEqual(bundle_b["schedules"][0]["id"], "sched-bedtime")

        # Device A deletes the schedule
        status, bundle_del = self._request(
            "/v1/sync",
            method="POST",
            body={
                "deviceId": "dev-a",
                "deviceName": "S24",
                "pushedAtEpochMs": 2_000_000_010_000,
                "schedules": [],
                "deletedScheduleIds": {"sched-bedtime": 2_000_000_010_000},
            },
        )
        self.assertEqual(status, 200)
        self.assertEqual(bundle_del["schedules"], [])
        self.assertIn("sched-bedtime", bundle_del["deletedScheduleIds"])

    def test_pending_intents_and_cancellation_sync_and_persist_across_restart(self) -> None:
        _, b1 = self._request(
            "/v1/sync",
            method="POST",
            body={
                "deviceId": "dev-a",
                "deviceName": "S24",
                "pushedAtEpochMs": 2_000_000_000_000,
                "pendingIntents": [
                    {
                        "id": "intent-1",
                        "summary": "Reduce delay",
                        "createdAtEpochMs": 2_000_000_000_000,
                        "action": {"type": "decrease_delay", "newDelayMinutes": 15},
                    }
                ],
                "cancelledPendingIds": {},
            },
        )
        self.assertEqual(len(b1["pendingIntents"]), 1)

        # Restart server on same data_dir and verify state persisted
        self.server.shutdown()
        self.server.server_close()
        self.server = create_server("127.0.0.1", 0, self.data_dir, token="test-secret-token")
        self.port = self.server.server_address[1]
        self.base_url = f"http://127.0.0.1:{self.port}"
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)
        self.thread.start()

        _, b_restarted = self._request("/v1/sync")
        self.assertEqual(len(b_restarted["pendingIntents"]), 1)

        # Cancel intent-1
        _, b_cancelled = self._request(
            "/v1/sync",
            method="POST",
            body={
                "deviceId": "dev-b",
                "deviceName": "S23",
                "pushedAtEpochMs": 2_000_000_020_000,
                "pendingIntents": [],
                "cancelledPendingIds": {"intent-1": 2_000_000_020_000},
            },
        )
        self.assertEqual(b_cancelled["pendingIntents"], [])
        self.assertIn("intent-1", b_cancelled["cancelledPendingIds"])

    def test_allowed_internet_packages_sync(self) -> None:
        _, bundle = self._request(
            "/v1/sync",
            method="POST",
            body={
                "deviceId": "dev-a",
                "deviceName": "S24",
                "pushedAtEpochMs": 2_000_000_000_000,
                "allowedInternetPackages": ["com.signal", "com.maps"],
                "allowedInternetAppsUpdatedAtEpochMs": 2_000_000_000_000,
            },
        )
        self.assertEqual(bundle["allowedInternetPackages"], ["com.maps", "com.signal"])

    def test_is_tailnet_or_loopback_ip_ranges(self) -> None:
        self.assertTrue(is_tailnet_or_loopback("100.106.217.111"))
        self.assertTrue(is_tailnet_or_loopback("100.88.65.106"))
        self.assertTrue(is_tailnet_or_loopback("fd7a:115c:a1e0::1"))
        self.assertTrue(is_tailnet_or_loopback("127.0.0.1"))
        self.assertTrue(is_tailnet_or_loopback("::1"))
        self.assertTrue(is_tailnet_or_loopback("::ffff:100.88.65.106"))

        self.assertFalse(is_tailnet_or_loopback("192.168.0.50"))
        self.assertFalse(is_tailnet_or_loopback("10.0.0.5"))
        self.assertFalse(is_tailnet_or_loopback("8.8.8.8"))

    def test_tailnet_mode_accepts_without_token(self) -> None:
        tailnet_server = create_server("127.0.0.1", 0, self.data_dir, auth_mode="tailnet")
        port = tailnet_server.server_address[1]
        thread = threading.Thread(target=tailnet_server.serve_forever, daemon=True)
        thread.start()
        try:
            req = urllib.request.Request(f"http://127.0.0.1:{port}/health", method="GET")
            with urllib.request.urlopen(req, timeout=5) as resp:
                self.assertEqual(resp.status, 200)
                self.assertTrue(json.loads(resp.read().decode("utf-8"))["ok"])

            sync_body = json.dumps({
                "deviceId": "dev-tailnet",
                "deviceName": "S23",
                "pushedAtEpochMs": 2_000_000_000_000,
            }).encode("utf-8")
            sync_req = urllib.request.Request(
                f"http://127.0.0.1:{port}/v1/sync",
                data=sync_body,
                method="POST",
                headers={"Content-Type": "application/json"},
            )
            with urllib.request.urlopen(sync_req, timeout=5) as resp:
                self.assertEqual(resp.status, 200)
                bundle = json.loads(resp.read().decode("utf-8"))
                self.assertIn("S23", bundle["knownDevices"])
        finally:
            tailnet_server.shutdown()
            tailnet_server.server_close()


if __name__ == "__main__":
    unittest.main()
