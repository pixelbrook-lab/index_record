from __future__ import annotations

import io
import sqlite3
import threading
import weakref
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

import numpy as np
import pytest
from PIL import Image, JpegImagePlugin

from app.db.archive_db import ArchiveDB
from app.security import SecurityError
from app.workers import ocr_worker
from app.workers.media_worker import inspect_and_make_thumbnail
from app.workers.ocr_worker import OcrWorker, _ocr_input


def test_reader_lifetime_matches_worker_not_archive(tmp_path):
    db = ArchiveDB(tmp_path / "archive.sqlite")
    try:
        first = db._get_read_conn()
        assert first is db._get_read_conn()
        replacement = db._reset_read_conn()
        with pytest.raises(sqlite3.ProgrammingError):
            first.execute("SELECT 1")
        for _ in range(5):
            with ThreadPoolExecutor(max_workers=3) as pool:
                barrier = threading.Barrier(3)

                def get_reader():
                    conn = db._get_read_conn()
                    barrier.wait(timeout=10)
                    assert db.read(lambda c: c.execute("SELECT count(*) FROM records").fetchone()[0]) == 0
                    return conn

                # Keep an explicit alias. The thread owns the connection and closes it on exit.
                stale = list(pool.map(lambda _: get_reader(), range(3)))
            assert len({id(c) for c in stale}) == 3
            for conn in stale:
                with pytest.raises(sqlite3.ProgrammingError):
                    conn.execute("SELECT 1")
            assert len(db._read_conns) == 1
            assert replacement is db._get_read_conn()
    finally:
        db.close()
    with pytest.raises(sqlite3.ProgrammingError):
        replacement.execute("SELECT 1")
    with pytest.raises(RuntimeError, match="closed"):
        db._get_read_conn()


def test_shutdown_also_closes_live_reader(tmp_path):
    db = ArchiveDB(tmp_path / "archive.sqlite")
    try:
        with ThreadPoolExecutor(max_workers=1) as pool:
            reader = pool.submit(db._get_read_conn).result(timeout=5)
            db.close()
            with pytest.raises(sqlite3.ProgrammingError):
                reader.execute("SELECT 1")
    finally:
        db.close()


def _rotated_jpeg(width=3200, height=1600) -> bytes:
    dst = io.BytesIO()
    with Image.new("RGB", (width, height), "red") as image:
        image.paste("blue", (width // 2, 0, width, height))
        exif = image.getexif()
        exif[274] = 6
        image.save(dst, format="JPEG", exif=exif)
    return dst.getvalue()


def test_thumb_decodes_jpeg_at_reduced_size_and_preserves_original(monkeypatch):
    source = _rotated_jpeg()
    decoded = []
    load = JpegImagePlugin.JpegImageFile.load

    def capture_decode(image, *args, **kwargs):
        if image.tile:
            decoded.append(image.size)
        return load(image, *args, **kwargs)

    monkeypatch.setattr(JpegImagePlugin.JpegImageFile, "load", capture_decode)
    ext, mime, width, height, original, thumb = inspect_and_make_thumbnail(source, thumb_max_side=400)
    assert decoded and all(w <= 800 and h <= 400 for w, h in decoded)
    assert (ext, mime, width, height, original) == ("jpg", "image/jpeg", 1600, 3200, source)
    with Image.open(io.BytesIO(thumb)) as preview:
        assert preview.size == (200, 400)
        assert preview.getpixel((100, 30))[0] > 200
        assert preview.getpixel((100, 370))[2] > 200


def test_oversize_exif_and_alpha_normalization_keep_caps_and_orientation():
    source = _rotated_jpeg(800, 400)
    prev_limit = Image.MAX_IMAGE_PIXELS
    with pytest.raises(SecurityError):
        inspect_and_make_thumbnail(source, max_pixels=60_000, hard_bomb_pixels=250_000)
    assert Image.MAX_IMAGE_PIXELS == prev_limit
    ext, mime, w, h, original, thumb = inspect_and_make_thumbnail(source, max_pixels=100_000, thumb_max_side=100)
    assert original != source
    assert (ext, mime) == ("jpg", "image/jpeg")
    assert w * h <= 100_000 and w < h
    with Image.open(io.BytesIO(original)) as full, Image.open(io.BytesIO(thumb)) as preview:
        assert full.size == (w, h)
        assert full.getexif().get(274, 1) == 1
        assert full.getpixel((30, 30))[0] > 200
        assert full.getpixel((30, h - 30))[2] > 200
        assert preview.height == 100 and preview.width < 100

    dst = io.BytesIO()
    with Image.new("RGBA", (500, 300), (255, 0, 0, 80)) as alpha:
        alpha.save(dst, format="PNG")
    ext, mime, w, h, original, thumb = inspect_and_make_thumbnail(dst.getvalue(), max_pixels=80_000)
    assert (ext, mime) == ("png", "image/png")
    with Image.open(io.BytesIO(original)) as rgba:
        assert rgba.getpixel((0, 0))[3] == 80
        assert w * h <= 80_000 and rgba.size == (w, h)


def test_ocr_uses_oriented_bounded_bgr_and_avoids_full_size_decode(tmp_path, monkeypatch):
    path = tmp_path / "photo.jpg"
    path.write_bytes(_rotated_jpeg(6200, 1600))
    decoded = []
    load = JpegImagePlugin.JpegImageFile.load

    def capture_decode(image, *args, **kwargs):
        if image.tile:
            decoded.append(image.size)
        return load(image, *args, **kwargs)

    monkeypatch.setattr(JpegImagePlugin.JpegImageFile, "load", capture_decode)
    image = _ocr_input(path)
    assert decoded and all(w < 6200 for w, _ in decoded)
    assert isinstance(image, np.ndarray) and image.flags.c_contiguous and image.flags.owndata
    assert image.shape[0] == 3072 and image.shape[1] <= 2048 and image.shape[2] == 3
    assert image[20, 20, 2] > 200
    assert image[-20, 20, 0] > 200


def test_ocr_waits_for_last_user_and_frees_session_before_trim(tmp_paths, archive_and_fts, monkeypatch):
    db, fts = archive_and_fts
    worker = OcrWorker(tmp_paths, db, fts)
    worker._reset_every_n = 1
    worker._engine_checked = worker._engine_available = True
    entered = threading.Event()
    finish = threading.Event()

    class FakeEngine:
        def __call__(self, path: str):
            if path.endswith("first.png"):
                entered.set()
                assert finish.wait(10)
            return ([([], "sample", 1)], None)

    worker._engine = FakeEngine()
    ref = weakref.ref(worker._engine)
    checks = []
    monkeypatch.setattr(ocr_worker, "trim_process_memory", lambda: checks.append(ref() is None))
    monkeypatch.setattr(ocr_worker, "_ocr_input", str)
    with ThreadPoolExecutor(max_workers=1) as pool:
        first = pool.submit(worker._run_sync, Path("first.png"))
        try:
            assert entered.wait(5)
            assert worker._run_sync(Path("second.png")) == "sample"
            assert not worker.evict_idle(idle_seconds=0)
            assert ref() is not None and checks == []
        finally:
            finish.set()
        assert first.result(timeout=5) == "sample"
    assert worker._running == 0 and worker._engine is None
    assert checks == [True]
