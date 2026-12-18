from __future__ import annotations

import gzip
import json

from fastapi.testclient import TestClient

from app.main import create_app
from tests.conftest import DeterministicFakeEmbedder


def test_full_end_to_end_api_flow_and_security_headers(tmp_path):
    embedder = DeterministicFakeEmbedder(dim=16)
    app = create_app(data_dir=tmp_path / "e2e_data", start_workers=False, embedder=embedder)

    with TestClient(app) as client:
        # 1. Healthz + Security Headers
        hz = client.get("/healthz")
        assert hz.status_code == 200
        assert "default-src 'self'" in hz.headers["content-security-policy"]
        assert hz.headers["x-frame-options"] == "DENY"
        assert hz.headers["x-content-type-options"] == "nosniff"
        assert hz.headers["referrer-policy"] == "no-referrer"

        # 2. Unauthenticated access rejected
        assert client.get("/api/v1/records").status_code == 401
        assert client.get("/api/v1/capabilities").status_code == 401

        # 3. Initial setup & login cookie
        st = client.get("/api/v1/auth/status").json()
        assert st["initialized"] is False
        setup_resp = client.post("/api/v1/auth/setup", json={"password": "AdminPassword#2026"})
        assert setup_resp.status_code == 200
        assert "irnas_session" in setup_resp.cookies

        # Second setup must fail 409
        assert client.post("/api/v1/auth/setup", json={"password": "AnotherPassword#2026"}).status_code == 409

        # 4. Fetch Metadata CSRF block on cross-site browser POST
        csrf_resp = client.post(
            "/api/v1/admin/backup/now",
            headers={"Sec-Fetch-Site": "cross-site"},
        )
        assert csrf_resp.status_code == 403

        # 5. Create Bearer Token for mobile sync (plaintext shown once)
        tok_resp = client.post("/api/v1/auth/tokens", json={"name": "Xiaomi-15"})
        assert tok_resp.status_code == 200
        bearer_token = tok_resp.json()["token"]
        token_id = tok_resp.json()["id"]
        assert bearer_token.startswith("irnas_")

        # Least privilege: Bearer token CANNOT touch admin settings!
        mobile_headers = {"Authorization": f"Bearer {bearer_token}"}
        mobile_client = TestClient(app)
        assert mobile_client.get("/api/v1/admin/settings", headers=mobile_headers).status_code == 403

        # 6. Mobile capability negotiation
        cap = mobile_client.get("/api/v1/capabilities", headers=mobile_headers)
        assert cap.status_code == 200
        assert cap.json()["protocolVersion"] == 1

        # 7. Mobile gzipped push batch + XSS payload + two-phase ACK
        push_payload = {
            "protocolVersion": 1,
            "deviceName": "Xiaomi-15",
            "records": [
                {
                    "version": 1,
                    "id": 99,
                    "platform": "zhihu",
                    "recordType": "answer",
                    "platformId": "zhihu_answer_7788",
                    "title": "NAS 离线检索架构实践",
                    "content": "<p>正文段落</p><script>alert('xss')</script><img src=\"https://pic.zhimg.com/demo.jpg\" onerror=\"alert(1)\">",
                    "authorName": "架构师小王",
                    "publishTime": 1700001000000,
                    "captureTime": 1700002000000,
                    "extraMetadata": "{}",
                    "contentFormat": "html",
                }
            ],
            "snapshots": [
                {
                    "version": 1,
                    "key": "capture:zh-1",
                    "platform": "zhihu",
                    "identityId": "zhihu_answer_7788",
                    "captureTime": 1700001500000,
                    "legacy": False,
                    "recordJson": json.dumps(
                        {"version": 1, "title": "旧标题", "content": "旧版正文内容", "contentFormat": "plain_text"}
                    ),
                },
                {
                    "version": 1,
                    "key": "capture:zh-2",
                    "platform": "zhihu",
                    "identityId": "zhihu_answer_7788",
                    "captureTime": 1700002000000,
                    "legacy": False,
                    "recordJson": json.dumps(
                        {"version": 1, "title": "NAS 离线检索架构实践", "content": "新版正文内容", "contentFormat": "plain_text"}
                    ),
                },
            ],
        }
        gz_body = gzip.compress(json.dumps(push_payload).encode("utf-8"))
        push_resp = mobile_client.post(
            "/api/v1/sync/push",
            content=gz_body,
            headers={**mobile_headers, "Content-Encoding": "gzip", "Content-Type": "application/json"},
        )
        assert push_resp.status_code == 200
        pj = push_resp.json()
        assert pj["recordsInserted"] == 1
        assert pj["snapshotsInserted"] == 2
        assert pj["ackedRecordKeys"] == ["zhihu:zhihu_answer_7788"]

        # 8. Mobile pre-prune sample verify
        ver_resp = mobile_client.post(
            "/api/v1/sync/verify",
            json={"identities": [{"platform": "zhihu", "platformId": "zhihu_answer_7788"}]},
            headers=mobile_headers,
        )
        assert ver_resp.status_code == 200
        assert ver_resp.json()["allPresent"] is True

        # 9. Mobile hybrid search
        sr = mobile_client.post("/api/v1/search", json={"query": "离线检索"}, headers=mobile_headers)
        assert sr.status_code == 200
        assert len(sr.json()["results"]) == 1
        rec_id = sr.json()["results"][0]["record"]["id"]

        # 10. Mobile cold-data detail fallback by identity
        fb = mobile_client.get(
            "/api/v1/records/by-identity",
            params={"platform": "zhihu", "platform_id": "zhihu_answer_7788"},
            headers=mobile_headers,
        )
        assert fb.status_code == 200
        assert fb.json()["record"]["title"] == "NAS 离线检索架构实践"

        # 11. Web detail view verifies XSS stripped + image rewritten to same-origin proxy + snapshot diff works
        detail = client.get(f"/api/v1/records/{rec_id}")
        assert detail.status_code == 200
        dj = detail.json()
        assert "<script" not in dj["record"]["safeHtml"].lower()
        assert "onerror" not in dj["record"]["safeHtml"].lower()
        assert "/api/v1/media/proxy?url=" in dj["record"]["safeHtml"]
        assert len(dj["snapshots"]) == 2

        diff_resp = client.get(
            f"/api/v1/records/{rec_id}/diff",
            params={"from_snapshot": dj["snapshots"][1]["id"], "to_snapshot": dj["snapshots"][0]["id"]},
        )
        assert diff_resp.status_code == 200
        assert diff_resp.json()["diff"]["changed"] is True

        # 12. Bookmark & custom tags
        assert client.post(f"/api/v1/records/{rec_id}/bookmark", json={"starred": True}).status_code == 200
        assert client.put(f"/api/v1/records/{rec_id}/tags", json={"tags": ["架构", "NAS"]}).status_code == 200
        assert client.get("/api/v1/tags").json()["tags"][0]["count"] == 1

        # 13. Admin model test + settings update + health monitoring + manual backup
        mt = client.post(
            "/api/v1/admin/models/test",
            json={"target": "embedding", "provider": "ollama", "base_url": "http://127.0.0.1:11434", "model": "bge-m3"},
        )
        assert mt.status_code == 200
        assert mt.json()["ok"] is True
        assert mt.json()["dimensions"] == 16

        health = client.get("/api/v1/admin/health")
        assert health.status_code == 200
        assert len(health.json()["checks"]) == 6

        bk = client.post("/api/v1/admin/backup/now")
        assert bk.status_code == 200
        assert bk.json()["ok"] is True

        # 14. Revoke Bearer Token -> mobile immediately gets 401
        assert client.delete(f"/api/v1/auth/tokens/{token_id}").status_code == 200
        assert mobile_client.get("/api/v1/capabilities", headers=mobile_headers).status_code == 401

        # 15. Logout clears session & emits Clear-Site-Data
        lo = client.post("/api/v1/auth/logout")
        assert lo.status_code == 200
        assert "cookies" in lo.headers.get("clear-site-data", "")
        assert client.get("/api/v1/records").status_code == 401


def test_api_edge_cases_ssrf_proxy_rate_limit_zip_and_settings_secret_preservation(tmp_path):
    import io
    import zipfile

    app = create_app(data_dir=tmp_path / "edge_data", start_workers=False, embedder=DeterministicFakeEmbedder(dim=8))
    with TestClient(app) as client:
        assert client.post("/api/v1/auth/setup", json={"password": "StrongEdgePass#1"}).status_code == 200

        # 1. Media proxy rejects SSRF loopback/LAN URLs
        ssrf_proxy = client.get("/api/v1/media/proxy", params={"url": "http://127.0.0.1:5666/admin.png"})
        assert ssrf_proxy.status_code == 403

        # 2. Zip upload rejects path traversal archive
        bad_zip_buf = io.BytesIO()
        with zipfile.ZipFile(bad_zip_buf, "w") as zf:
            zf.writestr("../../evil.txt", "pwned")
        bad_upload = client.post(
            "/api/v1/import/zip",
            files={"file": ("evil.zip", bad_zip_buf.getvalue(), "application/zip")},
        )
        assert bad_upload.status_code == 400

        # 3. Settings update preserves existing api_key when omitted/null, masks it on GET
        r_save = client.put(
            "/api/v1/admin/settings",
            json={"embedding": {"provider": "openai_compatible", "base_url": "https://api.example.com", "api_key": "sk-secret-xyz", "model": "text-emb"}},
        )
        assert r_save.status_code == 200
        assert r_save.json()["settings"]["embedding"]["api_key_configured"] is True
        assert "api_key" not in r_save.json()["settings"]["embedding"]

        r_save2 = client.put(
            "/api/v1/admin/settings",
            json={"embedding": {"chunk_size": 600, "api_key": None}},
        )
        assert r_save2.status_code == 200
        assert app.state.container.settings_manager.get().embedding.api_key == "sk-secret-xyz"
        assert app.state.container.settings_manager.get().embedding.chunk_size == 600

        # 4. Queue controls & gallery
        assert client.post("/api/v1/admin/queues/pause", json={"queue": "media"}).json()["paused"]["media"] is True
        assert client.post("/api/v1/admin/queues/resume", json={"queue": "media"}).json()["paused"]["media"] is False
        assert client.post("/api/v1/admin/queues/retry-failed", json={"queue": "all"}).status_code == 200
        assert client.get("/api/v1/gallery").status_code == 200

        # 5. Brute-force lockout after 5 wrong passwords
        assert client.post("/api/v1/auth/logout").status_code == 200
        for _ in range(4):
            assert client.post("/api/v1/auth/login", json={"password": "WrongPassword!"}).status_code == 401
        fifth = client.post("/api/v1/auth/login", json={"password": "WrongPassword!"})
        assert fifth.status_code == 429
        assert int(fifth.headers.get("retry-after", "0")) >= 10

        # 6. Built static SPA bundle (or clean not_built JSON fallback before frontend build) served on same port
        from pathlib import Path

        root_page = client.get("/")
        assert root_page.status_code == 200
        static_index = Path(__file__).resolve().parent.parent / "app" / "static" / "index.html"
        assert "script-src 'self'" in root_page.headers["content-security-policy"]
        if static_index.is_file():
            assert "theme-init.js" in root_page.text
            theme_js = client.get("/theme-init.js")
            assert theme_js.status_code == 200
            assert "color-scheme" in theme_js.text
        else:
            assert root_page.json().get("frontend") == "not_built"


