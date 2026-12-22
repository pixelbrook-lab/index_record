import sqlite3
from contextlib import closing
from types import SimpleNamespace

import pytest
from fastapi import HTTPException

from app.api.media_routes import (
    MediaExistsRequest,
    _lookup_media_batch,
    get_media_status,
)
from app.services.content_render import url_match_candidates


def test_batch_matches_single_url_ranking_deduplicates_and_keeps_positions():
    with closing(sqlite3.connect(":memory:")) as c:
        c.row_factory = sqlite3.Row
        c.execute(
            "CREATE TABLE media_map(id INTEGER PRIMARY KEY,url TEXT UNIQUE,status TEXT,sha256 TEXT,last_error TEXT)"
        )
        photo = "https://img.stage1st.com/forum/202612/21/original.jpg"
        mirror = photo.replace("stage1st", "saraba1st")
        missing = photo.replace("original", "missing")
        pending = photo.replace("original", "pending")
        failed = photo.replace("original", "failed")
        expired = photo + "?format=thumb"
        fixtures = [
            (photo, "GONE", "", "HTTP 403"),
            (mirror, "DONE", "abc", ""),
            (mirror.replace("https:", "http:"), "DONE", "def", ""),
            (pending, "PENDING", "", ""),
            (failed, "FAILED", "", "timeout"),
            (expired, "GONE", "", "HTTP 403"),
        ]
        c.executemany(
            "INSERT INTO media_map(url,status,sha256,last_error) VALUES(?,?,?,?)",
            fixtures,
        )
        inputs = [
            photo,
            mirror,
            missing,
            pending,
            expired,
            failed,
            photo,
            mirror.replace("https:", "http:"),
        ]
        inputs += [
            f"https://img.stage1st.com/forum/202612/21/empty{i}.png"
            for i in range(100 - len(inputs))
        ]
        seen = []
        c.set_trace_callback(lambda statement: seen.append(1))
        rows = _lookup_media_batch(c, inputs)
        c.set_trace_callback(None)
        assert len(seen) == 1
        for url, hit in zip(inputs, rows, strict=True):
            variants = url_match_candidates(url)
            placeholders = ",".join("?" for _ in variants)
            prior = c.execute(
                f"SELECT id FROM media_map WHERE url IN ({placeholders}) "
                "ORDER BY (status='DONE') DESC,(url=?) DESC,id LIMIT 1",
                (*variants, url),
            ).fetchone()
            assert (hit["id"] if hit else None) == (prior["id"] if prior else None)
        checks = []

        def stored(digest, thumb):
            assert not thumb
            checks.append(digest)
            return digest == "abc"

        services = SimpleNamespace(
            archive_db=SimpleNamespace(read=lambda f: f(c), identity=lambda guard: {}),
            worker_manager=SimpleNamespace(
                media_worker=SimpleNamespace(resolve_stored_file=stored)
            ),
        )
        outcome = get_media_status(
            MediaExistsRequest(urls=inputs), expected=None, container=services
        )
        assert outcome["states"] == (
            [
                "stored",
                "stored",
                "missing",
                "pending",
                "denied",
                "retry",
                "stored",
                "missing",
            ]
            + ["missing"] * 92
        )
        assert checks == ["abc", "def"]
        with pytest.raises(HTTPException) as error:
            _lookup_media_batch(c, [photo, "invalid"])
        assert error.value.status_code == 422
