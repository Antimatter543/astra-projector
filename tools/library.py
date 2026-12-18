#!/usr/bin/env python3
"""M4 local Smart-TV media library backend for Astra Media (laptop-side only).

Maintains an opt-in SQLite catalog under private/library.sqlite3 with:
- Movie & TV Show (season/episode) filename parsing
- FFprobe metadata inspection & HY300 Ultra direct/remux/transcode planning
- Local bounded JPEG poster thumbnail extraction (<= 64 KiB)
- Sidecar .srt / .vtt subtitle parsing into safe plain-text JSON cues
- Persistent Continue Watching history mapped to rotating per-session IDs
"""
from __future__ import annotations

import hashlib
import json
import os
import re
import secrets
import shutil
import sqlite3
import stat
import subprocess
import threading
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
PRIVATE_DIR = ROOT / "private"
VIDEO_EXTS = frozenset({".mp4", ".m4v", ".mkv", ".webm", ".mov"})
DIRECT_EXTS = frozenset({".mp4", ".m4v"})
HY300_VIDEO_CODECS = frozenset({"h264", "hevc", "vp9", "vp8"})
HY300_AUDIO_CODECS = frozenset({"aac", "opus", "mp3", ""})
MAX_SUBTITLE_BYTES = 512 * 1024
MAX_SUBTITLE_CUES = 4000
MAX_THUMB_BYTES = 65536
MAX_CACHE_BYTES = 2 * 1024 * 1024 * 1024  # 2 GiB cap on remux/transcode cache
MAX_DURATION_MS = 86_400_000  # 24h upper bound
COMPLETION_RATIO = 0.92

_TV_PATTERNS = [
    # Show Name S01E02 - Episode Title
    re.compile(
        r"^(?P<series>.+?)[ ._-]+[Ss](?P<season>\d{1,2})[Ee](?P<episode>\d{1,3})"
        r"(?:[ ._-]+(?P<ep_title>.+))?$"
    ),
    # Show Name 1x02 - Episode Title
    re.compile(
        r"^(?P<series>.+?)[ ._-]+(?P<season>\d{1,2})x(?P<episode>\d{1,3})"
        r"(?:[ ._-]+(?P<ep_title>.+))?$"
    ),
]
_YEAR_RE = re.compile(r"^(?P<title>.+?)[ ._(-]+(?P<year>(?:19|20)\d{2})\)?(?:[ ._-].*)?$")
_NOISE_RE = re.compile(
    r"\b(?:2160p|1080p|720p|480p|x264|x265|h264|h265|hevc|bluray|bdrip|webrip|web-dl|webdl|"
    r"hdrip|dvdrip|aac|ac3|eac3|dts|10bit|remux|proper|repack)\b.*$",
    re.IGNORECASE,
)
_TAG_RE = re.compile(r"<[^>]+>")
_BIDI_RE = re.compile(r"[\u200e\u200f\u202a-\u202e\u2066-\u2069]")
_TIME_RE = re.compile(
    r"(?:(\d{1,2}):)?(\d{2}):(\d{2})[.,](\d{1,3})\s*-->\s*(?:(\d{1,2}):)?(\d{2}):(\d{2})[.,](\d{1,3})"
)


def _clean_text(text: str, max_len: int = 120) -> str:
    cleaned = _BIDI_RE.sub("", text)
    cleaned = "".join(c if c.isprintable() else " " for c in cleaned)
    cleaned = re.sub(r"[._]+", " ", cleaned)
    cleaned = re.sub(r"\s+", " ", cleaned).strip(" -_")
    return cleaned[:max_len] or "Untitled"


def parse_media_filename(path: Path) -> dict:
    """Parse Movie or TV Show metadata cleanly from filename & parent folder."""
    stem = path.stem
    for pat in _TV_PATTERNS:
        m = pat.match(stem)
        if m:
            series = _clean_text(m.group("series"), 80)
            season = int(m.group("season"))
            episode = int(m.group("episode"))
            raw_ep = m.group("ep_title") or ""
            raw_ep = _NOISE_RE.sub("", raw_ep)
            ep_title = _clean_text(raw_ep, 80) if raw_ep.strip(" -_.") else f"Episode {episode}"
            return {
                "kind": "episode",
                "series_title": series,
                "season": season,
                "episode": episode,
                "title": f"{series} · S{season:02d}E{episode:02d} — {ep_title}"[:120],
                "episode_title": ep_title,
                "year": None,
            }

    # Check parent folder pattern: Show/Season 01/E02 ...
    parent_name = path.parent.name
    season_dir = re.match(r"^[Ss]eason[ ._-]*(\d{1,2})$", parent_name)
    ep_only = re.match(r"^[Ee](?:p(?:isode)?)?[ ._-]*(\d{1,3})(?:[ ._-]+(.+))?$", stem)
    if season_dir and ep_only:
        series = _clean_text(path.parent.parent.name, 80)
        season = int(season_dir.group(1))
        episode = int(ep_only.group(1))
        raw_ep = _NOISE_RE.sub("", ep_only.group(2) or "")
        ep_title = _clean_text(raw_ep, 80) if raw_ep.strip(" -_.") else f"Episode {episode}"
        return {
            "kind": "episode",
            "series_title": series,
            "season": season,
            "episode": episode,
            "title": f"{series} · S{season:02d}E{episode:02d} — {ep_title}"[:120],
            "episode_title": ep_title,
            "year": None,
        }

    # Otherwise classify as Movie
    cleaned_stem = _NOISE_RE.sub("", stem)
    year = None
    ym = _YEAR_RE.match(cleaned_stem)
    if ym:
        title = _clean_text(ym.group("title"), 120)
        year = int(ym.group("year"))
    else:
        title = _clean_text(cleaned_stem, 120)
    return {
        "kind": "movie",
        "series_title": "",
        "season": 0,
        "episode": 0,
        "title": title,
        "episode_title": "",
        "year": year,
    }


def _to_ms(h: str | None, m: str, s: str, ms: str) -> int:
    hours = int(h) if h else 0
    millis = int(ms.ljust(3, "0")[:3])
    return ((hours * 3600) + (int(m) * 60) + int(s)) * 1000 + millis


def parse_subtitles(path: Path) -> list[dict]:
    """Parse a bounded regular .srt or .vtt file into safe plain-text JSON cues."""
    fd = os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK)
    try:
        info = os.fstat(fd)
        if not stat.S_ISREG(info.st_mode) or info.st_size == 0 or info.st_size > MAX_SUBTITLE_BYTES:
            return []
        raw = os.read(fd, MAX_SUBTITLE_BYTES + 1)
        if len(raw) > MAX_SUBTITLE_BYTES:
            return []
    finally:
        os.close(fd)

    text = raw.decode("utf-8", errors="replace").lstrip("\ufeff").replace("\r\n", "\n").replace("\r", "\n")
    cues: list[dict] = []
    for block in re.split(r"\n{2,}", text):
        lines = [ln.strip() for ln in block.split("\n") if ln.strip()]
        if not lines:
            continue
        ts_idx = None
        m = None
        for idx, ln in enumerate(lines[:2]):
            m = _TIME_RE.search(ln)
            if m:
                ts_idx = idx
                break
        if ts_idx is None or m is None:
            continue
        start_ms = _to_ms(m.group(1), m.group(2), m.group(3), m.group(4))
        end_ms = _to_ms(m.group(5), m.group(6), m.group(7), m.group(8))
        if end_ms <= start_ms:
            continue
        body_lines = []
        for ln in lines[ts_idx + 1 : ts_idx + 4]:
            stripped = _TAG_RE.sub("", ln)
            stripped = _BIDI_RE.sub("", stripped)
            stripped = "".join(c for c in stripped if c.isprintable()).strip()
            if stripped:
                body_lines.append(stripped[:100])
        if body_lines:
            cues.append({"start_ms": start_ms, "end_ms": end_ms, "text": "\n".join(body_lines)})
            if len(cues) >= MAX_SUBTITLE_CUES:
                break
    cues.sort(key=lambda c: c["start_ms"])
    return cues


def find_sidecar_subtitle(video_path: Path) -> Path | None:
    """Locate a regular .vtt or .srt sidecar subtitle in the same directory."""
    stem = video_path.stem
    parent = video_path.parent
    candidates = [
        parent / f"{stem}.vtt",
        parent / f"{stem}.srt",
        parent / f"{stem}.en.vtt",
        parent / f"{stem}.en.srt",
    ]
    for cand in candidates:
        try:
            st = os.lstat(cand)
            if stat.S_ISREG(st.st_mode) and 0 < st.st_size <= MAX_SUBTITLE_BYTES:
                return cand
        except OSError:
            continue
    return None


def probe_media(path: Path) -> dict:
    """Inspect video/audio codecs and duration with ffprobe (read-only)."""
    result = {
        "duration_ms": 0,
        "width": 0,
        "height": 0,
        "video_codec": "",
        "audio_codec": "",
    }
    if not shutil.which("ffprobe"):
        return result
    try:
        out = subprocess.check_output(
            [
                "ffprobe",
                "-v",
                "error",
                "-print_format",
                "json",
                "-show_format",
                "-show_streams",
                str(path),
            ],
            stderr=subprocess.DEVNULL,
            timeout=10,
        )
        data = json.loads(out.decode("utf-8", errors="replace"))
    except (OSError, subprocess.SubprocessError, ValueError):
        return result

    fmt = data.get("format") or {}
    try:
        result["duration_ms"] = max(0, int(float(fmt.get("duration", 0)) * 1000))
    except (TypeError, ValueError):
        pass

    for stream in data.get("streams") or []:
        ctype = stream.get("codec_type")
        cname = (stream.get("codec_name") or "").lower()
        if ctype == "video" and not result["video_codec"]:
            result["video_codec"] = cname
            result["width"] = int(stream.get("width") or 0)
            result["height"] = int(stream.get("height") or 0)
        elif ctype == "audio" and not result["audio_codec"]:
            result["audio_codec"] = cname
    return result


def choose_strategy(path: Path, video_codec: str, audio_codec: str) -> str:
    """Return 'direct', 'remux', or 'transcode' for the HY300 Ultra H726."""
    ext = path.suffix.lower()
    v_ok = video_codec in HY300_VIDEO_CODECS
    a_ok = audio_codec in HY300_AUDIO_CODECS
    if ext in DIRECT_EXTS and v_ok and a_ok:
        return "direct"
    if v_ok and a_ok:
        return "remux"
    return "transcode"


class MediaLibraryStore:
    """Private SQLite-backed library & Continue Watching store."""

    def __init__(self, base_dir: Path = PRIVATE_DIR):
        self.base_dir = Path(base_dir)
        self.base_dir.mkdir(parents=True, exist_ok=True)
        os.chmod(self.base_dir, 0o700)
        self.db_path = self.base_dir / "library.sqlite3"
        self.thumbs_dir = self.base_dir / "thumbs"
        self.cache_dir = self.base_dir / "media-cache"
        for d in (self.thumbs_dir, self.cache_dir):
            d.mkdir(parents=True, exist_ok=True)
            os.chmod(d, 0o700)
        self._transcode_lock = threading.Lock()
        self._init_db()

    def _connect(self) -> sqlite3.Connection:
        conn = sqlite3.connect(self.db_path, timeout=10)
        conn.row_factory = sqlite3.Row
        if self.db_path.exists():
            os.chmod(self.db_path, 0o600)
        return conn

    def _init_db(self) -> None:
        with self._connect() as conn:
            conn.executescript(
                """
                CREATE TABLE IF NOT EXISTS items (
                    library_id TEXT PRIMARY KEY,
                    path TEXT NOT NULL UNIQUE,
                    size_bytes INTEGER NOT NULL,
                    mtime_ns INTEGER NOT NULL,
                    kind TEXT NOT NULL,
                    title TEXT NOT NULL,
                    series_title TEXT NOT NULL DEFAULT '',
                    season INTEGER NOT NULL DEFAULT 0,
                    episode INTEGER NOT NULL DEFAULT 0,
                    episode_title TEXT NOT NULL DEFAULT '',
                    year INTEGER,
                    duration_ms INTEGER NOT NULL DEFAULT 0,
                    width INTEGER NOT NULL DEFAULT 0,
                    height INTEGER NOT NULL DEFAULT 0,
                    video_codec TEXT NOT NULL DEFAULT '',
                    audio_codec TEXT NOT NULL DEFAULT '',
                    strategy TEXT NOT NULL DEFAULT 'direct',
                    has_subtitle INTEGER NOT NULL DEFAULT 0,
                    thumb_path TEXT NOT NULL DEFAULT '',
                    added_at REAL NOT NULL
                );
                CREATE TABLE IF NOT EXISTS progress (
                    library_id TEXT PRIMARY KEY,
                    position_ms INTEGER NOT NULL DEFAULT 0,
                    duration_ms INTEGER NOT NULL DEFAULT 0,
                    completed INTEGER NOT NULL DEFAULT 0,
                    updated_at REAL NOT NULL,
                    FOREIGN KEY(library_id) REFERENCES items(library_id) ON DELETE CASCADE
                );
                """
            )

    @staticmethod
    def _library_id(resolved_path: Path) -> str:
        return hashlib.sha256(str(resolved_path).encode("utf-8")).hexdigest()[:32]

    def _generate_thumbnail(self, video_path: Path, lib_id: str, duration_ms: int) -> str:
        if not shutil.which("ffmpeg"):
            return ""
        dest = self.thumbs_dir / f"{lib_id}.jpg"
        if dest.is_file() and 0 < dest.stat().st_size <= MAX_THUMB_BYTES:
            return str(dest)
        seek_sec = max(0.5, min(60.0, (duration_ms / 1000.0) * 0.18)) if duration_ms > 2000 else 0.5
        tmp = self.thumbs_dir / f".{lib_id}.{secrets.token_hex(4)}.jpg"
        try:
            subprocess.run(
                [
                    "ffmpeg",
                    "-v",
                    "error",
                    "-nostdin",
                    "-y",
                    "-ss",
                    f"{seek_sec:.2f}",
                    "-i",
                    str(video_path),
                    "-frames:v",
                    "1",
                    "-vf",
                    "scale=320:180:force_original_aspect_ratio=decrease,pad=320:180:(ow-iw)/2:(oh-ih)/2:color=#091c2a",
                    "-q:v",
                    "6",
                    str(tmp),
                ],
                check=True,
                timeout=15,
                stdout=subprocess.DEVNULL,
                stderr=subprocess.DEVNULL,
            )
            if tmp.is_file() and 0 < tmp.stat().st_size <= MAX_THUMB_BYTES:
                os.chmod(tmp, 0o600)
                os.replace(tmp, dest)
                return str(dest)
        except (OSError, subprocess.SubprocessError):
            pass
        finally:
            if tmp.exists():
                try:
                    tmp.unlink()
                except OSError:
                    pass
        return ""

    def add_paths(self, paths: list[str | Path], generate_thumbs: bool = True) -> list[dict]:
        """Register explicitly approved files or directories (no symlinks)."""
        files: list[Path] = []
        for raw in paths:
            p = Path(raw)
            try:
                st = os.lstat(p)
            except OSError:
                continue
            if stat.S_ISLNK(st.st_mode):
                continue
            if stat.S_ISREG(st.st_mode):
                if p.suffix.lower() in VIDEO_EXTS and st.st_size > 0:
                    files.append(p.resolve())
            elif stat.S_ISDIR(st.st_mode):
                for root, dirs, names in os.walk(p, followlinks=False):
                    dirs.sort()
                    for name in sorted(names):
                        cand = Path(root) / name
                        if cand.suffix.lower() not in VIDEO_EXTS:
                            continue
                        try:
                            cst = os.lstat(cand)
                        except OSError:
                            continue
                        if stat.S_ISREG(cst.st_mode) and cst.st_size > 0:
                            files.append(cand.resolve())

        added = []
        now = time.time()
        with self._connect() as conn:
            for fpath in files:
                st = os.lstat(fpath)
                lib_id = self._library_id(fpath)
                meta = parse_media_filename(fpath)
                probe = probe_media(fpath)
                strategy = choose_strategy(fpath, probe["video_codec"], probe["audio_codec"])
                sub = find_sidecar_subtitle(fpath)
                thumb = (
                    self._generate_thumbnail(fpath, lib_id, probe["duration_ms"])
                    if generate_thumbs
                    else ""
                )
                conn.execute(
                    """
                    INSERT INTO items (
                        library_id, path, size_bytes, mtime_ns, kind, title,
                        series_title, season, episode, episode_title, year,
                        duration_ms, width, height, video_codec, audio_codec,
                        strategy, has_subtitle, thumb_path, added_at
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    ON CONFLICT(library_id) DO UPDATE SET
                        size_bytes=excluded.size_bytes,
                        mtime_ns=excluded.mtime_ns,
                        kind=excluded.kind,
                        title=excluded.title,
                        series_title=excluded.series_title,
                        season=excluded.season,
                        episode=excluded.episode,
                        episode_title=excluded.episode_title,
                        year=excluded.year,
                        duration_ms=excluded.duration_ms,
                        width=excluded.width,
                        height=excluded.height,
                        video_codec=excluded.video_codec,
                        audio_codec=excluded.audio_codec,
                        strategy=excluded.strategy,
                        has_subtitle=excluded.has_subtitle,
                        thumb_path=CASE WHEN excluded.thumb_path != '' THEN excluded.thumb_path ELSE items.thumb_path END
                    """,
                    (
                        lib_id,
                        str(fpath),
                        st.st_size,
                        st.st_mtime_ns,
                        meta["kind"],
                        meta["title"],
                        meta["series_title"],
                        meta["season"],
                        meta["episode"],
                        meta["episode_title"],
                        meta["year"],
                        probe["duration_ms"],
                        probe["width"],
                        probe["height"],
                        probe["video_codec"],
                        probe["audio_codec"],
                        strategy,
                        1 if sub else 0,
                        thumb,
                        now,
                    ),
                )
                added.append({"library_id": lib_id, "title": meta["title"], "strategy": strategy})
        return added

    def prepare_playable_mp4(self, library_id: str) -> Path:
        """Return a regular MP4 file ready for hardware decode on HY300 Ultra.

        Direct-play MP4s are returned as-is; MKV/incompatible files are remuxed
        or transcoded cleanly into private/media-cache/ with +faststart.
        """
        with self._connect() as conn:
            row = conn.execute("SELECT * FROM items WHERE library_id = ?", (library_id,)).fetchone()
        if row is None:
            raise FileNotFoundError("Unknown library item")
        src = Path(row["path"])
        st = os.lstat(src)
        if not stat.S_ISREG(st.st_mode) or st.st_size == 0:
            raise FileNotFoundError("Source media unavailable")
        strategy = row["strategy"]
        if strategy == "direct":
            return src

        cache_key = hashlib.sha256(
            f"{library_id}:{st.st_size}:{st.st_mtime_ns}:{strategy}".encode()
        ).hexdigest()[:24]
        dest = self.cache_dir / f"{cache_key}.mp4"
        if dest.is_file() and dest.stat().st_size > 0:
            return dest

        with self._transcode_lock:
            if dest.is_file() and dest.stat().st_size > 0:
                return dest
            self._enforce_cache_quota(reserve_bytes=min(st.st_size, MAX_CACHE_BYTES // 2))
            return self._transcode_into_cache(src, strategy, cache_key, dest)

    def _enforce_cache_quota(self, reserve_bytes: int = 0) -> None:
        files = []
        total = 0
        for p in self.cache_dir.glob("*.mp4"):
            try:
                st = p.stat()
                files.append((st.st_mtime, st.st_size, p))
                total += st.st_size
            except OSError:
                continue
        files.sort(key=lambda x: x[0])
        while files and (total + reserve_bytes) > MAX_CACHE_BYTES:
            _, sz, oldest = files.pop(0)
            try:
                oldest.unlink()
                total -= sz
            except OSError:
                pass

    @staticmethod
    def _build_transcode_cmds(src: Path, tmp: Path, strategy: str) -> list[list[str]]:
        if strategy == "remux":
            return [[
                "ffmpeg", "-v", "error", "-nostdin", "-y", "-i", str(src),
                "-map", "0:v:0", "-map", "0:a:0?", "-c", "copy", "-movflags", "+faststart", str(tmp),
            ]]
        cmds: list[list[str]] = []
        if not os.environ.get("ASTRA_DISABLE_VAAPI") and os.path.exists("/dev/dri/renderD128"):
            cmds.append([
                "ffmpeg", "-v", "error", "-nostdin", "-y",
                "-init_hw_device", "vaapi=va:/dev/dri/renderD128",
                "-i", str(src),
                "-map", "0:v:0", "-map", "0:a:0?",
                "-vf", "scale='min(1280,iw)':-2,format=nv12,hwupload",
                "-c:v", "h264_vaapi", "-qp", "22",
                "-c:a", "aac", "-b:a", "160k", "-ar", "48000", "-ac", "2",
                "-movflags", "+faststart", str(tmp),
            ])
        cmds.append([
            "ffmpeg", "-v", "error", "-nostdin", "-y", "-i", str(src),
            "-map", "0:v:0", "-map", "0:a:0?",
            "-c:v", "libx264", "-preset", "veryfast", "-crf", "22",
            "-vf", "scale='min(1280,iw)':-2,format=yuv420p",
            "-c:a", "aac", "-b:a", "160k", "-ar", "48000", "-ac", "2",
            "-movflags", "+faststart", str(tmp),
        ])
        return cmds

    def _transcode_into_cache(self, src: Path, strategy: str, cache_key: str, dest: Path) -> Path:
        tmp = self.cache_dir / f".{cache_key}.{secrets.token_hex(4)}.mp4"
        cmds = self._build_transcode_cmds(src, tmp, strategy)
        last_exc: Exception | None = None
        try:
            for cmd in cmds:
                try:
                    subprocess.run(cmd, check=True, timeout=600, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
                    last_exc = None
                    break
                except subprocess.CalledProcessError as exc:
                    last_exc = exc
                    try:
                        tmp.unlink(missing_ok=True)
                    except OSError:
                        pass
            if last_exc is not None:
                raise last_exc
            os.chmod(tmp, 0o600)
            os.replace(tmp, dest)
            return dest
        finally:
            if tmp.exists():
                try:
                    tmp.unlink()
                except OSError:
                    pass

    def build_session_catalog(self, limit: int = 100) -> tuple[dict, dict[str, str]]:
        """Build a session-scoped v2/v1-compatible catalog with rotating 32-hex IDs.

        Returns (catalog_dict, session_id_to_library_id_map). Missing/deleted
        files are cleanly excluded without breaking history.
        """
        with self._connect() as conn:
            rows = conn.execute(
                """
                SELECT i.*, COALESCE(p.position_ms, 0) AS position_ms,
                       COALESCE(p.completed, 0) AS completed,
                       COALESCE(p.updated_at, 0) AS progress_updated_at
                FROM items i
                LEFT JOIN progress p ON p.library_id = i.library_id
                ORDER BY
                    CASE WHEN i.kind = 'movie' THEN 0 ELSE 1 END,
                    LOWER(i.series_title), i.season, i.episode, LOWER(i.title)
                """
            ).fetchall()

        id_map: dict[str, str] = {}
        items_out: list[dict] = []
        continue_watching: list[tuple[float, str]] = []

        for row in rows:
            if len(items_out) >= limit:
                break
            fpath = Path(row["path"])
            try:
                st = os.lstat(fpath)
                if not stat.S_ISREG(st.st_mode) or st.st_size == 0:
                    continue
            except OSError:
                continue

            session_id = secrets.token_hex(16)
            id_map[session_id] = row["library_id"]
            duration_ms = int(row["duration_ms"] or 0)
            position_ms = int(row["position_ms"] or 0)
            completed = bool(row["completed"])
            if completed or (duration_ms > 0 and position_ms >= int(duration_ms * COMPLETION_RATIO)):
                position_ms = 0

            entry = {
                "id": session_id,
                "title": row["title"],
                "kind": row["kind"],
                "series": row["series_title"],
                "season": int(row["season"]),
                "episode": int(row["episode"]),
                "episode_title": row["episode_title"],
                "year": row["year"],
                "duration_ms": duration_ms,
                "position_ms": position_ms,
                "has_thumb": bool(row["thumb_path"] and Path(row["thumb_path"]).is_file()),
                "has_subtitle": bool(row["has_subtitle"] and find_sidecar_subtitle(fpath)),
                "strategy": row["strategy"],
            }
            items_out.append(entry)
            if position_ms > 0 and not completed:
                continue_watching.append((float(row["progress_updated_at"]), session_id))

        continue_watching.sort(key=lambda pair: pair[0], reverse=True)
        catalog = {
            "version": 1,
            "schema": 2,
            "items": items_out,
            "continue_watching": [sid for _, sid in continue_watching[:20]],
        }
        return catalog, id_map

    def update_progress(self, library_id: str, position_ms: int, duration_ms: int | None = None) -> dict:
        """Persist bounded resume progress; auto-clear from Continue Watching once >= 92%."""
        if type(position_ms) is not int or not (0 <= position_ms <= MAX_DURATION_MS):
            raise ValueError("position_ms must be an integer within [0, 86400000]")
        with self._connect() as conn:
            row = conn.execute("SELECT duration_ms FROM items WHERE library_id = ?", (library_id,)).fetchone()
            if row is None:
                raise KeyError("Unknown library_id")
            known_dur = int(row["duration_ms"] or 0)
            eff_dur = known_dur if known_dur > 0 else max(0, int(duration_ms or 0))
            bounded_pos = min(position_ms, eff_dur) if eff_dur > 0 else min(position_ms, 86_400_000)
            completed = 1 if (eff_dur > 0 and bounded_pos >= int(eff_dur * COMPLETION_RATIO)) else 0
            if completed:
                bounded_pos = 0
            now = time.time()
            conn.execute(
                """
                INSERT INTO progress (library_id, position_ms, duration_ms, completed, updated_at)
                VALUES (?, ?, ?, ?, ?)
                ON CONFLICT(library_id) DO UPDATE SET
                    position_ms=excluded.position_ms,
                    duration_ms=excluded.duration_ms,
                    completed=excluded.completed,
                    updated_at=excluded.updated_at
                """,
                (library_id, bounded_pos, eff_dur, completed, now),
            )
            return {"position_ms": bounded_pos, "duration_ms": eff_dur, "completed": bool(completed)}

    def clear_history(self) -> int:
        with self._connect() as conn:
            cur = conn.execute("DELETE FROM progress")
            return cur.rowcount

    def get_thumbnail_bytes(self, library_id: str) -> bytes | None:
        with self._connect() as conn:
            row = conn.execute("SELECT thumb_path FROM items WHERE library_id = ?", (library_id,)).fetchone()
        if not row or not row["thumb_path"]:
            return None
        p = Path(row["thumb_path"])
        try:
            st = os.lstat(p)
            if not stat.S_ISREG(st.st_mode) or st.st_size == 0 or st.st_size > MAX_THUMB_BYTES:
                return None
            return p.read_bytes()
        except OSError:
            return None

    def get_subtitles(self, library_id: str) -> list[dict]:
        with self._connect() as conn:
            row = conn.execute("SELECT path FROM items WHERE library_id = ?", (library_id,)).fetchone()
        if not row:
            return []
        sub = find_sidecar_subtitle(Path(row["path"]))
        return parse_subtitles(sub) if sub else []
