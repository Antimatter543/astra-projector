"""Offline tests. QProcess uses only local printf or false stand-ins."""
import os
import unittest
from unittest.mock import patch

os.environ["QT_QPA_PLATFORM"] = "offscreen"
from PyQt5.QtTest import QTest
import remote


class RemoteTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.app = remote.QApplication([])

    def test_fixed_commands(self):
        for action in [*remote.CODES, *remote.APPS]:
            cmd = remote.command(action, 5555)
            self.assertEqual(cmd[:6], ["adb", "-P", "5041", "-s", "10.77.42.10:5555", "shell"])
            self.assertIn(cmd[6], ["am", "input"])
        with self.assertRaises(KeyError):
            remote.command("reboot", 5555)
        with self.assertRaises(ValueError):
            remote.command("OK", 65536)

    def test_preview(self):
        with patch.object(remote, "QProcess", side_effect=AssertionError("Unexpected process")):
            ui = remote.Remote(preview=True)
            self.addCleanup(ui.close)
            ui.show()
            QTest.qWait(40)
            for key, action in [(remote.Qt.Key_Right, "Right"), (remote.Qt.Key_Return, "OK"),
                                (remote.Qt.Key_Escape, "Back")]:
                QTest.keyClick(ui, key)
                QTest.qWait(150)
                self.assertEqual(ui.status.text(), "Preview  ·  " + action)

    def test_mock_session(self):
        with patch.object(remote, "CONNECT", "/usr/bin/false"), patch.object(
                remote, "command", side_effect=lambda action, port: ["/usr/bin/printf", action]):
            ui = remote.Remote()
            self.addCleanup(ui.close)
            QTest.qWait(100)
            self.assertFalse(ui.online)
            ui.start(["/usr/bin/printf", "10.77.42.10:5555"], None)
            QTest.qWait(100)
            self.assertTrue(ui.online)
            ui.send("Right")
            ui.send("Back")
            QTest.qWait(200)
            self.assertTrue(ui.status.text().endswith("Back"))


if __name__ == "__main__":
    unittest.main()
