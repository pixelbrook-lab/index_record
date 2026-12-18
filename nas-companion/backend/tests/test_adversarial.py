from __future__ import annotations

import concurrent.futures
import gzip
import json
import time

from fastapi.testclient import TestClient

from app.main import create_app
from tests.conftest import DeterministicFakeEmbedder


def _setup_app_and_clients(tmp_path):
    embedder = DeterministicFakeEmbedder(dim=16)
    app = create_app(data_dir=tmp_path / "adv_data", start_workers=False, embedder=embedder)
    return app, embedder


def _seed_records(client: TestClient, headers: dict[str, str]):
    now = int(time.time() * 1000)
    records = [
        {
            "id": 1,
            "platform": "zhihu",
            "recordType": "answer",
            "platformId": "adv_1",
            "title": "短标题测试：Python 异步引擎",
            "content": "短正文关于异步事件循环与连接池。",
            "authorId": "u_alice",
            "authorName": "Alice_100%",
            "sourceUrl": "https://www.zhihu.com/question/1",
            "publishTime": now - 500_000,
            "captureTime": now - 100_000,
            "extraMetadata": json.dumps({"images": ["https://example.com/1.jpg"]}),
            "contentFormat": "plain_text",
        },
        {
            "id": 2,
            "platform": "bilibili",
            "recordType": "dynamic",
            "platformId": "adv_2",
            "title": "超长深度拆解文章",
            "content": "深度解析显卡 Vulkan 推理优化方案。" * 80,
            "authorId": "u_bob",
            "authorName": "BobBuilder",
            "sourceUrl": "https://t.bilibili.com/2",
            "publishTime": now - 100_000,
            "captureTime": now - 500_000,
            "extraMetadata": json.dumps(
                {"images": ["https://example.com/a.jpg", "https://example.com/b.jpg", "https://example.com/c.jpg"]}
            ),
            "contentFormat": "plain_text",
        },
        {
            "id": 3,
            "platform": "xiaohongshu",
            "recordType": "note",
            "platformId": "adv_3",
            "title": "XSS<script>alert(1)</script>测试",
            "content": "<p>正文</p><script>alert(9)</script><img src=x onerror=alert(2)><a href=\"javascript:alert(3)\">恶意链接</a>",
            "authorId": "u_charlie",
            "authorName": "AliceOther",
            "sourceUrl": "javascript:alert(1)",
            "publishTime": now - 300_000,
            "captureTime": now - 300_000,
            "extraMetadata": "{}",
            "contentFormat": "html",
        },
    ]
    gz = gzip.compress(json.dumps({"protocolVersion": 1, "deviceName": "AdvPhone", "records": records, "snapshots": []}).encode("utf-8"))
    resp = client.post(
        "/api/v1/sync/push",
        content=gz,
        headers={**headers, "Content-Encoding": "gzip", "Content-Type": "application/json"},
    )
    assert resp.status_code == 200, resp.text
    assert resp.json()["recordsInserted"] == 3
    return now


def test_adversarial_fts5_injection_dos_and_sqli(tmp_path):
    app, _ = _setup_app_and_clients(tmp_path)
    with TestClient(app) as admin:
        admin.post("/api/v1/auth/setup", json={"password": "StrongPassword#2026"})
        tok = admin.post("/api/v1/auth/tokens", json={"name": "Mob"}).json()["token"]
        m_headers = {"Authorization": f"Bearer {tok}"}
        mobile = TestClient(app)
        _seed_records(mobile, m_headers)

        # Pathological FTS5 syntax, expression tree overflow, null bytes, zero-width chars, SQLi
        malicious_queries = [
            'AND OR NOT NEAR/5 "unclosed ((( ))) * ^ : - +',
            "中文长句重复攻击测试" * 2000,
            " ".join(f"tok{i}" for i in range(1500)),
            "\x00\x01\x02\u200b\ufeff!!!???***",
            "' OR 1=1 -- ; DROP TABLE records; --",
            'title_tokens:secret OR author_tokens:"*"',
            "🔥🔥🔥🔥🔥🔥",
        ]
        for q in malicious_queries:
            r = mobile.post("/api/v1/search", json={"query": q, "limit": 20}, headers=m_headers)
            assert r.status_code == 200, f"Query crashed: {q[:40]!r} -> {r.status_code} {r.text}"
            body = r.json()
            assert isinstance(body["results"], list)
            assert "latency_ms" in body
            assert "route_counts" in body
        # Pure punctuation / control chars should not fabricate random semantic matches
        junk_resp = mobile.post("/api/v1/search", json={"query": "\x00\u200b!!!???***", "limit": 10}, headers=m_headers).json()
        assert junk_resp["results"] == []
        assert junk_resp["used_vector_search"] is False

        # SQLi & invalid sort enum in /records & /gallery
        assert admin.get("/api/v1/records?sort=capture_desc;DROP TABLE records").status_code == 422
        assert admin.get("/api/v1/gallery?sort=invalid_sort").status_code == 422
        assert admin.post("/api/v1/search", json={"query": "异步", "sort": "drop_table"}).status_code == 422

        # LIKE wildcard escaping: author="100%" must match "Alice_100%", NOT "AliceOther"
        r_author = admin.get("/api/v1/records", params={"author": "100%"})
        assert r_author.status_code == 200
        assert [x["platformId"] for x in r_author.json()["items"]] == ["adv_1"]

        r_author_under = admin.get("/api/v1/records", params={"author": "Alice_"})
        assert r_author_under.status_code == 200
        assert [x["platformId"] for x in r_author_under.json()["items"]] == ["adv_1"]


def test_adversarial_sorting_filtering_and_xss_sanitization(tmp_path):
    app, _ = _setup_app_and_clients(tmp_path)
    with TestClient(app) as admin:
        admin.post("/api/v1/auth/setup", json={"password": "StrongPassword#2026"})
        tok = admin.post("/api/v1/auth/tokens", json={"name": "Mob"}).json()["token"]
        m_headers = {"Authorization": f"Bearer {tok}"}
        now = _seed_records(TestClient(app), m_headers)

        # Sorting modes on /api/v1/records
        by_cap_desc = [x["platformId"] for x in admin.get("/api/v1/records?sort=capture_desc").json()["items"]]
        by_cap_asc = [x["platformId"] for x in admin.get("/api/v1/records?sort=capture_asc").json()["items"]]
        by_pub_desc = [x["platformId"] for x in admin.get("/api/v1/records?sort=publish_desc").json()["items"]]
        by_img_desc = [x["platformId"] for x in admin.get("/api/v1/records?sort=images_desc").json()["items"]]
        by_len_desc = [x["platformId"] for x in admin.get("/api/v1/records?sort=length_desc").json()["items"]]

        assert by_cap_desc == ["adv_1", "adv_3", "adv_2"]
        assert by_cap_asc == ["adv_2", "adv_3", "adv_1"]
        assert by_pub_desc == ["adv_2", "adv_3", "adv_1"]
        assert by_img_desc[0] == "adv_2"
        assert by_len_desc[0] == "adv_2"

        # Reversed time window auto-normalizes instead of silently returning 0 rows
        rev_range = admin.get(
            "/api/v1/records",
            params={"start_millis": now, "end_millis": now - 600_000},
        ).json()
        assert rev_range["total"] == 3

        # include_total=false skips COUNT(*)
        fast_page = admin.get("/api/v1/records?include_total=false&offset=0&limit=2").json()
        assert fast_page["total"] == -1
        assert len(fast_page["items"]) == 2

        # Out-of-bounds offset cleanly returns empty list
        far_page = admin.get("/api/v1/records?offset=999999&limit=20").json()
        assert far_page["items"] == []

        # Search sorting & author filter
        s_res = admin.post(
            "/api/v1/search",
            json={"query": "正文", "author": "Alice", "sort": "capture_asc", "limit": 20},
        ).json()
        assert s_res["total"] >= 1
        assert all("alice" in hit["record"]["authorName"].lower() for hit in s_res["results"])

        # XSS & javascript: URL sanitized in detail payload
        adv3_id = next(x["id"] for x in admin.get("/api/v1/records").json()["items"] if x["platformId"] == "adv_3")
        detail = admin.get(f"/api/v1/records/{adv3_id}").json()
        assert detail["record"]["sourceUrl"] == ""
        safe_html = detail["record"]["safeHtml"].lower()
        assert "<script" not in safe_html
        assert "onerror" not in safe_html
        assert "javascript:" not in safe_html


def test_adversarial_sync_status_privacy_and_retry_cooldown(tmp_path):
    app, _ = _setup_app_and_clients(tmp_path)
    with TestClient(app) as admin:
        admin.post("/api/v1/auth/setup", json={"password": "SuperSecretAdmin#2026"})
        admin.put(
            "/api/v1/admin/settings",
            json={
                "embedding": {
                    "provider": "openai_compatible",
                    "base_url": "https://api.example.com/v1",
                    "api_key": "sk-top-secret-key-99999",
                    "model": "bge-m3",
                },
                "proxy": {"http_proxy": "http://user:superpass@127.0.0.1:7890"},
            },
        )
        tok = admin.post("/api/v1/auth/tokens", json={"name": "MyPhone"}).json()["token"]
        m_headers = {"Authorization": f"Bearer {tok}"}
        mobile = TestClient(app)
        _seed_records(mobile, m_headers)

        # Unauthenticated status rejected
        assert mobile.get("/api/v1/sync/status").status_code == 401
        assert mobile.post("/api/v1/sync/retry-failed", json={"queue": "all"}).status_code == 401

        # Bearer token gets sanitized status with ZERO secret leakage
        st_resp = mobile.get("/api/v1/sync/status", headers=m_headers)
        assert st_resp.status_code == 200
        raw_text = st_resp.text
        for forbidden in ("SuperSecretAdmin", "sk-top-secret", "superpass", "token_hash", "password_hash", "api_key"):
            assert forbidden not in raw_text, f"Leaked sensitive string: {forbidden}"
        st = st_resp.json()
        assert st["recordsCount"] == 3
        assert st["vector"]["model"] == "bge-m3"
        assert st["overallStatus"] in ("ok", "busy", "warn", "error")

        # Mark one media item FAILED directly, verify mobile retry works once then enforces 429 cooldown
        container = app.state.container
        container.archive_db.write(lambda conn: conn.execute("UPDATE media_map SET status = 'FAILED'"))

        r1 = mobile.post("/api/v1/sync/retry-failed", json={"queue": "media"}, headers=m_headers)
        assert r1.status_code == 200
        assert r1.json()["retried"]["media"] >= 1

        r2 = mobile.post("/api/v1/sync/retry-failed", json={"queue": "all"}, headers=m_headers)
        assert r2.status_code == 429

        # Bearer token still strictly blocked from admin mutations
        assert mobile.post("/api/v1/admin/queues/pause", json={"queue": "all"}, headers=m_headers).status_code == 403
        assert mobile.put("/api/v1/admin/settings", json={}, headers=m_headers).status_code == 403


def test_adversarial_concurrent_reads_writes_and_search(tmp_path):
    app, _ = _setup_app_and_clients(tmp_path)
    with TestClient(app) as admin:
        admin.post("/api/v1/auth/setup", json={"password": "StrongPassword#2026"})
        tok = admin.post("/api/v1/auth/tokens", json={"name": "StressPhone"}).json()["token"]
        m_headers = {"Authorization": f"Bearer {tok}"}
        _seed_records(TestClient(app), m_headers)

        errors: list[str] = []

        def worker_push(batch_idx: int):
            c = TestClient(app)
            recs = [
                {
                    "id": 100 + batch_idx * 10 + j,
                    "platform": "zhihu",
                    "recordType": "answer",
                    "platformId": f"stress_{batch_idx}_{j}",
                    "title": f"并发压测文章 {batch_idx}-{j}",
                    "content": f"并发写入与同步搜索稳定性测试批次 {batch_idx} 第 {j} 条。",
                    "authorName": f"Author{batch_idx}",
                    "publishTime": 1_700_000_000_000 + batch_idx * 1000 + j,
                    "captureTime": 1_700_000_000_000 + batch_idx * 1000 + j,
                }
                for j in range(5)
            ]
            r = c.post("/api/v1/sync/push", json={"records": recs, "snapshots": []}, headers=m_headers)
            if r.status_code != 200:
                errors.append(f"push {batch_idx}: {r.status_code} {r.text}")

        def worker_read(idx: int):
            c = TestClient(app)
            sorts = ("capture_desc", "capture_asc", "publish_desc", "images_desc", "length_desc")
            r1 = c.get(f"/api/v1/records?sort={sorts[idx % len(sorts)]}", headers=m_headers)
            r2 = c.post("/api/v1/search", json={"query": "并发压测", "sort": "capture_desc"}, headers=m_headers)
            r3 = c.get("/api/v1/sync/status", headers=m_headers)
            for label, resp in (("records", r1), ("search", r2), ("status", r3)):
                if resp.status_code != 200:
                    errors.append(f"{label} {idx}: {resp.status_code} {resp.text}")

        with concurrent.futures.ThreadPoolExecutor(max_workers=8) as pool:
            futs = [pool.submit(worker_push, i) for i in range(6)] + [pool.submit(worker_read, i) for i in range(12)]
            for f in futs:
                f.result()

        assert not errors, f"Concurrency errors detected: {errors}"
        final_status = admin.get("/api/v1/sync/status").json()
        assert final_status["recordsCount"] == 33


def test_adversarial_wal_self_heal_and_media_gone_recovery(tmp_path):
    app, _ = _setup_app_and_clients(tmp_path)
    with TestClient(app) as admin:
        admin.post("/api/v1/auth/setup", json={"password": "StrongPassword#2026"})
        tok = admin.post("/api/v1/auth/tokens", json={"name": "HealPhone"}).json()["token"]
        m_headers = {"Authorization": f"Bearer {tok}"}
        _seed_records(TestClient(app), m_headers)

        container = app.state.container
        # 1. Simulate stale WAL/SHM handle raising disk I/O error once; ArchiveDB.read must auto-heal
        attempts = {"n": 0}

        def flaky_read(conn):
            attempts["n"] += 1
            if attempts["n"] == 1:
                raise __import__("sqlite3").OperationalError("disk I/O error")
            return conn.execute("SELECT COUNT(*) FROM records").fetchone()[0]

        assert container.archive_db.read(flaky_read) == 3
        assert attempts["n"] == 2

        # 2. Seed three GONE rows: DNS hiccup (recoverable), HEIF decode gap (recoverable), real 404 (permanent)
        now = int(time.time() * 1000)

        def _seed_gone(conn):
            conn.execute(
                "INSERT INTO media_map (url, url_hash, status, last_error, created_at, updated_at) VALUES (?, ?, 'GONE', 'DNS 解析失败: pic1.zhimg.com', ?, ?)",
                ("https://pic1.zhimg.com/dns_retry.jpg", "h_dns", now, now),
            )
            conn.execute(
                "INSERT INTO media_map (url, url_hash, status, last_error, created_at, updated_at) VALUES (?, ?, 'GONE', '无效或损坏的图片文件: cannot identify image file', ?, ?)",
                ("https://sns-na-i4.xhscdn.com/heic_retry.heic", "h_heic", now, now),
            )
            conn.execute(
                "INSERT INTO media_map (url, url_hash, status, last_error, created_at, updated_at) VALUES (?, ?, 'GONE', 'HTTP 404 远端资源已失效', ?, ?)",
                ("https://pbs.twimg.com/real_404.jpg", "h_404", now, now),
            )

        container.archive_db.write(_seed_gone)
        retried = container.worker_manager.retry_failed("media")
        assert retried["media"] == 2

        rows = container.archive_db.read(
            lambda conn: dict(
                conn.execute(
                    "SELECT url_hash, status FROM media_map WHERE url_hash IN ('h_dns', 'h_heic', 'h_404')"
                ).fetchall()
            )
        )
        assert rows["h_dns"] == "PENDING"
        assert rows["h_heic"] == "PENDING"
        assert rows["h_404"] == "GONE"


def test_adversarial_xhs_expired_sign_no_breaker_and_vision_switch(tmp_path):
    from app.search.embedder import EmbeddingClient, SIGLIP2_INT8_MODEL
    from app.workers.media_worker import _is_expired_signed_xhs_url

    # 1. Expired signed XHS comment URL must be recognized, while fresh/unsigned URLs are not
    expired_u = "https://sns-note-i1.xhscdn.com/comment/abc?imageView2/2/w/360&sign=deadbeef&t=65000000"
    future_u = "https://sns-note-i1.xhscdn.com/comment/abc?imageView2/2/w/360&sign=deadbeef&t=7fffffff"
    plain_u = "https://sns-na-i4.xhscdn.com/notes_pre_post/abc.jpg"
    assert _is_expired_signed_xhs_url(expired_u, now_ts=1_790_000_000) is True
    assert _is_expired_signed_xhs_url(future_u, now_ts=1_790_000_000) is False
    assert _is_expired_signed_xhs_url(plain_u, now_ts=1_790_000_000) is False

    # 2. EmbeddingClient INT8 model pair & idle eviction behavior
    client_emb = EmbeddingClient()
    assert client_emb._resolve_local_vision_pair(SIGLIP2_INT8_MODEL) == (SIGLIP2_INT8_MODEL, SIGLIP2_INT8_MODEL)
    client_emb._onnx_vision_img_models["dummy"] = object()
    client_emb._model_last_used["vimg:dummy"] = time.monotonic() - 500.0
    assert client_emb.evict_idle_models(idle_seconds=180.0) == 1
    assert "dummy" not in client_emb._onnx_vision_img_models

    # 3. Switching vision model via admin settings requeues archived media for clean fingerprint rebuild
    app, _ = _setup_app_and_clients(tmp_path)
    with TestClient(app) as admin:
        admin.post("/api/v1/auth/setup", json={"password": "StrongPassword#2026"})
        now = int(time.time() * 1000)
        app.state.container.archive_db.write(
            lambda conn: conn.execute(
                "INSERT INTO media_map (url, url_hash, sha256, ext, status, vision_status, created_at, updated_at) VALUES (?, ?, ?, 'jpg', 'DONE', 'DONE', ?, ?)",
                ("https://example.com/ok.jpg", "h_ok", "a" * 64, now, now),
            )
        )
        r = admin.put(
            "/api/v1/admin/settings",
            json={"vision": {"provider": "local_onnx", "model": SIGLIP2_INT8_MODEL, "dimensions": 768}},
        )
        assert r.status_code == 200, r.text
        data = r.json()
        assert data["visionChanged"] is True
        assert data["visionRequeued"] == 1
        vis_st = app.state.container.archive_db.read(
            lambda conn: conn.execute("SELECT vision_status FROM media_map WHERE url_hash = 'h_ok'").fetchone()[0]
        )
        assert vis_st == "PENDING"


def test_adversarial_s1_bundled_emoticon_resolution(tmp_path):
    from app.workers.media_worker import _resolve_bundled_s1_emoticon

    # Valid bundled S1 smiley URL resolves to local file without network
    p = _resolve_bundled_s1_emoticon("https://bbs.saraba1st.com/2b/static/image/smiley/face2017/033.png")
    assert p is not None and p.is_file()
    # Path traversal attempt must be rejected
    assert _resolve_bundled_s1_emoticon("https://bbs.saraba1st.com/2b/static/image/smiley/../../main.py") is None
    # Non-S1 domain must not match
    assert _resolve_bundled_s1_emoticon("https://evil.example.com/2b/static/image/smiley/face2017/033.png") is None



