from __future__ import annotations

import gzip
import io
import json
import sqlite3
from concurrent.futures import ThreadPoolExecutor
from contextlib import closing
from pathlib import Path
from uuid import UUID

import pytest
from fastapi.testclient import TestClient
from PIL import Image

from app.db.archive_db import ArchiveDB
from app.db.archive_identity import ArchiveGuard, ArchiveMismatch
from app.main import create_app

API = "/api/v1/"
PUSH = API + "sync/push"
IDENTITY = API + "sync/identity"
VERIFY = API + "sync/verify-content"
TEST_PASSWORD = "Example#OnlyForTests8"


def item(i):
    return {
        "platform": "zhihu",
        "platformId": f"zhihu_answer_{i}",
        "recordType": "answer",
        "content": f"本地正文{i}",
        "captureTime": 1700000000000 + i,
    }


def snap(i):
    return {
        "key": f"capture:demo:{i}",
        "platform": "zhihu",
        "identityId": f"zhihu_answer_{i}",
        "captureTime": 1700000000000 + i,
        "legacy": False,
        "recordJson": json.dumps({"version": 1, **item(i)}, ensure_ascii=False),
    }


def setup(client):
    client.post(API + "auth/setup", json={"password": TEST_PASSWORD}).raise_for_status()


def test_identity_migrates_existing_data_and_is_cheap_after_restart(tmp_path):
    path = tmp_path / "db" / "archive.sqlite"
    with closing(ArchiveDB(path)) as db:
        db.upsert_batch([item(1), item(2)], [snap(1)])
    with closing(sqlite3.connect(path)) as c, c:
        # Reproduce the v1.3 schema with real data, including the old audit table.
        for t in ("records", "snapshots"):
            for action in ("insert", "delete", "change"):
                c.execute(f"DROP TRIGGER identity_{action}_{t}")
        c.execute("DROP TABLE archive_identity")
        for col in ("snapshots_received", "snapshots_skipped", "snapshots_rejected"):
            c.execute(f"ALTER TABLE sync_audit DROP COLUMN {col}")
    with closing(ArchiveDB(path)) as db:
        initial = db.identity()
        assert UUID(initial["archiveId"]).version == 4
        assert initial["archiveGeneration"] == 1
        assert (initial["recordsCount"], initial["snapshotsCount"]) == (2, 1)
        assert db.get_counts_and_stats()["last_sync"]["snapshots_received"] is None
        assert db.read(lambda c: c.execute("PRAGMA quick_check").fetchone()[0]) == "ok"
    with closing(ArchiveDB(path)) as db:
        sql = []
        db.read(lambda c: c.set_trace_callback(sql.append))
        for _ in range(250):
            assert db.identity() == initial
        db.read(lambda c: c.set_trace_callback(None))
        assert len(sql) == 250
        assert all("FROM archive_identity" in stmt and "count(" not in stmt.lower() for stmt in sql)
        before = db.upsert_batch([item(1)], [snap(1)])
        assert before["identity"] == initial
        assert before["acked_snapshot_keys"] == ["capture:demo:1"]
        after = db.upsert_batch([{**item(1), "content": "同一条更新"}], [snap(2)])
        assert after["identity"]["archiveGeneration"] > initial["archiveGeneration"]
        assert after["identity"]["recordsCount"] == 2
        assert after["identity"]["snapshotsCount"] == 2


def test_lineage_atomic_rollback_reset_and_older_copy(tmp_path):
    path = tmp_path / "archive.sqlite"
    with closing(ArchiveDB(path)) as db:
        db.upsert_batch([item(1)], [snap(1)])
        state = db.identity()
        old = db.backup_online(tmp_path / "copies")
        db.upsert_batch([item(2)], [snap(2)])
        latest = db.identity()
        assert latest["archiveGeneration"] > state["archiveGeneration"]

        def erase(c):
            c.execute("DELETE FROM records")
            c.execute("DELETE FROM snapshots")

        def rolled_back(c):
            erase(c)
            raise RuntimeError("intentional rollback")

        with pytest.raises(RuntimeError):
            db.write(rolled_back)
        assert db.identity() == latest
        db.write(erase)
        empty = db.identity()
        assert empty["archiveId"] != latest["archiveId"]
        assert empty["recordsCount"] == empty["snapshotsCount"] == 0
        with pytest.raises(ArchiveMismatch):
            db.upsert_batch([item(3)], [], expected=ArchiveGuard(latest["archiveId"], 0))
        assert db.identity() == empty
    with closing(ArchiveDB(old)) as db:
        assert db.identity() == state
        guard = ArchiveGuard(latest["archiveId"], latest["archiveGeneration"])
        with pytest.raises(ArchiveMismatch):
            db.upsert_batch([item(3)], [], expected=guard)
        with pytest.raises(ArchiveMismatch):
            db.content_digests([], ["capture:demo:1"], expected=guard)
        assert db.identity() == state
    with closing(ArchiveDB(tmp_path / "different.sqlite")) as db:
        assert db.identity()["archiveId"] not in {empty["archiveId"], state["archiveId"]}


def test_concurrent_push_returns_committed_count_and_generation(archive_and_fts):
    db, _ = archive_and_fts
    initial = db.identity()
    guard = ArchiveGuard(initial["archiveId"], 1)

    def submit(i):
        return db.upsert_batch([item(i)], [snap(i)], expected=guard)["identity"]

    with ThreadPoolExecutor(max_workers=6) as pool:
        states = list(pool.map(submit, range(24)))
    assert {s["recordsCount"] for s in states} == set(range(1, 25))
    assert all(s["recordsCount"] == s["snapshotsCount"] for s in states)
    assert len({s["archiveGeneration"] for s in states}) == 24
    assert db.identity()["archiveGeneration"] == max(s["archiveGeneration"] for s in states)


def test_authenticated_lineage_headers_cover_records_and_media(tmp_path):
    app = create_app(data_dir=tmp_path / "temp", start_workers=False)
    with TestClient(app) as admin:
        assert admin.get(IDENTITY).status_code == 401
        assert admin.get(API + "search/facets").status_code == 401
        setup(admin)
        token = admin.post(API + "auth/tokens", json={"name": "Phone"}).json()["token"]
        admin.cookies.clear()
        admin.headers.update({"Authorization": "Bearer " + token})
        response = admin.get(IDENTITY)
        assert response.headers["cache-control"] == "no-store"
        state = response.json()
        for endpoint in ("capabilities", "sync/status", "search/facets"):
            data = admin.get(API + endpoint).json()
            assert all(data[k] == v for k, v in state.items())
        caps = admin.get(API + "capabilities").json()
        assert caps["verifyBatchLimit"] == 1000
        assert caps["threadContext"] == caps["searchFacets"] == 1
        url = "https://pic1.zhimg.com/test.jpg"
        picture = io.BytesIO()
        Image.new("RGB", (48, 48), "black").save(picture, "JPEG")
        for headers in ({"X-Archive-Id": "another"}, {"X-Archive-Min-Generation": "2"}):
            for method, endpoint, body in (
                ("POST", "sync/push", {"json": {"records": [item(1)]}}),
                ("POST", "sync/verify-content", {"json": {"snapshotKeys": ["s"]}}),
                ("POST", "sync/verify", {"json": {"identities": [item(1)]}}),
                ("POST", "media/upload", {"params": {"url": url}, "content": picture.getvalue()}),
                ("POST", "media/exists", {"json": {"urls": [url]}}),
                ("POST", "search", {"json": {"query": "test"}}),
                ("GET", "search/facets", {}),
                ("GET", "library/topic", {"params": {"platform": "zhihu", "platformId": "zhihu_question_1"}}),
                ("GET", "records/by-identity", {"params": {"platform": "zhihu", "platform_id": "zhihu_answer_1"}}),
                ("GET", "media/proxy", {"params": {"url": url}}),
                ("POST", "sync/retry-failed", {"json": {"queue": "all"}}),
            ):
                r = admin.request(method, API + endpoint, headers=headers, **body)
                assert r.status_code == 409, (r.text, endpoint)
                assert r.json()["code"] == "archive_mismatch"
        assert app.state.container.archive_db.get_counts_and_stats()["media"]["total"] == 0
        assert not any(p.is_file() for p in app.state.container.paths.media_orig_dir.rglob("*"))
        assert admin.get(IDENTITY).json() == state
        bad = admin.post(PUSH, json={"records": [item(1)]}, headers={"X-Archive-Min-Generation": "-1"})
        assert bad.status_code == 422
        guard = {"X-Archive-Id": state["archiveId"], "X-Archive-Min-Generation": "1"}
        data = admin.post(PUSH, json={"records": [item(1)], "snapshots": [snap(1)]}, headers=guard).json()
        assert data["archiveId"] == state["archiveId"]
        assert data["recordsCount"] == data["snapshotsCount"] == 1
        ok = admin.post(API + "media/upload", params={"url": url}, headers=guard, content=picture.getvalue())
        assert ok.status_code == 200, ok.text
        assert admin.get(IDENTITY).json()["archiveGeneration"] == data["archiveGeneration"]
        check = admin.post(
            VERIFY, json={"identities": [item(1)] * 500, "snapshotKeys": [snap(1)["key"]] * 500}, headers=guard
        )
        assert check.status_code == 200
        digests = check.json()["digests"]
        assert len(digests) == 1000 and digests[0] == digests[499] and digests[499] != digests[500]
        assert len(digests[999]) == 64
        assert admin.post(VERIFY, json={"snapshotKeys": ["s"] * 1001}, headers=guard).status_code == 422
        assert admin.post(VERIFY, json={"snapshotKeys": ["s"] * 201}).status_code == 422


def test_gzip_records_then_historical_receipts_with_replay_and_rejection(tmp_path):
    app = create_app(data_dir=tmp_path / "temp", start_workers=False)
    with TestClient(app) as client:
        setup(client)
        db = app.state.container.archive_db

        def send(records, snaps):
            payload = {"protocolVersion": 1, "deviceName": "Example", "records": records, "snapshots": snaps}
            raw = gzip.compress(json.dumps(payload, ensure_ascii=False).encode())
            response = client.post(
                PUSH, content=raw, headers={"Content-Type": "application/json", "Content-Encoding": "gzip"}
            )
            assert response.status_code == 200, response.text
            return response.json(), db.get_counts_and_stats()["last_sync"]

        records = [item(i) for i in range(118)]
        snapshots = [snap(i) for i in range(118)]
        result, audit = send(records, [])
        assert result["recordsInserted"] == 118 and result["snapshotsInserted"] == 0
        assert audit["snapshots_received"] == 0
        result, audit = send([], snapshots)
        keys = [x["key"] for x in snapshots]
        assert result["snapshotsInserted"] == audit["snapshots_inserted"] == 118
        assert result["ackedSnapshotKeys"] == keys
        assert audit["snapshots_received"] == 118
        result, audit = send(records, snapshots)
        assert result["snapshotsInserted"] == 0 and audit["snapshots_skipped"] == 118
        assert result["ackedSnapshotKeys"] == keys
        result, audit = send([], [None, snapshots[1], {**snapshots[2], "recordJson": "different"}, snap(118)])
        assert result["ackedSnapshotKeys"] == [keys[1], snap(118)["key"]]
        assert [r["index"] for r in result["snapshotsRejected"]] == [0, 2]
        assert (
            audit["snapshots_received"],
            audit["snapshots_inserted"],
            audit["snapshots_skipped"],
            audit["snapshots_rejected"],
        ) == (4, 1, 1, 2)
        assert result["snapshotsCount"] == 119
        assert (
            db.read(lambda c: c.execute("SELECT record_json FROM snapshots WHERE snap_key=?", (keys[2],)).fetchone()[0])
            == snapshots[2]["recordJson"]
        )


def test_recovery_has_an_independent_identity(tmp_path):
    app = create_app(data_dir=tmp_path / "origin", start_workers=False)
    with TestClient(app) as client:
        setup(client)
        client.post(PUSH, json={"records": [item(1)], "snapshots": [snap(1)]}).raise_for_status()
        source = client.get(IDENTITY).json()
        vault = app.state.container.vault

        def progress(*_):
            pass

        backup = vault.backup(progress)
        result = vault.recover(progress, backup["id"])
        restored = Path(result["directory"]) / "db" / "archive.sqlite"
        with closing(ArchiveDB(restored)) as independent:
            fresh = independent.identity()
            assert fresh["archiveId"] != source["archiveId"]
            assert fresh["recordsCount"] == fresh["snapshotsCount"] == 1
            assert fresh["archiveGeneration"] == 1
        assert client.get(IDENTITY).json() == source
