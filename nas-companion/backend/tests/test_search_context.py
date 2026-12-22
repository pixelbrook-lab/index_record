import asyncio
import json
import sqlite3
from contextlib import closing

from fastapi.testclient import TestClient

from app.db.fts_db import FtsFilter, SearchFtsDB
from app.main import create_app
from app.workers.vector_worker import VectorWorker
from tests.conftest import DeterministicFakeEmbedder

API = "/api/v1/"
Q = "zhihu_question_10"
A = "zhihu_answer_1"
B = "zhihu_answer_2"
C = "zhihu_comment_21"
D = "zhihu_comment_22"
word = "归档命中"
timestamp = 1700000000000


def record(key, parent="", *, author="Alpha", user="U1", title="", content=word, stamp=timestamp, image=None):
    platform, record_type = key.split("_")[:2]
    return {
        "platform": platform,
        "platformId": key,
        "recordType": record_type,
        "parentId": parent,
        "title": title,
        "authorName": author,
        "authorId": user,
        "captureTime": stamp,
        "content": content,
        "extraMetadata": json.dumps({"images": [image]}) if image else "{}",
    }


def push(c, records):
    response = c.post(API + "sync/push", json={"records": records})
    assert response.status_code == 200, response.text
    assert response.json()["recordsRejected"] == []


def search(c, **kw):
    data = {"query": word, "includeThreadContext": True, "sources": ["TEXT_EXACT"], **kw}
    response = c.post(API + "search", json=data)
    assert response.status_code == 200, response.text
    return response.json()


def auth(c):
    c.post(API + "auth/setup", json={"password": "Example#OnlyForTests8"}).raise_for_status()


def test_flat_and_grouped_results_share_stable_scope(tmp_path):
    app = create_app(data_dir=tmp_path / "data", start_workers=False)
    with TestClient(app) as c:
        auth(c)
        push(
            c,
            [
                record(A, Q, title="样例问题"),
                record(B, Q, title="样例问题"),
                record(C, B),
                record(D, C),
                record("stage1st_post_10", title="同编号，不同平台"),
                record("stage1st_comment_10_45", "stage1st_post_10"),
            ],
        )
        data = search(c)
        assert data["total"] == 6 and not data["contextPending"]
        hits = {r["record"]["platformId"]: r for r in data["results"]}
        assert all("thread" not in r for r in hits.values())
        assert hits[D]["context"] == {
            "platform": "zhihu",
            "platformId": D,
            "threadId": B,
            "topicId": Q,
            "branchId": B,
            "parentId": C,
            "partial": True,
            "threadTitle": "样例问题",
            "topicTitle": "样例问题",
        }
        assert hits["stage1st_comment_10_45"]["context"]["topicId"] == "stage1st_post_10"
        assert search(c, groupThreads=True)["total"] == 3
        by_topic = search(c, groupTopics=True)
        assert by_topic["total"] == 2
        group = next(r["thread"] for r in by_topic["results"] if r["thread"]["topicId"] == Q)
        assert not group["rooted"]
        assert {m["platformId"] for m in group["matches"]} == {A, B, C, D}
        assert next(m for m in group["matches"] if m["platformId"] == D)["threadId"] == B
        # Owner arrives after its members; identity and leaf do not change.
        push(c, [record(Q, title="正式标题", content="问题原文")])
        data = search(c, types=["zhihu:comment"])
        assert data["total"] == 2
        for item in data["results"]:
            assert item["context"]["topicTitle"] == "正式标题" and not item["context"]["partial"]
        picked = c.get(
            API + "library/topic", params={"platform": "zhihu", "platformId": D, "view": "all", "locate": D, "size": 1}
        )
        assert picked.json()["items"][0]["platformId"] == D
        assert search(c, onlyPrimary=True, platforms=["zhihu"])["total"] == 2
        assert all("context" not in x for x in search(c, includeThreadContext=False)["results"])
        data = search(c, sources=["TEXT_SEMANTIC", "IMAGE_VISUAL"])
        assert data["total"] == 0 and data["archiveId"] == by_topic["archiveId"]


def test_facets_and_filtered_sources_use_archive_authors_before_limit(tmp_path):
    app = create_app(data_dir=tmp_path / "data", start_workers=False)
    with TestClient(app) as c:
        auth(c)
        t = c.post(API + "auth/tokens", json={"name": "Android test"}).json()["token"]
        c.cookies.clear()
        c.headers.update({"Authorization": "Bearer " + t})
        assert c.get(API + "search/facets").json()["types"] == []
        # A rare author below the old 3x overfetch cutoff must still be found.
        push(
            c,
            [record(f"zhihu_answer_{i}", Q, stamp=timestamp + i) for i in range(5, 210)]
            + [
                record(A, Q, author="Rare_100%", user="UID-77", image="https://pic1.zhimg.com/a.jpg"),
                record("nga_post_1", author="RareX100a", user="UID-770"),
            ],
        )
        data = c.get(API + "search/facets").json()
        assert data["types"] == ["nga:post", "zhihu:answer"]
        assert data["platforms"] == ["nga", "zhihu"]
        assert data["recordsCount"] == 207
        for q in ("rare_", "100%", "uid-77"):
            hits = search(c, author=q, limit=1)["results"]
            assert [x["record"]["platformId"] for x in hits] == [A]
        assert search(c, author="uid-7")["total"] == 0
        assert search(c, onlyWithImages=True)["total"] == 1
        assert search(c, types=["zhihu:post"])["total"] == 0
        assert search(c, types=["answer"], platforms=["nga"])["total"] == 0
        assert search(c, author="rare", onlyPrimary=True, types=["nga:post"])["total"] == 1
        assert search(c, author="UID-77", startMillis=timestamp + 1)["total"] == 0
        push(c, [record(A, Q, author="Changed", user="UID-83", stamp=timestamp + 2000)])
        assert search(c, author="UID-77")["total"] == 0
        assert search(c, author="uid-83")["total"] == 1


def test_upgrade_author_id_on_old_search_index_and_rebuild(archive_and_fts, tmp_path):
    db, fts = archive_and_fts
    rows = db.upsert_batch([record(A, Q)], [])["touched_records"]
    old = tmp_path / "legacy-index.sqlite"
    with closing(SearchFtsDB(old)) as legacy:
        legacy.upsert_records(rows)
    with closing(sqlite3.connect(old)) as legacy, legacy:
        legacy.execute("ALTER TABLE records_meta DROP COLUMN author_id")
    with closing(SearchFtsDB(old)) as migrated:
        assert migrated.repair_filter_metadata(db.db_path) == 1
        assert migrated.repair_filter_metadata(db.db_path) == 0
        assert migrated.search_text_exact(word, flt=FtsFilter(author="u1")) == [rows[0]["id"]]
    fts.rebuild_from_archive(db)
    assert fts.search_text_exact(word, flt=FtsFilter(author="U1")) == [rows[0]["id"]]


def test_segmented_search_respects_scope_ocr_and_vector_filters(tmp_path):
    fake = DeterministicFakeEmbedder(dim=16)
    app = create_app(data_dir=tmp_path / "data", start_workers=False, embedder=fake)
    with TestClient(app) as c:
        auth(c)
        container = app.state.container
        settings = container.settings_manager.patch(
            {
                "embedding": {"provider": "ollama", "model": "example", "dimensions": 16},
                "vision": {"provider": "ollama", "model": "example", "dimensions": 16},
            }
        )
        image = "https://pic1.zhimg.com/forest.jpg"
        term = "image_cat_sunset"
        push(
            c,
            [
                record(A, Q),
                record(C, A, author="Cloud", user="ImageAuthor", image=image, content=term),
                record("nga_post_1", content=term, image=image),
            ],
        )
        db = container.archive_db
        db.write(lambda sql: sql.execute(
            """UPDATE media_map SET status='DONE',sha256=?,vision_status='DONE',ocr_status='DONE',ocr_text=?""",
            ("a" * 64, term),
        ).rowcount)
        media = db.read(lambda sql: sql.execute("SELECT id FROM media_map").fetchone()[0])
        ids = db.read(lambda sql: [r[0] for r in sql.execute("SELECT record_id FROM record_media")])
        container.fts_db.upsert_ocr(media, ids, image, term)
        worker = VectorWorker(container.paths, db, container.fts_db, container.vector_store, fake)
        for candidate in worker.pick_pending_records(limit=5):
            assert asyncio.run(worker.process_text_record(candidate, settings))
        container.vector_store.add_vision_vectors(
            settings.vision.fingerprint(16), 16, [media], [asyncio.run(fake.embed_image(b"example", settings.vision))]
        )
        for routes in (["TEXT_EXACT", "OCR_EXACT"], ["TEXT_SEMANTIC", "IMAGE_VISUAL"]):
            data = search(
                c, query=term, author="imageauthor", types=["zhihu:comment"], onlyWithImages=True, sources=routes
            )
            assert data["total"] == 1
            hit = data["results"][0]
            assert set(hit["sources"]) == set(routes)
            assert hit["context"]["threadId"] == A and hit["context"]["topicId"] == Q
            assert search(c, query=term, author="cloud", onlyPrimary=True, sources=routes)["total"] == 0
            assert search(c, query=term, author="cloud", types=["nga:post"], sources=routes)["total"] == 0
