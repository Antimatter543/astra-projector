"""Offline tests. Never calls ADB."""
import tempfile
from pathlib import Path
import unittest
from unittest.mock import patch

import guard


class Fixture:
    identity = "unit-1"
    adb = ()

    def __init__(self):
        self.states = dict.fromkeys(guard.APKS, 0)
        self.changes = []

    def health(self):
        return ""

    def geometry(self):
        return "original"

    def verify_apk(self, package):
        pass

    def shell(self, command):
        return "snapshot"

    def state(self, package):
        return self.states[package]

    def change(self, package, disable):
        self.changes.append(package)
        self.states[package] = 3 if disable else 0


@patch("guard.run", return_value=bytes(10))
@patch("guard.time.sleep")
class GuardTests(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.dest = Path(folder.name) / "backup"
        self.unit = Fixture()

    def test_roundtrip(self, *_):
        guard.apply(self.unit, self.dest)
        self.assertEqual(self.unit.states, dict.fromkeys(guard.APKS, 3))
        self.assertEqual((self.dest / "geometry.txt").read_text(), "original")
        guard.restore(self.unit, self.dest)
        self.assertEqual(self.unit.states, dict.fromkeys(guard.APKS, 0))
        with self.assertRaisesRegex(RuntimeError, "snapshot exists"):
            guard.apply(self.unit, self.dest)

    def test_wrong_projector(self, *_):
        guard.apply(self.unit, self.dest)
        self.unit.identity = "unit-2"
        with self.assertRaisesRegex(RuntimeError, "different projector"):
            guard.restore(self.unit, self.dest)
        self.assertEqual(self.unit.states, dict.fromkeys(guard.APKS, 3))

    def test_preexisting_state(self, *_):
        self.unit.states["com.htc.storeos"] = 1
        with self.assertRaisesRegex(RuntimeError, "factory default"):
            guard.apply(self.unit, self.dest)
        self.assertFalse(self.unit.changes)

    def test_service_failure_rolls_back_in_reverse(self, *_):
        with patch.object(self.unit, "health", side_effect=["", "", RuntimeError("missing")]):
            with self.assertRaisesRegex(RuntimeError, "missing"):
                guard.apply(self.unit, self.dest)
        first, second = list(guard.APKS)[:2]
        self.assertEqual(self.unit.changes, [first, second, second, first])
        self.assertEqual(self.unit.states, dict.fromkeys(guard.APKS, 0))

    def test_bad_sensor_data(self, _, run):
        run.return_value = b""
        with self.assertRaisesRegex(RuntimeError, "tilt calibration"):
            guard.apply(self.unit, self.dest)
        self.assertFalse(self.unit.changes)
        self.assertFalse(self.dest.exists())

    def test_unreviewed_apk(self, *_):
        with patch.object(self.unit, "shell", side_effect=["package:/product/app/Unexpected.apk",
                                                          "0000  /product/app/Unexpected.apk"]):
            with self.assertRaisesRegex(RuntimeError, "Package has changed"):
                guard.Device.verify_apk(self.unit, "com.htc.storeos")

    def test_unexpected_path(self, *_):
        with patch.object(self.unit, "shell", return_value="package:/product/app/invalid path.apk"):
            with self.assertRaisesRegex(RuntimeError, "Unexpected APK path"):
                guard.Device.verify_apk(self.unit, "com.htc.storeos")


if __name__ == "__main__":
    unittest.main()
