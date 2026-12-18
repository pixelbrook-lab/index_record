from __future__ import annotations

import concurrent.futures
import json

from app.db.archive_db import ArchiveDB
from app.db.fts_db import SearchFtsDB
from app.services.exporter import build_backup_zip_bytes
from app.services.importer import import_backup_zip
from app.services.relations import fetch_record_with_relations


def test_idempotent_upsert_ignores_client_id_and_preserves_unknown_fields(archive_and_fts):
    db, _ = archive_and_fts
    # Phone #1 pushes record with ObjectBox id=10
    r1 = db.upsert_batch(
        records=[
            {
                "version": 1,
                "id": 10,
                "platform": "future_mastodon",
                "recordType": "toot",
                "platformId": "mastodon_1001",
                "title": "旧标题",
                "content": "第一次捕获的正文",
                "authorName": "Alice",
                "publishTime": 1700000000000,
                "captureTime": 1700000001000,
                "extraMetadata": '{"likes": 5}',
                "contentFormat": "markdown",
                "futureProtocolField": "preserve_me",
            }
        ],
        snapshots=[
            {
                "version": 1,
                "key": "capture:snap-1",
                "platform": "future_mastodon",
                "identityId": "mastodon_1001",
                "captureTime": 1700000001000,
                "legacy": False,
                "recordJson": json.dumps({"version": 1, "title": "旧标题", "content": "第一次捕获的正文", "contentFormat": "markdown"}),
            }
        ],
    )
    assert r1["records_inserted"] == 1
    assert r1["acked_record_keys"] == ["future_mastodon:mastodon_1001"]
    assert r1["acked_snapshot_keys"] == ["capture:snap-1"]

    # After phone reinstall, ObjectBox id resets to 1, pushes same business key + newer capture
    r2 = db.upsert_batch(
        records=[
            {
                "version": 1,
                "id": 1,
                "platform": "future_mastodon",
                "recordType": "toot",
                "platformId": "mastodon_1001",
                "title": "",
                "content": "更新后的正文",
                "authorName": "Alice",
                "publishTime": 1700000000000,
                "captureTime": 1700000009000,
                "extraMetadata": '{"likes": 12}',
                "contentFormat": "markdown",
                "anotherFutureField": 42,
            }
        ],
        snapshots=[
            {
                "version": 1,
                "key": "capture:snap-1",  # duplicate snapshot key must be skipped idempotently
                "platform": "future_mastodon",
                "identityId": "mastodon_1001",
                "captureTime": 1700000001000,
                "legacy": False,
                "recordJson": json.dumps({"version": 1, "title": "旧标题", "content": "第一次捕获的正文", "contentFormat": "markdown"}),
            }
        ],
    )
    assert r2["records_inserted"] == 0
    assert r2["records_merged"] == 1
    assert r2["snapshots_inserted"] == 0
    assert r2["snapshots_skipped"] == 1

    # Verify exactly 1 row in archive, empty incoming title did not erase existing title, unknown fields merged
    rows = db.read(lambda conn: [dict(r) for r in conn.execute("SELECT * FROM records").fetchall()])
    assert len(rows) == 1
    assert rows[0]["title"] == "旧标题"
    assert rows[0]["content"] == "更新后的正文"
    extra_fields = json.loads(rows[0]["extra_fields_json"])
    assert extra_fields["futureProtocolField"] == "preserve_me"
    assert extra_fields["anotherFutureField"] == 42

    # Verify two-phase prune check
    verify = db.verify_identities([("future_mastodon", "mastodon_1001"), ("zhihu", "missing_999")])
    assert verify["all_present"] is False
    assert verify["found"] == ["future_mastodon:mastodon_1001"]
    assert verify["missing"] == ["zhihu:missing_999"]


def test_single_writer_queue_no_sqlite_lock_under_concurrency(archive_and_fts):
    db, _ = archive_and_fts

    def _worker(worker_idx: int) -> int:
        total = 0
        for i in range(15):
            res = db.upsert_batch(
                records=[
                    {
                        "platform": "zhihu",
                        "recordType": "answer",
                        "platformId": f"zhihu_answer_{worker_idx}_{i}",
                        "title": f"并发标题 {worker_idx}-{i}",
                        "content": f"并发正文内容 {worker_idx}-{i}",
                        "contentFormat": "plain_text",
                        "captureTime": 1700000000000 + worker_idx * 1000 + i,
                    }
                ],
                snapshots=[],
                fsync_wal=False,
            )
            total += res["records_inserted"]
        return total

    with concurrent.futures.ThreadPoolExecutor(max_workers=8) as pool:
        results = list(pool.map(_worker, range(8)))
    assert sum(results) == 120
    assert db.get_counts_and_stats()["records"] == 120


def test_online_backup_retention_rolling(tmp_paths, archive_and_fts):
    db, _ = archive_and_fts
    db.upsert_batch(
        [{"platform": "douban", "recordType": "review", "platformId": "db_1", "title": "书评", "content": "好书", "contentFormat": "plain_text"}],
        [],
    )
    created = []
    for i in range(5):
        p = db.backup_online(tmp_paths.backup_dir, retain_count=3)
        # Touch distinct filenames/mtimes to exercise rolling deletion
        distinct = tmp_paths.backup_dir / f"archive_2026010{i}_000000.sqlite"
        if p != distinct:
            p.replace(distinct)
        created.append(distinct)
    db.backup_online(tmp_paths.backup_dir, retain_count=3)
    remaining = list(tmp_paths.backup_dir.glob("archive_*.sqlite"))
    assert len(remaining) <= 3


def test_zip_import_export_roundtrip_and_comment_tree(tmp_paths, archive_and_fts):
    db, _fts = archive_and_fts
    # Seed parent + nested comments + snapshot
    db.upsert_batch(
        records=[
            {
                "platform": "xiaohongshu",
                "recordType": "image_note",
                "platformId": "xiaohongshu_note_abc",
                "title": "飞牛 NAS 搭建攻略",
                "content": "图文笔记正文",
                "contentFormat": "markdown",
                "captureTime": 1700000010000,
            },
            {
                "platform": "xiaohongshu",
                "recordType": "comment",
                "platformId": "xiaohongshu_comment_abc_c1",
                "parentId": "xiaohongshu_note_abc",
                "content": "一级评论",
                "contentFormat": "plain_text",
                "captureTime": 1700000011000,
            },
            {
                "platform": "xiaohongshu",
                "recordType": "comment",
                "platformId": "xiaohongshu_comment_abc_c2",
                "parentId": "xiaohongshu_comment_abc_c1",
                "content": "二级回复",
                "contentFormat": "plain_text",
                "captureTime": 1700000012000,
            },
        ],
        snapshots=[
            {
                "key": "capture:xhs-1",
                "platform": "xiaohongshu",
                "identityId": "xiaohongshu_note_abc",
                "captureTime": 1700000010000,
                "recordJson": json.dumps({"version": 1, "title": "旧版标题", "content": "第一版正文", "contentFormat": "markdown"}),
            }
        ],
    )

    # Verify nested tree
    def _check_tree(conn):
        root_row = dict(conn.execute("SELECT * FROM records WHERE platform_id = 'xiaohongshu_note_abc'").fetchone())
        return fetch_record_with_relations(conn, root_row)

    rel = db.read(_check_tree)
    assert len(rel["comment_tree"]) == 1
    assert rel["comment_tree"][0]["platform_id"] == "xiaohongshu_comment_abc_c1"
    assert len(rel["comment_tree"][0]["children"]) == 1
    assert rel["comment_tree"][0]["children"][0]["platform_id"] == "xiaohongshu_comment_abc_c2"

    # Export to Android BackupArchiveFormat v1 Zip and import into fresh DB
    zip_bytes = build_backup_zip_bytes(db)
    fresh_db = ArchiveDB(tmp_paths.root / "fresh_archive.sqlite")
    fresh_fts = SearchFtsDB(tmp_paths.root / "fresh_fts.sqlite")
    try:
        summary = import_backup_zip(zip_bytes, fresh_db, fresh_fts)
        assert summary["records_inserted"] == 3
        assert summary["snapshots_inserted"] == 1
        assert fresh_fts.search_text_exact("飞牛") != []
    finally:
        fresh_fts.close()
        fresh_db.close()
