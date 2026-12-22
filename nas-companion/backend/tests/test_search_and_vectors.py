from __future__ import annotations

import pytest

from app.config import AppSettings, EmbeddingSettings, VisionSettings
from app.search.hybrid_search import HybridSearchService, SearchRequestParams
from app.search.vector_store import VectorStoreManager
from app.workers.vector_worker import VectorWorker
from tests.conftest import DeterministicFakeEmbedder


@pytest.mark.asyncio
async def test_four_way_hybrid_search_and_shadow_index_model_switch(tmp_paths, archive_and_fts):
    db, fts = archive_and_fts
    vstore = VectorStoreManager(tmp_paths.vectors_dir)
    embedder = DeterministicFakeEmbedder(dim=16)

    # Insert records with text + image
    res = db.upsert_batch(
        records=[
            {
                "platform": "zhihu",
                "recordType": "answer",
                "platformId": "zh_1",
                "title": "PostgreSQL 索引调优指南",
                "content": "使用 B-Tree 与 GIN 索引可以大幅加速复杂查询，注意 WAL 写入性能。",
                "contentFormat": "markdown",
                "captureTime": 1700000100000,
                "extraMetadata": '{"images": ["https://pic.zhimg.com/cat_sunset.jpg"]}',
            },
            {
                "platform": "douban",
                "recordType": "review",
                "platformId": "db_2",
                "title": "极简数字图书馆设计",
                "content": "深色护眼主题与分屏阅读区大幅提升信息查阅效率。",
                "contentFormat": "plain_text",
                "captureTime": 1700000200000,
            },
        ],
        snapshots=[],
    )
    fts.upsert_records(res["touched_records"])

    # Add OCR text for record 1's image
    media_id = db.read(lambda conn: int(conn.execute("SELECT id FROM media_map LIMIT 1").fetchone()[0]))
    rec1_id = res["touched_records"][0]["id"]
    # Match the archive state committed by the OCR / vision workers.
    db.write(lambda c: c.execute(
        """UPDATE media_map SET status='DONE',sha256=?,ocr_status='DONE',vision_status='DONE',
           ocr_text=? WHERE id=?""", ("a" * 64, "图片水印文字：SQLite WAL 模式防锁死", media_id),
    ).rowcount)
    fts.upsert_ocr(media_id, [rec1_id], "https://pic.zhimg.com/cat_sunset.jpg", "图片水印文字：SQLite WAL 模式防锁死")

    # Build initial 16-dim text vectors & vision vectors
    settings_v1 = AppSettings(
        embedding=EmbeddingSettings(provider="ollama", model="model-16d", dimensions=16, chunk_size=500),
        vision=VisionSettings(provider="ollama", model="vision-16d", dimensions=16),
    )
    worker = VectorWorker(tmp_paths, db, fts, vstore, embedder)
    for rec in worker.pick_pending_records(limit=10):
        assert await worker.process_text_record(rec, settings_v1) is True

    # Add a visual vector for media_id
    vis_vec = await embedder.embed_image(b"fake-img", settings_v1.vision)
    assert vis_vec is not None
    vstore.add_vision_vectors(settings_v1.vision.fingerprint(16), 16, [media_id], [vis_vec])

    search_svc = HybridSearchService(db, fts, vstore, embedder)

    # 1. Text exact + semantic
    out_text = await search_svc.search(SearchRequestParams(query="索引调优"), settings_v1)
    assert out_text["used_vector_search"] is True
    assert len(out_text["results"]) >= 1
    assert out_text["results"][0]["record"]["platformId"] == "zh_1"
    assert "TEXT_EXACT" in out_text["results"][0]["sources"]

    # 2. OCR exact search
    out_ocr = await search_svc.search(SearchRequestParams(query="防锁死", sources=["OCR_EXACT"]), settings_v1)
    assert len(out_ocr["results"]) == 1
    assert "OCR_EXACT" in out_ocr["results"][0]["sources"]
    assert "WAL" in out_ocr["results"][0]["matchedOcrItems"][0]["snippet"]

    # 3. Visual search (text-to-image)
    out_vis = await search_svc.search(
        SearchRequestParams(query="image_cat_sunset", sources=["IMAGE_VISUAL"]),
        settings_v1,
    )
    assert len(out_vis["results"]) == 1
    assert "IMAGE_VISUAL" in out_vis["results"][0]["sources"]

    # 4. Switch to a completely different 32-dim model -> Shadow Index rebuild must NOT crash or corrupt old index!
    old_fp = vstore.active_info()["text"]["fingerprint"]
    settings_v2 = AppSettings(
        embedding=EmbeddingSettings(provider="openai_compatible", model="model-32d", dimensions=32, chunk_size=300),
    )
    rebuild_res = await worker.rebuild_text_shadow(settings_v2)
    assert rebuild_res["ok"] is True
    assert rebuild_res["dimensions"] == 32
    new_info = vstore.active_info()["text"]
    assert new_info["dimensions"] == 32
    assert new_info["fingerprint"] != old_fp
    assert new_info["count"] >= 2

    # 5. Search works immediately on new 32-dim space with platform filter
    out_filtered = await search_svc.search(
        SearchRequestParams(query="数字图书馆", platforms=["douban"]),
        settings_v2,
    )
    assert len(out_filtered["results"]) == 1
    assert out_filtered["results"][0]["record"]["platform"] == "douban"
