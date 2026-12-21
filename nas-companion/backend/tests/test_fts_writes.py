"""Exercise populated FTS5 indexes, including non-aligned rowids from prior releases."""

import sqlite3
from concurrent.futures import ThreadPoolExecutor
from contextlib import closing
from threading import Event

import pytest

from app.db.fts_db import SearchFtsDB


def sample(rid: int, text: str) -> dict:
    return dict(id=rid, platform="stage1st", record_type="comment", plain_text=text, capture_time=rid)


def test_old_index_reopen_and_ocr_fanout(tmp_path):
    path = tmp_path / "old.sqlite"
    with closing(SearchFtsDB(path)) as db:
        db.upsert_records([sample(99, "oldword"), sample(1, "neighbour")], fresh=True)
        db.upsert_ocr(55, [99, 1], "image", "sharedscan", fresh=True)
        db.upsert_ocr(1, [1], "photo", "otherscan", fresh=True)
    with closing(sqlite3.connect(path)) as old, old:
        assert old.execute("SELECT rowid FROM records_fts WHERE record_id=99").fetchone()[0] != 99
        old.execute("INSERT INTO records_fts(record_id, body_tokens) VALUES(99, 'obsolete')")
        assert old.execute("SELECT count(*) FROM sqlite_master WHERE name='fts_links'").fetchone()[0] == 0
    with closing(SearchFtsDB(path)) as db:
        db.upsert_records([sample(99, "replacement"), sample(99, "finalword")])
        assert db.search_text_exact("oldword") == db.search_text_exact("obsolete") == []
        assert db.search_text_exact("replacement") == []
        assert db.search_text_exact("neighbour") == [1]
        assert db.search_text_exact("finalword") == [99]
        assert {r["record_id"] for r in db.search_ocr_exact("sharedscan")} == {1, 99}
        db.upsert_ocr(55, [99], "image", "latestscan")
        assert db.search_ocr_exact("sharedscan") == []
        assert [r["record_id"] for r in db.search_ocr_exact("latestscan")] == [99]
        db.upsert_ocr(55, [], "image", "")
        assert db.search_ocr_exact("latestscan") == []
        assert [r["record_id"] for r in db.search_ocr_exact("otherscan")] == [1]


def test_index_rollback_restores_replaced_rows_and_lookup(tmp_path):
    with closing(SearchFtsDB(tmp_path / "rollback.sqlite")) as db:
        db.upsert_records([sample(50, "original"), sample(60, "keepme")])
        db.upsert_ocr(8, [50, 60], "image", "originalscan")
        with pytest.raises(KeyError):
            db.upsert_records([sample(50, "partial"), {}])
        with pytest.raises(ValueError):
            db.upsert_ocr(8, [50, "invalid"], "new", "partialscan")
        assert not db._conn.in_transaction
        assert db.search_text_exact("original") == [50]
        assert db.get_chunks_for_record(50)[0]["full_text"] == "original"
        assert len(db.search_ocr_exact("originalscan")) == 2
        assert not db.search_ocr_exact("partialscan")
        db.upsert_records([sample(50, "finished")])
        db.upsert_ocr(8, [60], "image", "finalscan")
        assert db.search_text_exact("keepme") == [60]
        assert db.search_text_exact("finished") == [50]
        assert not db.search_text_exact("original")
        assert not db.search_ocr_exact("originalscan")


def test_other_writer_reused_rowid_does_not_delete_unrelated_document(tmp_path):
    path = tmp_path / "shared.sqlite"
    with closing(SearchFtsDB(path)) as db, closing(SearchFtsDB(path)) as other:
        db.upsert_records([sample(90, "older")])
        db.upsert_ocr(90, [90], "image", "olderocr")
        with other._conn:
            other._conn.execute("DELETE FROM records_fts")
            other._conn.execute("DELETE FROM ocr_fts")
        other.upsert_records([sample(84, "newer"), sample(90, "middle")])
        other.upsert_ocr(84, [84], "image", "reusedocr")
        other.upsert_ocr(90, [84], "image", "middleocr")
        db.upsert_records([sample(90, "final")])
        db.upsert_ocr(90, [90], "image", "finalocr")
        assert not other.search_text_exact("middle")
        assert other.search_text_exact("newer") == [84]
        assert other.search_text_exact("final") == [90]
        assert not other.search_ocr_exact("middleocr")
        assert [r["record_id"] for r in other.search_ocr_exact("finalocr")] == [90]
        assert [r["record_id"] for r in other.search_ocr_exact("reusedocr")] == [84]


@pytest.mark.parametrize("ocr", [False, True], ids=["sync", "ocr"])
def test_write_after_rebuild_final_read_keeps_its_hits(archive_and_fts, ocr):
    archive, db = archive_and_fts
    page_read, resume = Event(), Event()
    url = "https://image.example.org/sample.png"

    def push():
        inserted = archive.upsert_batch([dict(
            platform="stage1st", platformId="stage1st_post_14", recordType="post",
            content="lateaddition", captureTime=1700000000000,
            extraMetadata='{"images":["' + url + '"]}',
        )], [])
        db.upsert_records(inserted["touched_records"])
        return inserted["touched_records"][0]["id"]

    class InterleavedArchive:
        def read(self, fn):
            def traced(conn):
                queries = []
                conn.set_trace_callback(queries.append)
                try:
                    return fn(conn), " ".join(queries).lower()
                finally:
                    conn.set_trace_callback(None)

            result, sql = archive.read(traced)
            if not result and ("from media_map" if ocr else "from records") in sql:
                page_read.set()
                assert resume.wait(10)
            return result

    if ocr:
        rid = push()
    with ThreadPoolExecutor(max_workers=1) as pool:
        rebuild = pool.submit(db.rebuild_from_archive, InterleavedArchive())
        try:
            assert page_read.wait(10)
            if ocr:
                mid = archive.read(lambda c: c.execute("SELECT id FROM media_map").fetchone()[0])
                archive.write(lambda c: c.execute(
                    "UPDATE media_map SET ocr_status='DONE', ocr_text='lateimage' WHERE id=?", (mid,)
                ).rowcount)
                db.upsert_ocr(mid, [rid], url, "lateimage")
                assert len(db.search_ocr_exact("lateimage")) == 1
            else:
                rid = push()
            assert db.search_text_exact("lateaddition") == [rid]
        finally:
            resume.set()
        rebuild.result(timeout=10)
    assert db.search_text_exact("lateaddition") == [rid]
    assert db.get_chunks_for_record(rid)
    if ocr:
        assert [hit["record_id"] for hit in db.search_ocr_exact("lateimage")] == [rid]


def test_rebuild_prunes_old_ids_even_when_fts_reuses_its_rowids(archive_and_fts):
    archive, db = archive_and_fts
    db.upsert_records([sample(47, "orphan")])
    db.upsert_ocr(24, [47], "image", "oldocr")
    assert db.rebuild_from_archive(archive) == {"records_indexed": 0, "ocr_indexed": 0}
    assert db._conn.execute("SELECT count(*) FROM temp.fts_links").fetchone()[0] == 0
    db.upsert_records([sample(48, "survives"), sample(47, "updated")])
    db.upsert_ocr(25, [48], "image", "survivingocr")
    db.upsert_ocr(24, [47], "image", "updatedocr")
    assert db.search_text_exact("survives") == [48]
    assert [r["record_id"] for r in db.search_ocr_exact("survivingocr")] == [48]


def test_warm_write_does_not_scan_every_fts_row(tmp_path):
    # Count SQLite VM operations instead of timing the machine running the tests.
    with closing(SearchFtsDB(tmp_path / "bounded.sqlite")) as db:
        db.upsert_records([sample(i, "constant") for i in range(1, 4001)], fresh=True)
        db.upsert_ocr(27, list(range(1, 4001)), "image", "sampleocr", fresh=True)
        steps = 0

        def count():
            nonlocal steps
            steps += 1000
            return 0

        db._conn.set_progress_handler(count, 1000)
        try:
            db.upsert_records([sample(2000, "updated")])
            db.upsert_ocr(28, [2000], "image", "changedocr")
        finally:
            db._conn.set_progress_handler(None, 0)
        assert steps < 15000
        assert db.search_text_exact("updated") == [2000]
