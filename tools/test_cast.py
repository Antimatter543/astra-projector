"""Offline tests for M5 Astra Cast isolated HLS bridge."""
import shutil
import subprocess
import unittest
from unittest.mock import patch

import cast


class CastTests(unittest.TestCase):
    def test_filename_allowlist(self):
        self.assertEqual(cast.validate_cast_filename("stream.m3u8"), "stream.m3u8")
        self.assertEqual(cast.validate_cast_filename("seg_00012.ts"), "seg_00012.ts")
        for bad in ["../secret", "seg_1.mp4", "stream.m3u8?x=1", "/etc/passwd", "seg_.ts"]:
            with self.assertRaises(ValueError):
                cast.validate_cast_filename(bad)

    def test_control_allowlist(self):
        with patch("cast.shutil.which", return_value="/usr/bin/xdotool"), \
             patch("cast.subprocess.run") as mock_run:
            self.assertTrue(cast.send_window_control("12345", "play_pause"))
            self.assertEqual(mock_run.call_args[0][0][-1], "space")
        with self.assertRaises(ValueError):
            cast.send_window_control("12345", "Alt+F4")
        with self.assertRaises(ValueError):
            cast.send_window_control("bad;id", "play_pause")

    @unittest.skipUnless(shutil.which("ffmpeg"), "requires ffmpeg")
    def test_live_hls_generation_and_decode(self):
        with cast.CastSession() as session:
            session.start(mode="testcard", fps=15, segment_seconds=1, duration_seconds=4)
            playlist = session.wait_ready(timeout=12.0)
            m3u8 = session.read_artifact("stream.m3u8")
            self.assertIsNotNone(m3u8)
            self.assertIn(b"#EXTM3U", m3u8)
            self.assertIn(b"seg_", m3u8)
            # Decode generated HLS stream to verify valid video + audio tracks
            subprocess.run(
                ["ffmpeg", "-v", "error", "-nostdin", "-i", str(playlist),
                 "-map", "0:v", "-map", "0:a", "-t", "1", "-f", "null", "-"],
                check=True,
                timeout=15,
            )


    @unittest.skipUnless(shutil.which("ffmpeg"), "requires ffmpeg")
    def test_vaapi_auto_hls(self):
        with cast.CastSession() as session:
            session.start(mode="testcard", fps=15, segment_seconds=1, duration_seconds=3, use_vaapi="auto")
            playlist = session.wait_ready(timeout=12.0)
            self.assertTrue(playlist.is_file())
            self.assertIn(b"#EXTM3U", session.read_artifact("stream.m3u8"))


if __name__ == "__main__":
    unittest.main()
