import concurrent.futures
import threading
import time

from app.workers import manager


def test_cold_thumbnail_scan_does_not_block_concurrent_readers(monkeypatch, tmp_paths):
    started, release = threading.Event(), threading.Event()
    calls = []

    def stalled(path):
        calls.append(path)
        started.set()
        release.wait(5)
        return 17654

    monkeypatch.setattr(manager, "_dir_size_bytes", stalled)
    usage = manager.ThumbnailUsage(tmp_paths)
    try:
        with concurrent.futures.ThreadPoolExecutor(6) as pool:
            jobs = [pool.submit(usage.read) for _ in range(12)]
            assert started.wait(2)
            assert all(job.result(timeout=1) == (0, True) for job in jobs)
        assert calls == [tmp_paths.media_thumb_dir]
    finally:
        release.set()
    for _ in range(100):
        if usage.read() == (17654, False):
            break
        time.sleep(0.01)
    assert usage.read() == (17654, False)
    assert len(calls) == 1
    assert (tmp_paths.db_dir / "thumbnail-usage.cache").read_text() == "17654"


def test_stale_thumbnail_size_remains_available_on_error(monkeypatch, tmp_paths):
    (tmp_paths.db_dir / "thumbnail-usage.cache").write_text("1234")
    usage = manager.ThumbnailUsage(tmp_paths)
    calls = []
    def fail(path):
        calls.append(path)
        raise OSError("transient disk problem")
    monkeypatch.setattr(manager, "_dir_size_bytes", fail)
    assert usage.read()[0] == 1234
    for _ in range(100):
        if not usage.read()[1]:
            break
        time.sleep(0.01)
    assert usage.read() == (1234, False)
    assert len(calls) == 1
