"""Collection paging on synthetic current and pre-index archives."""

import json
import sqlite3
from contextlib import closing
from types import SimpleNamespace

import pytest
from fastapi import Response

from app.api.reading_routes import list_collection
from app.db.archive_db import SCHEMA_SQL, ArchiveDB


def _list(db, scope="all", tag="", page=0, size=80):
    services = SimpleNamespace(archive_db=SimpleNamespace(read=lambda fn: fn(db)))
    response = Response()
    result = list_collection(None, services, response, scope=scope, tag=tag, page=page, size=size)
    assert response.headers["Cache-Control"] == "no-store"
    return result


def _insert(db, platform, key, *, starred=False, tags=(), capture=1, updated=1, primary=True, title=""):
    return db.execute(
        """INSERT INTO records(platform,platform_id,is_starred,tags_json,capture_time,updated_at,
                               created_at,is_primary,title,plain_text,author_name)
           VALUES(?,?,?,?,?,?,0,?,?,?,?)""",
        (platform, key, starred, json.dumps(tags), capture, updated, primary, title, "文" * 170, "作者"),
    ).lastrowid


def _query(db, **kwargs):
    traces = []
    db.set_trace_callback(traces.append)
    try:
        result = _list(db, **kwargs)
    finally:
        db.set_trace_callback(None)
    return result, traces


def test_page_roles_keep_independent_clocks_filter_and_platform_boundaries():
    with closing(sqlite3.connect(":memory:")) as db:
        db.row_factory = sqlite3.Row
        db.executescript(SCHEMA_SQL)
        # A non-primary capture is eligible. The older primary record still
        # supplies display text, and equal tag clocks merge in insertion order.
        reply = _insert(
            db, "twitter", "twitter_comment_7", starred=True, tags=["旧", "共享"], capture=90, primary=False
        )
        tweet = _insert(db, "twitter", "twitter_tweet_7", tags=["共享", "新"], capture=10, title="主" * 200)
        db.executemany(
            "INSERT INTO reading_marks(record_id,later,later_at,starred_at,tags_at) VALUES(?,?,?,?,?)",
            [(reply, 0, 4, 30, 82), (tweet, 1, 17, 20, 82)],
        )
        # Identical storage strings on another platform are independent. A
        # non-role comment must not be merged into a Coolapk feed either.
        other = _insert(db, "other", "twitter_tweet_7", starred=True, updated=12)
        _insert(db, "other", "twitter_comment_7", tags=["其他角色"])
        _insert(db, "coolapk", "coolapk_feed_7", starred=True, updated=50)
        article = _insert(db, "coolapk", "coolapk_article_7", starred=True, updated=40)
        comment = _insert(db, "coolapk", "coolapk_comment_7", starred=True, updated=10)

        stars = _list(db, "starred")
        assert [item["id"] for item in stars["items"]] == [article, tweet, other, comment]
        assert stars["total"] == 4
        expected = {
            "id": tweet,
            "platform": "twitter",
            "platformId": "twitter_status_7",
            "title": "主" * 180,
            "excerpt": "文" * 130,
            "author": "作者",
            "captureTime": 10,
            "starred": True,
            "later": True,
            "tags": ["旧", "共享", "新"],
            "starredAt": 30,
            "laterAt": 17,
            "tagsAt": 82,
        }
        assert stars["items"][1] == expected
        assert stars["items"][2]["tags"] == []
        assert _list(db, "starred", " 旧 ")["items"] == [expected]
        assert _list(db, "starred", "新")["total"] == 0
        assert _list(db, "later", "旧")["total"] == 0
        assert _list(db, "later", "新")["items"] == [expected]
        assert _list(db, "tagged", "共享")["items"] == [expected]
        assert _list(db, "all", "共")["total"] == 0
        assert _list(db, "all")["total"] == 5


def test_bounded_batch_and_exact_total_on_empty_or_out_of_range_pages():
    with closing(sqlite3.connect(":memory:")) as db:
        db.row_factory = sqlite3.Row
        db.executescript(SCHEMA_SQL)
        empty, queries = _query(db)
        assert empty == {"ok": True, "items": [], "page": 0, "size": 80, "total": 0}
        assert len(queries) == 1
        for i in range(1, 85):
            for role in ("feed", "article", "rating"):
                rid = _insert(db, "coolapk", f"coolapk_{role}_{i}", starred=True, tags=["标签"], capture=i)
                db.execute("INSERT INTO reading_marks VALUES(?,1,?,?,?)", (rid, i, i, i))
        expected = [f"coolapk_feed_{i}" for i in range(84, 0, -1)]
        for scope in ("all", "starred", "later", "tagged"):
            first, queries = _query(db, scope=scope)
            assert len(queries) == 2
            assert first["total"] == 84 and len(first["items"]) == 80
            second = _list(db, scope, page=1)
            assert [item["platformId"] for item in first["items"] + second["items"]] == expected
            overflow, queries = _query(db, scope=scope, page=100000)
            assert overflow == {"ok": True, "items": [], "page": 100000, "size": 80, "total": 84}
            assert len(queries) == 1
            # An empty page must not fetch every grouped row into Python just
            # to recover the total.
            assert len(db.execute(queries[0]).fetchmany(2)) <= 1


@pytest.mark.parametrize("has_marks", [False, True])
def test_existing_archive_installs_partial_index_and_keeps_labels(tmp_path, has_marks):
    path = tmp_path / "existing.sqlite"
    with closing(sqlite3.connect(path)) as old:
        old.executescript(SCHEMA_SQL)
        old.execute("DROP INDEX idx_records_tagged")
        rid = _insert(old, "stage1st", "stage1st_post_41", starred=True, tags=["资料"])
        _insert(old, "stage1st", "stage1st_post_42")
        if has_marks:
            old.execute("INSERT INTO reading_marks VALUES(?,1,10,15,17)", (rid,))
        else:
            old.executescript("DROP TABLE reading_marks; DROP TABLE reading_progress;")
        old.commit()

    for _ in range(2):
        with closing(ArchiveDB(path)) as archive:
            indexes = archive.read(lambda db: db.execute("PRAGMA index_list(records)").fetchall())
            assert any(row["name"] == "idx_records_tagged" and row["partial"] == 1 for row in indexes)
            result = archive.read(lambda db: _list(db, "tagged", "资料"))
            assert result["total"] == 1
            item = result["items"][0]
            assert item["id"] == rid and item["tags"] == ["资料"] and item["starred"]
            assert item["later"] == has_marks
            assert (item["laterAt"], item["starredAt"], item["tagsAt"]) == ((10, 15, 17) if has_marks else (0, 0, 0))
