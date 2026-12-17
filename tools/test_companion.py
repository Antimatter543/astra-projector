"""Offscreen PyQt5 tests for Astra Media Companion (never touches ADB or network)."""
import os
import tempfile
import unittest
from pathlib import Path

os.environ["QT_QPA_PLATFORM"] = "offscreen"
from PyQt5.QtTest import QTest

import companion
import library


class CompanionTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.app = companion.QApplication([])

    def test_preview_session_start_rotate_stop(self):
        with tempfile.TemporaryDirectory() as tmp:
            store = library.MediaLibraryStore(Path(tmp) / "private")
            win = companion.CompanionWindow(store=store, preview=True)
            self.addCleanup(win.close)
            win.show()
            QTest.qWait(40)
            self.assertTrue(win.btn_start_lab.isEnabled())
            self.assertFalse(win.btn_stop.isEnabled())

            win.start_session("loopback")
            QTest.qWait(50)
            self.assertTrue(win.btn_stop.isEnabled())
            code1 = win.code_label.text()
            self.assertEqual(len(code1.replace(" ", "")), 6)

            win.rotate_code()
            QTest.qWait(30)
            self.assertEqual(len(win.code_label.text().replace(" ", "")), 6)

            win.stop_session()
            QTest.qWait(40)
            self.assertFalse(win.btn_stop.isEnabled())
            self.assertEqual(win.code_label.text(), "— — — — — —")


if __name__ == "__main__":
    unittest.main()
