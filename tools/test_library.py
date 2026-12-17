"""Offline tests for M4 Smart-TV media library backend (uses generated fixtures only)."""
import shutil
import stat
import subprocess
import tempfile
import unittest
from pathlib import Path

import library


def make_clip(dest: Path, seconds: int = 3, audio_codec: str = "aac"):
    cmd = [
        "ffmpeg", "-v", "error", "-nostdin", "-y",
        "-f", "lavfi", "-i", "testsrc2=s=640x360:r=24",
        "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000",
        "-t", str(seconds),
        "-c:v", "libx264", "-preset", "ultrafast", "-threads", "2",
        "-c:a", audio_codec,
    ]
    if dest.suffix.lower() == ".mp4":
        cmd += ["-movflags", "+faststart"]
    cmd.append(str(dest))
    subprocess.run(cmd, check=True, timeout=30)


class LibraryTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.root = Path(self.tmp.name)
        self.media_dir = self.root / "media"
        self.media_dir.mkdir()
        self.store = library.MediaLibraryStore(self.root / "private")

    def test_filename_parsing(self):
        m = library.parse_media_filename(Path("/v/The.Glass.Harbor.2025.1080p.WEB-DL.mp4"))
        self.assertEqual(m["kind"], "movie")
        self.assertEqual(m["title"], "The Glass Harbor")
        self.assertEqual(m["year"], 2025)

        ep = library.parse_media_filename(Path("/v/Northern.Signal.S02E04.Night.Watch.mkv"))
        self.assertEqual(ep["kind"], "episode")
        self.assertEqual(ep["series_title"], "Northern Signal")
        self.assertEqual((ep["season"], ep["episode"]), (2, 4))
        self.assertEqual(ep["episode_title"], "Night Watch")

        nested = library.parse_media_filename(Path("/v/Orbital Drift/Season 01/E03 - Solar Wind.mp4"))
        self.assertEqual(nested["kind"], "episode")
        self.assertEqual(nested["series_title"], "Orbital Drift")
        self.assertEqual((nested["season"], nested["episode"]), (1, 3))

    def test_subtitle_parsing_srt_and_vtt(self):
        srt = self.media_dir / "sample.srt"
        srt.write_text(
            "1\n00:00:01,250 --> 00:00:04,500\n<i>Hello</i> world!\nSecond line\n\n"
            "2\n00:01:02,000 --> 00:01:05,100\nSafe text\n",
            encoding="utf-8",
        )
        cues = library.parse_subtitles(srt)
        self.assertEqual(len(cues), 2)
        self.assertEqual(cues[0], {"start_ms": 1250, "end_ms": 4500, "text": "Hello world!\nSecond line"})
        self.assertEqual(cues[1]["start_ms"], 62000)

        vtt = self.media_dir / "sample.vtt"
        vtt.write_text("WEBVTT\n\n00:02.500 --> 00:05.000\n<b>Cue</b> one\n", encoding="utf-8")
        vtt_cues = library.parse_subtitles(vtt)
        self.assertEqual(vtt_cues, [{"start_ms": 2500, "end_ms": 5000, "text": "Cue one"}])

    @unittest.skipUnless(shutil.which("ffmpeg") and shutil.which("ffprobe"), "requires ffmpeg/ffprobe")
    def test_full_library_workflow_thumbs_remux_subtitles_and_resume(self):
        movie = self.media_dir / "Starlight Express (2025).mp4"
        ep1 = self.media_dir / "Harbor Lights S01E01 - Fog.mkv"
        ep2 = self.media_dir / "Harbor Lights S01E02 - Beacon.mp4"
        make_clip(movie, seconds=4, audio_codec="aac")
        make_clip(ep1, seconds=4, audio_codec="aac")
        make_clip(ep2, seconds=4, audio_codec="aac")
        (self.media_dir / "Starlight Express (2025).srt").write_text(
            "1\n00:00:00,500 --> 00:00:02,500\nAll aboard.\n", encoding="utf-8"
        )

        # Symlink should be rejected
        sym = self.media_dir / "bad_link.mp4"
        sym.symlink_to(movie)

        added = self.store.add_paths([self.media_dir], generate_thumbs=True)
        self.assertEqual(len(added), 3)
        self.assertEqual(stat.S_IMODE(self.store.db_path.stat().st_mode), 0o600)

        catalog, id_map = self.store.build_session_catalog()
        self.assertEqual(catalog["version"], 1)
        self.assertEqual(len(catalog["items"]), 3)
        # Movie comes first, then episodes sorted by S/E
        self.assertEqual(catalog["items"][0]["kind"], "movie")
        self.assertEqual(catalog["items"][0]["title"], "Starlight Express")
        self.assertTrue(catalog["items"][0]["has_thumb"])
        self.assertTrue(catalog["items"][0]["has_subtitle"])
        self.assertEqual(catalog["items"][0]["strategy"], "direct")
        self.assertEqual((catalog["items"][1]["season"], catalog["items"][1]["episode"]), (1, 1))
        self.assertEqual(catalog["items"][1]["strategy"], "remux")
        self.assertEqual((catalog["items"][2]["season"], catalog["items"][2]["episode"]), (1, 2))

        # Thumbnails & subtitles served safely
        movie_sid = catalog["items"][0]["id"]
        movie_lid = id_map[movie_sid]
        thumb_bytes = self.store.get_thumbnail_bytes(movie_lid)
        self.assertIsNotNone(thumb_bytes)
        self.assertTrue(thumb_bytes.startswith(b"\xff\xd8"))
        self.assertLessEqual(len(thumb_bytes), library.MAX_THUMB_BYTES)
        subs = self.store.get_subtitles(movie_lid)
        self.assertEqual(subs[0]["text"], "All aboard.")

        # Remux MKV -> playable MP4
        ep1_lid = id_map[catalog["items"][1]["id"]]
        remuxed = self.store.prepare_playable_mp4(ep1_lid)
        self.assertEqual(remuxed.suffix, ".mp4")
        self.assertGreater(remuxed.stat().st_size, 0)

        # Resume progress -> appears in Continue Watching across fresh session rotation
        self.store.update_progress(movie_lid, 1500)
        cat2, map2 = self.store.build_session_catalog()
        self.assertEqual(len(cat2["continue_watching"]), 1)
        cw_sid = cat2["continue_watching"][0]
        self.assertNotEqual(cw_sid, movie_sid)  # Rotated session ID!
        self.assertEqual(map2[cw_sid], movie_lid)
        cw_item = next(x for x in cat2["items"] if x["id"] == cw_sid)
        self.assertEqual(cw_item["position_ms"], 1500)

        # >= 92% watched marks completed and clears from Continue Watching
        res = self.store.update_progress(movie_lid, 3900)
        self.assertTrue(res["completed"])
        cat3, _ = self.store.build_session_catalog()
        self.assertEqual(cat3["continue_watching"], [])

        # Removing a file gracefully excludes it from catalog
        ep2.unlink()
        cat4, _ = self.store.build_session_catalog()
        self.assertEqual(len(cat4["items"]), 2)

        # Clear history works cleanly
        self.store.update_progress(ep1_lid, 1200)
        self.assertGreaterEqual(self.store.clear_history(), 1)
        cat5, _ = self.store.build_session_catalog()
        self.assertEqual(cat5["continue_watching"], [])


if __name__ == "__main__":
    unittest.main()
