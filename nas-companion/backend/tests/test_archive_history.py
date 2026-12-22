"""Archival policy tests use only synthetic captures, never a live forum."""

from __future__ import annotations

import hashlib
import io
import json
import sqlite3
import zipfile
from contextlib import closing
from pathlib import Path

import pytest
from fastapi.testclient import TestClient
from PIL import Image

from app.db.archive_db import ArchiveDB
from app.main import create_app
from app.security import safe_media_path
from app.services.archive_history import read_history
from app.services.importer import import_backup_zip

URL = "https://img.stage1st.com/forum/202610/26/synthetic.png"
URL2 = "https://img.stage1st.com/forum/202610/26/other.png"
CONTENT = f'<p>旧楼教程</p><img src="{URL}">'
KEY = "stage1st_comment_17_42"
BANNER = "提示: <em>作者被禁止或删除 内容自动屏蔽</em>"
API = "/api/v1/library/history"
PARAM = {"platform": "stage1st", "platformId": KEY}


def record(time, body=CONTENT, *, key=KEY, platform="stage1st", floor=42, **attrs):
    return {
        "platform": platform,
        "platformId": key,
        "recordType": "comment",
        "parentId": "stage1st_post_17",
        "captureTime": time,
        "publishTime": 100,
        "content": body,
        "contentFormat": "html",
        "extraMetadata": json.dumps({"floor": floor, **attrs}, ensure_ascii=False),
    }


def snapshot(row, key=None):
    return {
        "platform": row["platform"],
        "identityId": row["platformId"],
        "key": key or f"{row['platformId']}-{row['captureTime']}",
        "captureTime": row["captureTime"],
        "recordJson": json.dumps(row, ensure_ascii=False),
    }


def history(db, **kwargs):
    return db.read(lambda c: read_history(c, "stage1st", KEY, **kwargs))


def current(db, key=KEY):
    return db.read(lambda c: dict(c.execute("SELECT * FROM records WHERE platform_id=?", (key,)).fetchone()))


def test_omit_replace_renumber_and_replay_keep_every_identity(archive_and_fts):
    db, _ = archive_and_fts
    old = record(100, reference_ids=["stage1st_comment_17_11", "stage1st_comment_18_12"])
    db.upsert_batch([old], [snapshot(old)])
    elsewhere = record(200, "只加载了下一页", key="stage1st_comment_17_83", floor=83)
    db.upsert_batch([elsewhere], [snapshot(elsewhere)])
    assert current(db)["content"] == CONTENT
    assert history(db)["status"] == "visible"
    # Same displayed number does not transfer ownership, even when both have images.
    replacement = record(300, "新来的楼层", key="stage1st_comment_17_77")
    db.upsert_batch([replacement], [snapshot(replacement)])
    moved = record(400, "新来的楼层", key=replacement["platformId"], floor=41)
    db.upsert_batch([moved], [snapshot(moved)])
    db.upsert_batch([moved], [snapshot(moved)])
    assert db.identity()["recordsCount"] == 3
    assert db.identity()["snapshotsCount"] == 4
    assert current(db)["content"] == CONTENT
    assert history(db)["items"][0]["references"] == ["stage1st_comment_17_11"]
    data = db.read(lambda c: read_history(c, "stage1st", moved["platformId"]))
    assert [item["floor"] for item in data["items"]] == [41, 42]


@pytest.mark.parametrize("platform", ["stage1st", "nga", "tieba"])
@pytest.mark.parametrize("reverse", [False, True])
def test_zip_status_delivery_order_does_not_remove_readable_body(archive_and_fts, platform, reverse):
    db, fts = archive_and_fts
    orig = record(100, platform=platform)
    marker = record(300, "已删除", platform=platform, archive_visibility="deleted")
    entries = [marker, orig] if reverse else [orig, marker]
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w") as z:
        z.writestr("records.jsonl", "".join(json.dumps(v) + "\n" for v in entries))
        z.writestr("snapshots.jsonl", "".join(json.dumps(snapshot(v)) + "\n" for v in entries))
    first = import_backup_zip(buf.getvalue(), db, fts)
    other = import_backup_zip(buf.getvalue(), db, fts)
    assert first["snapshots_inserted"] == other["snapshots_skipped"] == 2
    saved = current(db)
    meta = json.loads(saved["extra_metadata"])
    assert meta["archive_body_time"] == 100
    assert meta["archive_visibility"] == "deleted"
    assert saved["content"] == CONTENT and saved["capture_time"] == 300 and saved["image_count"] == 1
    assert fts.search_text_exact("旧楼教程") == [saved["id"]]
    assert not fts.search_text_exact("已删除")
    info = db.read(lambda c: read_history(c, platform, KEY))
    assert [v["status"] for v in info["items"]] == ["deleted", "visible"]
    assert info["lastReadableVersion"] == info["items"][1]["version"]


def test_delayed_full_body_behind_marker_and_shorter_recovery(archive_and_fts):
    db, _ = archive_and_fts
    for rec in [record(300, BANNER), record(200, "第二版"), record(100, "第一版")]:
        db.upsert_batch([rec], [])
    state = current(db)
    assert state["content"] == "第二版" and state["capture_time"] == 300
    assert json.loads(state["extra_metadata"])["archive_body_time"] == 200
    assert history(db)["status"] == "unavailable"
    assert [f["preview"] for f in history(db)["items"]] == ["", "第二版", "第一版"]
    db.upsert_batch([record(400, "短"), record(350, BANNER)], [])
    saved = current(db)
    assert saved["content"] == "短" and saved["capture_time"] == 400
    assert "archive_visibility" not in json.loads(saved["extra_metadata"])
    assert history(db)["status"] == "visible"
    for i, payload in enumerate(("该内容已删除", f"<blockquote>{BANNER}</blockquote>后续", "作者已撤回"), 5):
        db.upsert_batch([record(i * 100, payload)], [])
        assert current(db)["content"] == payload
        assert history(db)["status"] == "visible"


def test_payload_versions_survive_partial_data_and_duplicate_snapshot(archive_and_fts):
    db, _ = archive_and_fts
    original = record(100, "<p>第一版</p>")
    repeated = record(200, "<p>第一版</p>")
    short = record(300, "短")
    for r in (original, repeated, repeated, short):
        db.upsert_batch([r], [snapshot(r)])
    result = history(db, page=1, size=1)
    assert result["total"] == 2
    older = result["items"][0]
    assert older["observations"] == 2
    assert (older["capturedAt"], older["lastSeenAt"]) == (100, 200)
    assert "body" not in older and "images" not in older
    assert history(db, version=older["version"])["items"][0]["body"] == "第一版"
    assert history(db, version=older["version"] + 1) is None
    assert history(db, page=99)["items"] == []


def image(color):
    data = io.BytesIO()
    Image.new("RGB", (24, 32), color).save(data, format="PNG")
    return data.getvalue()


@pytest.fixture
def live(tmp_path, monkeypatch):
    monkeypatch.delenv("INDEX_RECORD_BACKUP_DIR", raising=False)
    app = create_app(data_dir=tmp_path / "data", start_workers=False)
    with TestClient(app) as client:
        assert client.get(API, params=PARAM).status_code == 401
        client.post("/api/v1/auth/setup", json={"password": "UnitTest-Only#908"}).raise_for_status()
        yield client, app.state.container


def _send(client, rows, snapshots=None):
    r = client.post(
        "/api/v1/sync/push",
        json={"records": rows, "snapshots": snapshots if snapshots is not None else [snapshot(v) for v in rows]},
    )
    r.raise_for_status()
    assert not r.json()["recordsRejected"]
    return r.json()


def _upload(client, color, url=URL):
    post = client.post("/api/v1/media/upload", params={"url": url}, content=image(color))
    post.raise_for_status()
    return post.json()["sha256"]


def test_relay_preserves_old_bytes_under_same_url_and_vault(live):
    client, app = live
    db = app.archive_db
    _send(client, [record(100)])
    old_sha = _upload(client, "red")
    info = client.get(API, params=PARAM).json()
    previous = info["items"][0]
    assert previous["storedCount"] == 1
    version = previous["version"]
    assert 0 < version <= 2**52
    endpoint = f"{API}/{version}"
    original = client.get(endpoint + "/images/0", params=PARAM)
    assert original.status_code == 200 and hashlib.sha256(original.content).hexdigest() == old_sha
    new_sha = _upload(client, "blue")
    assert old_sha != new_sha
    _send(client, [record(200)])
    result = client.get(API, params=PARAM).json()
    assert result["total"] == 2
    newest = result["items"][0]
    assert newest["version"] != version
    assert client.get(endpoint + "/images/0", params=PARAM).content == original.content
    assert client.get(endpoint, params=PARAM).json()["items"][0]["images"][0]["sha256"] == old_sha
    newer = client.get(f"{API}/{newest['version']}/images/0", params=PARAM)
    assert hashlib.sha256(newer.content).hexdigest() == new_sha
    assert client.get(endpoint + "/images/1", params=PARAM).status_code == 404
    assert client.get(endpoint, params=dict(PARAM, platformId="stage1st_comment_17_1")).status_code == 404
    assert client.get(endpoint, params=PARAM, headers={"X-Archive-Id": "other"}).status_code == 409
    # Reader defaults to the no-image projection, even when requesting a version.
    compact = history(db, version=version)
    assert old_sha not in json.dumps(compact)
    assert "images" not in compact["items"][0]

    def status(*_):
        pass

    assert not app.vault.inspect(status)["missing"]
    backup = app.vault.backup(status)
    assert backup["images"] == 2
    assert app.vault.verify(status, backup["id"])["checked"] == 2
    recovered = app.vault.recover(status, backup["id"])
    restored = Path(recovered["directory"])
    with closing(ArchiveDB(restored / "db/archive.sqlite")) as replica:
        assert replica.identity()["archiveId"] != info["archiveId"]
        assert history(replica, version=version) is None
        restored_items = history(replica)["items"]
        assert len(restored_items) == 2 and restored_items[-1]["storedCount"] == 1
    assert safe_media_path(restored / "media/orig", old_sha, "png").read_bytes() == original.content


def test_history_handles_explicit_notices_untrusted_legacy_and_missing_files(live):
    client, app = live
    orig = record(100)
    _send(client, [orig], [snapshot(orig), snapshot(record(1, CONTENT, floor=1))])
    sha = _upload(client, "red")
    data = client.get(API, params=PARAM).json()
    old = data["items"][-1]
    detail = client.get(f"{API}/{old['version']}", params=PARAM).json()["items"][0]
    assert detail["images"][0]["state"] == "unverified"
    assert client.get(f"{API}/{old['version']}/images/0", params=PARAM).status_code == 404
    _send(client, [record(200, BANNER)])
    assert current(app.archive_db)["content"] == CONTENT
    data = client.get(API, params=PARAM).json()
    assert data["status"] == "unavailable"
    uri = f"{API}/{data['lastReadableVersion']}/images/0"
    assert client.get(uri, params=PARAM).status_code == 200
    path = safe_media_path(app.paths.media_orig_dir, sha, "png")
    path.write_bytes(b"bad fixture")
    assert client.get(uri, params=PARAM).status_code == 409


def test_legacy_snapshot_lookup_is_query_only_and_ignores_cross_identity_data(archive_and_fts):
    db, _ = archive_and_fts
    db.upsert_batch(
        [],
        [
            snapshot(record(100, "正文")),
            dict(snapshot(record(200, "错位", key="stage1st_comment_17_1")), identityId=KEY),
            dict(snapshot(record(300, "无效")), recordJson="{"),
        ],
    )
    with closing(sqlite3.connect(db.db_path.as_uri() + "?mode=ro", uri=True)) as c:
        c.row_factory = sqlite3.Row
        c.execute("PRAGMA query_only=on")
        before = c.total_changes
        data = read_history(c, "stage1st", KEY)
        assert data["total"] == 1 and not data["complete"]
        assert data["items"][0]["preview"] == "正文"
        assert c.total_changes == before


def test_mobile_retained_body_before_first_sync_keeps_its_image(live):
    client, app = live
    item = record(300, CONTENT, archive_visibility="deleted", archive_body_time=100)
    _send(client, [item], [snapshot(record(100)), snapshot(record(300, "[removed]", archive_visibility="deleted"))])
    _upload(client, "purple")
    listed = history(app.archive_db)
    assert listed["status"] == "deleted"
    assert [x["capturedAt"] for x in listed["items"]] == [300, 100]
    assert listed["items"][1]["storedCount"] == 1
    link = f"{API}/{listed['lastReadableVersion']}/images/0"
    assert client.get(link, params=PARAM).status_code == 200


def test_partial_blank_after_deletion_does_not_clear_or_reassign_content(archive_and_fts):
    db, _ = archive_and_fts
    old = record(100)
    old.update(authorName="原作者", authorId="9")
    hidden = record(300, "用户不可见", archive_visibility="unavailable")
    hidden.update(authorName="访客", authorId="0", publishTime=999)
    db.upsert_batch([old, hidden, record(350, "  ")], [])
    row = current(db)
    assert row["content"] == CONTENT and row["author_name"] == "原作者"
    assert row["author_id"] == "9" and row["publish_time"] == 100
    assert history(db)["status"] == "unavailable"


def test_image_change_and_reference_removal_even_when_text_matches(live):
    client, app = live
    before = record(100, "同一份文字", images=[URL, URL2], reference_ids=["stage1st_comment_17_11"])
    _send(client, [before])
    old_hashes = [_upload(client, color, link) for color, link in [("purple", URL), ("red", URL2)]]
    after = record(200, "同一份文字", images=[URL2], reference_ids=[])
    _send(client, [after])
    marks = history(app.archive_db)["items"]
    assert [v["imageCount"] for v in marks] == [1, 2]
    assert marks[0]["references"] == [] and marks[1]["references"] == ["stage1st_comment_17_11"]
    old = history(app.archive_db, version=marks[1]["version"], include_images=True)["items"][0]
    assert [f["sha256"] for f in old["images"]] == old_hashes
    assert all(f["position"] == i for i, f in enumerate(old["images"]))
    _send(client, [record(300, "作者恢复为文字", images=[], reference_ids=[])])
    assert not current(app.archive_db)["image_count"]
    assert (
        history(app.archive_db, version=marks[1]["version"], include_images=True)["items"][0]["images"] == old["images"]
    )


def test_cross_role_retrieval_fences_platform_archive_and_identity(archive_and_fts):
    db, _ = archive_and_fts
    first = record(100, "原帖", platform="twitter", key="twitter_tweet_41")
    second = record(200, "后续", platform="twitter", key="twitter_comment_41")
    wrong = record(100, "其他", platform="twitter", key="twitter_tweet_42")
    db.upsert_batch(
        [first, second, wrong], [dict(snapshot(r), identityId="twitter_status_41") for r in [first, second]]
    )

    def load(key):
        return db.read(lambda c: read_history(c, "twitter", key))

    results = [load(key) for key in ("twitter_status_41", "twitter_tweet_41", "twitter_comment_41")]
    versions = [v["version"] for v in results[0]["items"]]
    assert len(versions) == 2 and all([v["version"] for v in result["items"]] == versions for result in results)
    assert db.read(lambda c: read_history(c, "twitter", "twitter_status_42", version=versions[0])) is None
    assert db.read(lambda c: read_history(c, "stage1st", "twitter_status_41", version=versions[0])) is None


def test_identical_revisits_do_not_copy_snapshot_payload(archive_and_fts):
    db, _ = archive_and_fts
    for ts in range(10, 26):
        data = record(ts, CONTENT, views=ts)
        db.upsert_batch([data], [snapshot(data)])
    versions = history(db)
    assert versions["total"] == 1
    assert versions["items"][0]["observations"] == 16
    assert db.read(lambda c: c.execute("SELECT count(*) FROM history_frames").fetchone()[0]) == 0


@pytest.mark.parametrize("platform", ["stage1st", "nga", "tieba"])
def test_blank_forum_capture_is_not_a_new_body_or_a_deletion(archive_and_fts, platform):
    db, _ = archive_and_fts
    origin = record(100, "旧文", platform=platform, images=[URL], reference_ids=["stage1st_comment_17_19"])
    blank = record(200, "  ", platform=platform, images=[], reference_ids=[])
    db.upsert_batch([origin], [snapshot(origin)])
    db.upsert_batch([blank], [snapshot(blank)])
    row = current(db)
    assert row["content"] == "旧文" and row["image_count"] == 1
    assert "archive_visibility" not in json.loads(row["extra_metadata"])
    assert json.loads(row["extra_metadata"])["reference_ids"] == ["stage1st_comment_17_19"]
    assert db.identity()["snapshotsCount"] == 2


def test_detached_pending_images_cannot_claim_the_bytes_of_a_later_capture(live):
    client, app = live
    _send(client, [record(100, CONTENT)])
    _send(client, [record(200, "清空配图")])
    _send(client, [record(300, CONTENT)])
    _upload(client, "green")
    versions = history(app.archive_db)
    assert versions["total"] == 3
    assert versions["items"][0]["storedCount"] == 1
    assert versions["items"][-1]["storedCount"] == 0


def test_streamed_legacy_history_is_bounded_without_per_capture_queries(archive_and_fts):
    db, _ = archive_and_fts
    db.upsert_batch([record(4500)], [])
    for start in range(1, 4301, 100):
        db.upsert_batch([], [snapshot(record(k)) for k in range(start, start + 100)], fsync_wal=False)
    before = db.identity()
    with closing(sqlite3.connect(db.db_path.as_uri() + "?mode=ro", uri=True)) as c:
        c.row_factory = sqlite3.Row
        c.execute("PRAGMA query_only=on")
        calls = []
        c.set_trace_callback(lambda sql: calls.append(sql.split()[0]))
        result = read_history(c, "stage1st", KEY)
        assert result["complete"] is False
        assert result["observedAt"] == 4500
        assert len(calls) < 48
        assert c.total_changes == 0
    assert db.identity() == before
    assert before["snapshotsCount"] == 4300
