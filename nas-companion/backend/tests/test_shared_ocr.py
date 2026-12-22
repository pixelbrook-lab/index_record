"""Regression tests for records that reuse previously recognized images."""

import asyncio
import io
import json
import zipfile

import pytest
from fastapi.testclient import TestClient

from app.main import create_app
from app.security import safe_media_path
from app.services.importer import import_backup_zip
from app.workers.ocr_worker import OcrWorker


IMAGE = "https://pic.zhimg.com/diagram.jpg"
WORD = "recognitionfixture"


def record(number, url=IMAGE, timestamp=1700000000000):
    return dict(
        platform="zhihu", platformId=f"zhihu_answer_{number}", recordType="answer",
        content=f'<p>Independent answer {number}</p><img src="{url}">',
        contentFormat="html", captureTime=timestamp,
    )


def recognize(archive, fts):
    mid, rid = archive.read(lambda c: tuple(c.execute(
        "SELECT media_id,record_id FROM record_media ORDER BY record_id LIMIT 1"
    ).fetchone()))
    archive.write(lambda c: c.execute(
        "UPDATE media_map SET status='DONE',ocr_status='DONE',ocr_text=? WHERE id=?", (WORD, mid)
    ).rowcount)
    fts.upsert_ocr(mid, [rid], IMAGE, WORD)
    return mid, rid


def hits(fts):
    return sorted(row["record_id"] for row in fts.search_ocr_exact(WORD))


@pytest.mark.parametrize("route", ["sync", "zip"])
def test_adding_and_removing_a_reference_updates_ocr_without_new_recognition(tmp_path, route):
    app = create_app(data_dir=tmp_path / "data", start_workers=False)
    with TestClient(app) as client:
        assert client.post("/api/v1/auth/setup", json={"password": "Unit-test-only-2026!"}).status_code == 200
        archive = app.state.container.archive_db
        fts = app.state.container.fts_db

        def send(item):
            if route == "sync":
                result = client.post("/api/v1/sync/push", json={"records": [item]})
                assert result.json()["ackedRecordKeys"] == ["zhihu:" + item["platformId"]]
            else:
                buf = io.BytesIO()
                with zipfile.ZipFile(buf, "w") as z:
                    z.writestr("records.jsonl", json.dumps(item) + "\n")
                assert not import_backup_zip(buf.getvalue(), archive, fts)["records_rejected"]

        send(record(1))
        mid, rid = recognize(archive, fts)
        send(record(2))
        other = archive.read(lambda c: c.execute("SELECT max(id) FROM records").fetchone()[0])
        assert hits(fts) == [rid, other]
        send(record(2))
        assert len(fts.search_ocr_exact(WORD)[0]["matched_images"]) == 1
        send(record(2, "https://pic.zhimg.com/another-diagram.jpg", 1700000009000))
        assert hits(fts) == [rid]
        assert archive.read(lambda c: c.execute(
            "SELECT ocr_status FROM media_map WHERE id=?", (mid,)
        ).fetchone()[0]) == "DONE"


def test_reopen_reconciles_missing_and_obsolete_image_owners(tmp_path):
    path = tmp_path / "data"
    app = create_app(data_dir=path, start_workers=False)
    with TestClient(app):
        archive, fts = app.state.container.archive_db, app.state.container.fts_db
        batch = archive.upsert_batch([record(1), record(2), record(3, "https://pic.zhimg.com/other.jpg")], [])
        fts.upsert_records(batch["touched_records"])
        ids = [row["id"] for row in batch["touched_records"]]
        mid, _ = recognize(archive, fts)
        fts.upsert_ocr(mid, [ids[0], ids[2]], IMAGE, WORD)
        assert hits(fts) == [ids[0], ids[2]]
    reopened = create_app(data_dir=path, start_workers=False)
    with TestClient(reopened):
        archive, fts = reopened.state.container.archive_db, reopened.state.container.fts_db
        assert hits(fts) == ids[:2]
        assert fts.repair_ocr_links(archive) == 0
        assert hits(fts) == ids[:2]


def test_recognize_once_then_rebuild_with_latest_owners(archive_and_fts, tmp_paths):
    archive, fts = archive_and_fts
    first = archive.upsert_batch([record(1)], [])
    fts.upsert_records(first["touched_records"])
    mid = first["new_media_ids"][0]
    digest = "a" * 64
    fixture = safe_media_path(tmp_paths.media_orig_dir, digest, "jpg")
    fixture.parent.mkdir(parents=True, exist_ok=True)
    fixture.write_bytes(b"fixture for injected OCR")
    archive.write(lambda c: c.execute(
        "UPDATE media_map SET status='DONE',sha256=?,ext='jpg' WHERE id=?", (digest, mid)
    ).rowcount)
    worker = OcrWorker(tmp_paths, archive, fts, ocr_runner=lambda _: WORD)
    assert asyncio.run(worker.process_media_item(dict(id=mid, sha256=digest, ext="jpg", url=IMAGE)))
    assert len(hits(fts)) == 1
    second = archive.upsert_batch([record(2)], [])
    assert second["ocr_refresh_ids"] == [mid]
    assert archive.upsert_batch([record(2)], [])["ocr_refresh_ids"] == []
    assert fts.rebuild_from_archive(archive)["ocr_indexed"] == 1
    assert len(hits(fts)) == 2
    fts.refresh_ocr_links(archive, [mid])
    assert len(hits(fts)) == 2
    assert fts.repair_ocr_links(archive) == 0
