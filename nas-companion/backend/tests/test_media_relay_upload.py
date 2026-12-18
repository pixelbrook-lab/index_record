from __future__ import annotations

import hashlib
import io
import time

from fastapi.testclient import TestClient
from PIL import Image

from app.main import create_app
from tests.conftest import DeterministicFakeEmbedder


def _make_png_bytes(color: tuple[int, int, int] = (40, 140, 220), size: tuple[int, int] = (64, 48)) -> bytes:
    buf = io.BytesIO()
    img = Image.new("RGB", size, color=color)
    img.save(buf, format="PNG")
    return buf.getvalue()


def _create_bearer_headers(client: TestClient) -> dict[str, str]:
    r = client.post("/api/v1/auth/setup", json={"password": "AdminPassword#2026"})
    assert r.status_code == 200
    tok = client.post("/api/v1/auth/tokens", json={"name": "mobile-relay"}).json()["token"]
    return {"Authorization": f"Bearer {tok}"}


def test_media_relay_exists_upload_revive_and_adversarial_guards(tmp_path):
    embedder = DeterministicFakeEmbedder(dim=16)
    app = create_app(data_dir=tmp_path / "relay_data", start_workers=False, embedder=embedder)

    with TestClient(app) as client:
        # 1. Unauthenticated requests rejected
        assert client.post("/api/v1/media/exists", json={"urls": ["https://img.stage1st.com/a.png"]}).status_code == 401
        assert client.post("/api/v1/media/upload?url=https://img.stage1st.com/a.png", content=b"123").status_code == 401

        headers = _create_bearer_headers(client)

        # Capabilities advertise mediaUploadEnabled
        cap = client.get("/api/v1/capabilities", headers=headers).json()
        assert cap["mediaUploadEnabled"] is True

        # 2. Seed a GONE/403 S1 media_map entry (simulating NAS direct fetch 403)
        s1_url = "https://img.stage1st.com/forum/202612/03/ai_climb.png"
        container = app.state.container
        now = int(time.time() * 1000)
        container.archive_db.write(
            lambda conn: conn.execute(
                """
                INSERT INTO media_map (url, url_hash, status, ocr_status, vision_status, last_error, created_at, updated_at)
                VALUES (?, ?, 'GONE', 'SKIPPED', 'SKIPPED', 'HTTP 403', ?, ?)
                """,
                (s1_url, hashlib.sha256(s1_url.encode()).hexdigest(), now, now),
            )
        )

        # 3. Batch exists: GONE item must be reported as missing; bundled S1 emoticon counts as existing
        s1_smiley = "https://bbs.saraba1st.com/2b/static/image/smiley/face2017/001.png"
        new_url = "https://ci.xiaohongshu.com/relay_pre_record.png"
        ex = client.post(
            "/api/v1/media/exists",
            headers=headers,
            json={"urls": [s1_url, new_url, s1_smiley]},
        )
        assert ex.status_code == 200
        ex_body = ex.json()
        assert s1_url in ex_body["missing"]
        assert new_url in ex_body["missing"]
        assert s1_smiley in ex_body["existing"]

        # 4. Upload raw PNG for the GONE S1 URL -> revives to DONE and re-enqueues OCR & vision
        png_bytes = _make_png_bytes()
        up = client.post(
            "/api/v1/media/upload",
            params={"url": s1_url},
            headers={**headers, "Content-Type": "image/png"},
            content=png_bytes,
        )
        assert up.status_code == 200, up.text
        up_body = up.json()
        assert up_body["ok"] is True
        assert up_body["status"] == "DONE"
        assert up_body["revived"] is True
        assert up_body["width"] == 64
        assert up_body["height"] == 48
        sha = up_body["sha256"]

        row = container.archive_db.read(
            lambda conn: conn.execute(
                "SELECT status, ocr_status, vision_status, sha256, thumb_ready, last_error FROM media_map WHERE url = ?",
                (s1_url,),
            ).fetchone()
        )
        assert row["status"] == "DONE"
        assert row["ocr_status"] == "PENDING"
        assert row["vision_status"] == "PENDING"
        assert row["sha256"] == sha
        assert int(row["thumb_ready"]) == 1
        assert row["last_error"] == ""

        # Now exists reports it as existing (including http:// variant!)
        ex2 = client.post(
            "/api/v1/media/exists",
            headers=headers,
            json={"urls": [s1_url, "http://img.stage1st.com/forum/202612/03/ai_climb.png"]},
        ).json()
        assert s1_url in ex2["existing"]
        assert "http://img.stage1st.com/forum/202612/03/ai_climb.png" in ex2["existing"]
        assert ex2["missing"] == []

        # Proxy immediately serves the archived original & WebP thumb without hitting remote
        p_orig = client.get("/api/v1/media/proxy", params={"url": s1_url}, headers=headers)
        assert p_orig.status_code == 200
        assert p_orig.headers["content-type"].startswith("image/png")
        p_thumb = client.get("/api/v1/media/proxy", params={"url": s1_url, "thumb": 1}, headers=headers)
        assert p_thumb.status_code == 200
        assert p_thumb.headers["content-type"].startswith("image/webp")

        # 5. Pre-record upload (URL not yet in media_map) stays OCR/vision SKIPPED until a real record links it
        up_new = client.post(
            "/api/v1/media/upload",
            params={"url": new_url},
            headers=headers,
            content=png_bytes,
        )
        assert up_new.status_code == 200
        assert up_new.json()["revived"] is False
        assert up_new.json()["sha256"] == sha  # content-addressed dedup!
        pre_row = container.archive_db.read(
            lambda conn: conn.execute(
                "SELECT status, ocr_status, vision_status FROM media_map WHERE url = ?",
                (new_url,),
            ).fetchone()
        )
        assert pre_row["status"] == "DONE"
        assert pre_row["ocr_status"] == "SKIPPED"
        assert pre_row["vision_status"] == "SKIPPED"

        # Once a record referencing new_url arrives via sync/push, its OCR & vision queues activate automatically
        push_res = client.post(
            "/api/v1/sync/push",
            headers=headers,
            json={
                "records": [
                    {
                        "platform": "xiaohongshu",
                        "recordType": "note",
                        "platformId": "xhs_pre_upload_1",
                        "title": "预上传图片激活测试",
                        "content": f"测试正文\n\n![]({new_url})",
                        "contentFormat": "markdown",
                        "captureTime": now + 1000,
                    }
                ],
                "snapshots": [],
            },
        )
        assert push_res.status_code == 200
        linked_row = container.archive_db.read(
            lambda conn: conn.execute(
                "SELECT status, ocr_status, vision_status FROM media_map WHERE url = ?",
                (new_url,),
            ).fetchone()
        )
        assert linked_row["status"] == "DONE"
        assert linked_row["ocr_status"] == "PENDING"
        assert linked_row["vision_status"] == "PENDING"

        # 6. Adversarial checks: spoofed non-image bytes, illegal URL scheme, oversized payload, >100 urls
        bad_img = client.post(
            "/api/v1/media/upload",
            params={"url": "https://example.com/fake.jpg"},
            headers=headers,
            content=b"<html>not an image</html>",
        )
        assert bad_img.status_code == 400

        bad_scheme = client.post(
            "/api/v1/media/upload",
            params={"url": "file:///etc/passwd"},
            headers=headers,
            content=png_bytes,
        )
        assert bad_scheme.status_code == 400

        # Lower max_image_bytes temporarily to verify 413 streaming cap
        cur = container.settings_manager.get().model_copy(deep=True)
        cur.workers.max_image_bytes = 1024 * 1024
        container.settings_manager.update(cur)
        huge = client.post(
            "/api/v1/media/upload",
            params={"url": "https://example.com/huge.png"},
            headers=headers,
            content=b"\x00" * (1024 * 1024 + 16),
        )
        assert huge.status_code == 413

        too_many = client.post(
            "/api/v1/media/exists",
            headers=headers,
            json={"urls": [f"https://example.com/{i}.png" for i in range(101)]},
        )
        assert too_many.status_code == 422
