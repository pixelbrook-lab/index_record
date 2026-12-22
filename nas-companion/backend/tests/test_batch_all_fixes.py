from __future__ import annotations

import hashlib
import io
import json
import sqlite3
import time
import zipfile
from pathlib import Path
from unittest.mock import MagicMock

import pytest
from fastapi.testclient import TestClient
from PIL import Image
from starlette.requests import Request

from app.api.deps import get_client_ip
from app.config import AppSettings, DataPaths, SettingsManager
from app.db.archive_db import ArchiveDB
from app.db.fts_db import SearchFtsDB
from app.main import create_app
from app.search.hybrid_search import HybridSearchService, SearchRequestParams
from app.search.vector_store import VectorStoreManager
from app.security import (
    SecurityError,
    _validate_proxied_url_strict,
    sanitize_html,
    validate_model_endpoint_url,
    validate_outbound_url,
    validate_proxy_url,
)
from app.services.content_render import (
    extract_image_urls,
    upgrade_platform_image_url,
    url_match_candidates,
)
from app.services.exporter import write_markdown_bundle_zip
from app.services.importer import import_backup_zip
from app.services.relations import fetch_record_with_relations
from app.workers.media_worker import (
    MediaWorker,
    _resolve_bundled_s1_emoticon,
    inspect_and_make_thumbnail,
)
from app.workers.ocr_worker import OcrWorker
from app.workers.vector_worker import VectorWorker, _iter_embed_batches


def _make_png(w: int = 32, h: int = 24, color: tuple[int, int, int] = (40, 120, 200)) -> bytes:
    buf = io.BytesIO()
    Image.new("RGB", (w, h), color=color).save(buf, format="PNG")
    return buf.getvalue()


@pytest.mark.asyncio
async def test_p0_1_malformed_data_url_never_crashes_or_loops(tmp_path: Path):
    malformed = "http://data:image/png;base64," + ("A" * 10000)

    # 1. Content extraction & URL helpers reject/survive malformed ports cleanly
    assert extract_image_urls(f'<img src="{malformed}">', "html", "{}") == []
    assert upgrade_platform_image_url(malformed) == malformed
    assert url_match_candidates(malformed) == [malformed]

    # 2. All 4 security validators raise SecurityError (never raw ValueError)
    for fn in (
        lambda: validate_outbound_url(malformed),
        lambda: validate_model_endpoint_url(malformed),
        lambda: validate_proxy_url(malformed),
        lambda: _validate_proxied_url_strict(malformed),
    ):
        with pytest.raises(SecurityError):
            fn()

    # 3. MediaWorker marks legacy DB row with malformed URL as GONE without raising
    paths = DataPaths(tmp_path)
    paths.ensure_dirs()
    adb = ArchiveDB(paths.archive_db)
    try:
        now = int(time.time() * 1000)
        mid = adb.write(
            lambda conn: conn.execute(
                "INSERT INTO media_map (url, url_hash, status, created_at, updated_at) VALUES (?, ?, 'PENDING', ?, ?)",
                (malformed, hashlib.sha256(malformed.encode()).hexdigest(), now, now),
            ).lastrowid
        )
        worker = MediaWorker(paths, adb)
        res = await worker.fetch_and_archive_url(malformed, AppSettings(), media_id=int(mid))
        assert res["status"] == "GONE"
        row = adb.read(lambda conn: conn.execute("SELECT status FROM media_map WHERE id = ?", (mid,)).fetchone())
        assert row["status"] == "GONE"
    finally:
        adb.close()

    # 4. HTTP proxy & admin model test endpoints return 400/422 instead of 500
    app = create_app(data_dir=tmp_path / "api", start_workers=False)
    with TestClient(app) as client:
        client.post("/api/v1/auth/setup", json={"password": "StrongPassword#2026"})
        r_proxy = client.get("/api/v1/media/proxy", params={"url": "http://data:image/png;base64,abc"})
        assert r_proxy.status_code == 400
        r_test_bad_dim = client.post(
            "/api/v1/admin/models/test",
            json={"target": "embedding", "provider": "ollama", "dimensions": -5},
        )
        assert r_test_bad_dim.status_code == 422
        r_test_bad_url = client.post(
            "/api/v1/admin/models/test",
            json={"target": "embedding", "provider": "ollama", "base_url": "http://data:image/png;base64,abc"},
        )
        assert r_test_bad_url.status_code == 422


def test_p1_2_bidirectional_http_https_media_matching(tmp_path: Path):
    app = create_app(data_dir=tmp_path, start_workers=False)
    with TestClient(app) as client:
        client.post("/api/v1/auth/setup", json={"password": "StrongPassword#2026"})
        tok = client.post("/api/v1/auth/tokens", json={"name": "Phone"}).json()["token"]
        headers = {"Authorization": f"Bearer {tok}"}

        http_url = "http://i0.hdslb.com/bfs/archive/sample_bili.png"
        https_url = "https://i0.hdslb.com/bfs/archive/sample_bili.png"

        # Upload via http:// first (simulating legacy 5,302 Bilibili http:// DONE rows)
        up = client.post(
            "/api/v1/media/upload",
            params={"url": http_url},
            headers={**headers, "Content-Type": "image/png"},
            content=_make_png(),
        )
        assert up.status_code == 200

        # Querying /exists & /proxy with https:// must hit the http:// archived row
        ex = client.post("/api/v1/media/exists", json={"urls": [https_url]}, headers=headers).json()
        assert https_url in ex["existing"]
        assert ex["missing"] == []

        px = client.get("/api/v1/media/proxy", params={"url": https_url}, headers=headers)
        assert px.status_code == 200
        assert px.headers["content-type"].startswith("image/png")

        # Syncing a record containing https:// must reuse existing http:// row without creating duplicate media_map entry
        push = client.post(
            "/api/v1/sync/push",
            headers=headers,
            json={
                "records": [
                    {
                        "platform": "bilibili",
                        "recordType": "video",
                        "platformId": "bilibili_video_9001",
                        "title": "B站双向匹配测试",
                        "content": f"![]({https_url})",
                        "contentFormat": "markdown",
                    }
                ],
                "snapshots": [],
            },
        )
        assert push.status_code == 200
        count = app.state.container.archive_db.read(
            lambda conn: conn.execute("SELECT COUNT(*) FROM media_map").fetchone()[0]
        )
        assert count == 1


def test_p1_6_and_p1_9_capture_only_no_churn_orphan_stats_and_smiley_guard(tmp_path: Path):
    adb = ArchiveDB(tmp_path / "archive.sqlite")
    try:
        smiley = "https://bbs.saraba1st.com/2b/static/image/smiley/face2017/001.png"
        r1 = adb.upsert_batch(
            [
                {
                    "platform": "stage1st",
                    "recordType": "post",
                    "platformId": "stage1st_post_100",
                    "title": "测试帖",
                    "content": f"正文内容 ![]({smiley})",
                    "contentFormat": "markdown",
                    "captureTime": 1_700_000_000_000,
                }
            ],
            [],
            protocol_version=2,
        )
        assert len(r1["touched_records"]) == 1
        rid = r1["touched_records"][0]["id"]
        adb.write(lambda conn: conn.execute("UPDATE vector_status SET status = 'DONE' WHERE record_id = ?", (rid,)))

        # Re-sync with ONLY capture_time bumped -> must NOT reset vector_status or touch FTS/media
        r2 = adb.upsert_batch(
            [
                {
                    "platform": "stage1st",
                    "recordType": "post",
                    "platformId": "stage1st_post_100",
                    "title": "测试帖",
                    "content": f"正文内容 ![]({smiley})",
                    "contentFormat": "markdown",
                    "captureTime": 1_700_000_099_000,
                }
            ],
            [],
            protocol_version=2,
        )
        assert r2["touched_records"] == []
        v_st = adb.read(lambda conn: conn.execute("SELECT status FROM vector_status WHERE record_id = ?", (rid,)).fetchone()[0])
        assert v_st == "DONE"

        # Smiley remains SKIPPED even after content update re-links it
        adb.write(
            lambda conn: conn.execute(
                "UPDATE media_map SET status = 'DONE', sha256 = ? WHERE url = ?",
                ("b" * 64, smiley),
            )
        )
        adb.upsert_batch(
            [
                {
                    "platform": "stage1st",
                    "recordType": "post",
                    "platformId": "stage1st_post_100",
                    "title": "测试帖更新标题",
                    "content": f"正文内容 ![]({smiley})",
                    "contentFormat": "markdown",
                    "captureTime": 1_700_000_199_000,
                }
            ],
            [],
            protocol_version=2,
        )
        sm_row = adb.read(lambda conn: conn.execute("SELECT ocr_status, vision_status FROM media_map WHERE url = ?", (smiley,)).fetchone())
        assert sm_row["ocr_status"] == "SKIPPED"
        assert sm_row["vision_status"] == "SKIPPED"

        # Insert an unlinked orphan DONE row stuck at PENDING -> stats must NOT count it as pending
        now = int(time.time() * 1000)
        adb.write(
            lambda conn: conn.execute(
                "INSERT INTO media_map (url, url_hash, sha256, ext, status, ocr_status, vision_status, created_at, updated_at) VALUES (?, ?, ?, 'jpg', 'DONE', 'PENDING', 'PENDING', ?, ?)",
                ("https://imgsrc.baidu.com/orphan.jpg", "h_orphan", "c" * 64, now, now),
            )
        )
        stats_fast = adb.get_counts_and_stats(include_platform_breakdown=False)
        assert stats_fast["ocr"]["pending"] == 0
        assert stats_fast["vision"]["pending"] == 0
        assert stats_fast["by_platform"] == []
        assert stats_fast["last_sync"]["protocol_version"] == 2
    finally:
        adb.close()


def test_p1_13_corrupted_settings_never_overwritten_with_empty_defaults(tmp_path: Path):
    paths = DataPaths(tmp_path)
    mgr = SettingsManager(paths)
    s = mgr.get()
    s.auth.admin_password_hash = "argon2id$secret_hash"
    mgr.update(s)
    # Second update creates settings.json.bak holding valid settings
    s.embedding.model = "bge-m3-v2"
    mgr.update(s)

    # Corrupt settings.json -> must recover from .bak and preserve corrupt copy
    paths.settings_file.write_text("{corrupt json", encoding="utf-8")
    mgr2 = SettingsManager(paths)
    assert mgr2.get().auth.admin_password_hash == "argon2id$secret_hash"
    assert list(paths.config_dir.glob("settings.json.corrupt.*"))

    # Corrupt BOTH settings.json and .bak -> must raise instead of wiping password hash
    paths.settings_file.write_text("{broken", encoding="utf-8")
    (paths.config_dir / "settings.json.bak").write_text("{also broken", encoding="utf-8")
    with pytest.raises(RuntimeError, match="settings.json"):
        SettingsManager(paths)
    assert paths.settings_file.read_text(encoding="utf-8") == "{broken"


def test_p1_14_ollama_batch_budget_and_shadow_concurrent_update_preservation(tmp_path: Path):
    cfg = AppSettings().embedding
    cfg.provider = "ollama"
    texts = ["中" * 500 for _ in range(40)]
    cids = list(range(1, 41))
    batches = _iter_embed_batches(texts, cids, cfg)
    assert len(batches) >= 10
    for bt, bc in batches:
        assert len(bt) <= 16
        assert sum(len(x) for x in bt) <= 1600
        assert len(bt) == len(bc)

    # Over-length single block gets safely truncated for Ollama
    huge = _iter_embed_batches(["X" * 5000], [99], cfg)
    assert len(huge[0][0][0]) <= 1500


@pytest.mark.asyncio
async def test_p1_1_no_per_item_flush_and_shadow_preserves_concurrent_edit(tmp_path: Path):
    paths = DataPaths(tmp_path)
    paths.ensure_dirs()
    adb = ArchiveDB(paths.archive_db)
    fdb = SearchFtsDB(paths.fts_db)
    vs = VectorStoreManager(paths.vectors_dir)

    class _ConcurrentMutatingEmbedder:
        def __init__(self):
            self.calls = 0

        async def embed_texts(self, texts, cfg):
            self.calls += 1
            # Simulate concurrent sync modifying record #1 during shadow rebuild
            if self.calls == 2:
                adb.write(
                    lambda conn: conn.execute(
                        "UPDATE records SET title = '新建标题', updated_at = updated_at + 5000 WHERE id = 1"
                    )
                )
                adb.write(
                    lambda conn: conn.execute("UPDATE vector_status SET status = 'PENDING' WHERE record_id = 1")
                )
            return [[1.0, 0.0, 0.0, 0.0] for _ in texts]

        async def embed_image(self, image_bytes, cfg):
            return [0.0, 1.0, 0.0, 0.0]

    emb = _ConcurrentMutatingEmbedder()
    vw = VectorWorker(paths, adb, fdb, vs, emb)
    try:
        res = adb.upsert_batch(
            [
                {"platform": "zhihu", "platformId": "r1", "title": "旧标题", "content": "第一篇内容"},
                {"platform": "zhihu", "platformId": "r2", "title": "第二篇", "content": "第二篇内容"},
            ],
            [],
        )
        fdb.upsert_records(res["touched_records"])
        settings = AppSettings()
        settings.embedding.provider = "ollama"
        settings.embedding.model = "bge-m3"
        settings.vision.provider = "local_onnx"
        settings.vision.model = "siglip2"

        await vw.rebuild_text_shadow(settings)
        statuses = dict(
            adb.read(lambda conn: conn.execute("SELECT record_id, status FROM vector_status").fetchall())
        )
        # Record 1 was updated mid-rebuild -> MUST stay PENDING; Record 2 -> DONE
        assert statuses[1] == "PENDING"
        assert statuses[2] == "DONE"

        # Vision single-item add must pass flush=False (not trigger full index save immediately)
        orig_save = vs.add_vision_vectors
        seen_flush: list[bool] = []

        def spy_add_vision(fp, dim, keys, vecs, *, flush=True):
            seen_flush.append(flush)
            return orig_save(fp, dim, keys, vecs, flush=flush)

        vs.add_vision_vectors = spy_add_vision  # type: ignore[method-assign]
        png = _make_png()
        sha = hashlib.sha256(png).hexdigest()
        dest = paths.media_orig_dir / sha[:2] / sha[2:4] / f"{sha}.png"
        dest.parent.mkdir(parents=True, exist_ok=True)
        dest.write_bytes(png)
        def seed_media(conn):
            conn.execute(
                """INSERT INTO media_map(id,url,url_hash,sha256,ext,status,created_at,updated_at)
                   VALUES (77,'https://example.org/test.png','fixture',?,'png','DONE',1,1)""", (sha,),
            )
            conn.execute("INSERT INTO record_media(record_id,media_id) VALUES(1,77)")
        adb.write(seed_media)
        ok = await vw.process_vision_item({"id": 77, "sha256": sha, "ext": "png", "thumb_ready": 0}, settings)
        assert ok is True
        assert seen_flush == [False]
    finally:
        fdb.close()
        adb.close()


@pytest.mark.asyncio
async def test_p1_7_minority_platform_semantic_search_not_starved(tmp_path: Path):
    paths = DataPaths(tmp_path)
    paths.ensure_dirs()
    adb = ArchiveDB(paths.archive_db)
    fdb = SearchFtsDB(paths.fts_db)
    vs = VectorStoreManager(paths.vectors_dir)

    class _BiasEmbedder:
        async def embed_query(self, q, cfg):
            return [1.0, 0.0, 0.0, 0.0]

    svc = HybridSearchService(adb, fdb, vs, _BiasEmbedder())  # type: ignore[arg-type]
    try:
        recs = [
            {
                "platform": "bilibili",
                "recordType": "video",
                "platformId": f"bv_{i}",
                "title": f"主流内容 {i}",
                "content": f"主流视频正文 {i}",
            }
            for i in range(260)
        ]
        recs.append(
            {
                "platform": "weibo",
                "recordType": "post",
                "platformId": "wb_minority_1",
                "title": "小众微博内容",
                "content": "稀缺小平台记录",
            }
        )
        res = adb.upsert_batch(recs, [])
        fdb.upsert_records(res["touched_records"])

        # Make all 260 bilibili chunks score higher (cos=1.0) than the 1 weibo chunk (cos=0.6)
        # With default limit=40, old fixed top_k=160 completely dropped the weibo record!
        keys: list[int] = []
        vecs: list[list[float]] = []
        for r in res["touched_records"]:
            chunks = fdb.get_chunks_for_record(int(r["id"]))
            for c in chunks:
                keys.append(int(c["chunk_id"]))
                if r["platform"] == "bilibili":
                    vecs.append([1.0, 0.0, 0.0, 0.0])
                else:
                    vecs.append([0.6, 0.8, 0.0, 0.0])

        settings = AppSettings()
        settings.embedding.provider = "ollama"
        settings.embedding.model = "bge-m3"
        fp = settings.embedding.fingerprint(effective_dim=4)
        vs.add_text_vectors(fp, 4, keys, vecs, flush=True)

        out = await svc.search(
            SearchRequestParams(
                query="稀缺记录",
                sources=["TEXT_SEMANTIC"],
                platforms=["weibo"],
                limit=20,
            ),
            settings,
        )
        assert out["total"] == 1
        assert out["results"][0]["record"]["platformId"] == "wb_minority_1"
    finally:
        fdb.close()
        adb.close()


def test_p1_16_high_res_image_downsamples_and_backup_cleans_tmp(tmp_path: Path):
    # 500x400 = 200,000 px > max_pixels=100,000 -> proportionally downsampled instead of GONE
    big_png = _make_png(500, 400)
    ext, mime, w, h, stored_orig, thumb = inspect_and_make_thumbnail(
        big_png,
        max_pixels=100_000,
        hard_bomb_pixels=1_000_000,
    )
    assert w * h <= 100_000
    assert len(stored_orig) > 0 and len(thumb) > 0

    # Exceeding hard_bomb_pixels is still rejected
    with pytest.raises(SecurityError):
        inspect_and_make_thumbnail(big_png, max_pixels=50_000, hard_bomb_pixels=150_000)

    # Backup failure cleans up .tmp file
    adb = ArchiveDB(tmp_path / "archive.sqlite")
    bdir = tmp_path / "backups"
    try:
        orig_read = adb.read

        def boom(_fn):
            bdir.mkdir(parents=True, exist_ok=True)
            # Simulate failure mid-backup leaving tmp behind
            for p in bdir.glob("*.tmp"):
                pass
            raise sqlite3.OperationalError("simulated backup failure")

        adb.read = boom  # type: ignore[method-assign]
        with pytest.raises(sqlite3.OperationalError):
            adb.backup_online(bdir)
        assert list(bdir.glob("*.tmp")) == []
        adb.read = orig_read  # type: ignore[method-assign]
    finally:
        adb.close()


def test_p2_relations_security_proxy_ip_s1_legacy_exporter_importer_ocr_recycle(tmp_path: Path):
    # P2-1: Bilibili typed comment prefix match using index range scan
    adb = ArchiveDB(tmp_path / "rel.sqlite")
    try:
        adb.upsert_batch(
            [
                {"platform": "bilibili", "recordType": "video", "platformId": "bilibili_video_12345", "title": "视频", "content": "正片"},
                {"platform": "bilibili", "recordType": "comment", "platformId": "bilibili_comment_1_12345_999", "content": "视频热评"},
                {"platform": "bilibili", "recordType": "opus", "platformId": "bilibili_opus_67890", "title": "动态", "content": "图文动态"},
                {"platform": "bilibili", "recordType": "comment", "platformId": "bilibili_comment_11_67890_888", "content": "动态评论"},
            ],
            [],
        )
        v_rec = adb.read(lambda conn: dict(conn.execute("SELECT * FROM records WHERE platform_id='bilibili_video_12345'").fetchone()))
        ctx_v = adb.read(lambda conn: fetch_record_with_relations(conn, v_rec))
        assert any(c["platform_id"] == "bilibili_comment_1_12345_999" for c in ctx_v["comments_flat"])

        o_rec = adb.read(lambda conn: dict(conn.execute("SELECT * FROM records WHERE platform_id='bilibili_opus_67890'").fetchone()))
        ctx_o = adb.read(lambda conn: fetch_record_with_relations(conn, o_rec))
        assert any(c["platform_id"] == "bilibili_comment_11_67890_888" for c in ctx_o["comments_flat"])
    finally:
        adb.close()

    # P2-3: _sanitize_img_src blocks path traversal & malformed URLs
    bad_html = (
        '<img src="/api/v1/media/../../admin/health">'
        '<img src="/api/v1/media/%2e%2e/auth/me">'
        '<img src="http://data:image/png;base64,abc">'
        f'<img src="/api/v1/media/{"a" * 64}">'
    )
    cleaned = sanitize_html(bad_html)
    assert "admin/health" not in cleaned
    assert "auth/me" not in cleaned
    assert "data:image" not in cleaned
    assert f'/api/v1/media/{"a" * 64}' in cleaned

    # P2-3: get_client_ip prefers rightmost public XFF hop over client-forged X-Real-IP
    scope = {
        "type": "http",
        "method": "POST",
        "path": "/api/v1/auth/login",
        "headers": [
            (b"x-real-ip", b"9.9.9.9"),
            (b"x-forwarded-for", b"1.2.3.4, 8.8.4.4"),
        ],
        "client": ("127.0.0.1", 50000),
    }
    req = Request(scope)
    assert get_client_ip(req, trust_proxy=True) == "8.8.4.4"

    # P2-6: Legacy S1 face/<num>.gif resolves to bundled face2017/<num:03d>.png
    legacy_p = _resolve_bundled_s1_emoticon("https://bbs.saraba1st.com/2b/static/image/smiley/face/28.gif")
    assert legacy_p is not None and legacy_p.name == "028.png"

    # P2-4: Paginated Markdown export & importer vector_store cleanup
    adb2 = ArchiveDB(tmp_path / "exp.sqlite")
    fdb2 = SearchFtsDB(tmp_path / "exp_fts.sqlite")
    try:
        rows = [
            {
                "platform": "zhihu",
                "recordType": "answer",
                "platformId": f"zh_{i}",
                "title": f"标题 {i}",
                "content": f"正文 {i}",
                "captureTime": 1_700_000_000_000 + i,
            }
            for i in range(250)
        ]
        adb2.upsert_batch(rows, [])
        zbuf = io.BytesIO()
        write_markdown_bundle_zip(adb2, zbuf, limit=250)
        with zipfile.ZipFile(io.BytesIO(zbuf.getvalue()), "r") as zf:
            assert len(zf.namelist()) == 250

        # Importer removes stale chunks from vector_store when content shrinks
        adb2.upsert_batch(
            [{"platform": "zhihu", "recordType": "answer", "platformId": "shrink_1", "title": "T", "content": "长文本 " * 300, "captureTime": 1000}],
            [],
        )
        r_long = adb2.read(lambda conn: dict(conn.execute("SELECT * FROM records WHERE platform_id='shrink_1'").fetchone()))
        fdb2.upsert_records([r_long], chunk_size=200, chunk_overlap=20)
        fake_vs = MagicMock()
        imp_buf = io.BytesIO()
        with zipfile.ZipFile(imp_buf, "w") as zf:
            zf.writestr(
                "records.jsonl",
                json.dumps(
                    {"platform": "zhihu", "recordType": "answer", "platformId": "shrink_1", "title": "T", "content": "变短了", "captureTime": 2000}
                ),
            )
        import_backup_zip(imp_buf.getvalue(), adb2, fdb2, vector_store=fake_vs, chunk_size=200, chunk_overlap=20)
        assert fake_vs.remove_text_keys.called
        assert fake_vs.flush_all.called

        # P0-2: OcrWorker recycles engine periodically
        worker = OcrWorker(DataPaths(tmp_path / "ocr"), adb2, fdb2)
        worker._reset_every_n = 2
        worker._engine = lambda _inp: ([([[0, 0]], "hello", 0.99)], None)
        worker._engine_available = True
        worker._engine_checked = True
        img_file = tmp_path / "sample.png"
        img_file.write_bytes(_make_png())
        assert worker._run_sync(img_file) == "hello"
        assert worker._engine is not None
        assert worker._run_sync(img_file) == "hello"
        assert worker._engine is None
    finally:
        fdb2.close()
        adb2.close()
