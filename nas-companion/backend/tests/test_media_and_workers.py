from __future__ import annotations

import io

import httpx
import pytest
from PIL import Image

from app.config import AppSettings
from app.workers.media_worker import (
    MediaWorker,
    build_platform_headers,
    upgrade_platform_image_url,
)
from app.workers.ocr_worker import OcrWorker


def _make_png_bytes(width: int = 80, height: int = 60, color=(40, 120, 200)) -> bytes:
    img = Image.new("RGB", (width, height), color)
    buf = io.BytesIO()
    img.save(buf, format="PNG")
    return buf.getvalue()


def test_platform_headers_and_https_upgrade():
    assert upgrade_platform_image_url("http://i0.hdslb.com/bfs/archive/a.jpg") == "https://i0.hdslb.com/bfs/archive/a.jpg"
    assert upgrade_platform_image_url("http://sns-webpic-qc.xhscdn.com/a.webp").startswith("https://")
    assert upgrade_platform_image_url("http://p1.music.126.net/a.jpg").startswith("https://")
    assert upgrade_platform_image_url("http://img.saraba1st.com/a.jpg").startswith("https://")

    zh_headers = build_platform_headers("https://picx.zhimg.com/v2-abc.jpg")
    assert zh_headers["Referer"] == "https://www.zhihu.com/"
    db_headers = build_platform_headers("https://img1.doubanio.com/view/photo/l/1.jpg")
    assert "frodo.douban.com" in db_headers["Referer"]
    wb_headers = build_platform_headers("https://wx1.sinaimg.cn/large/abc.jpg")
    assert wb_headers["Referer"] == "https://weibo.com/"


@pytest.mark.asyncio
async def test_media_worker_archive_dedup_circuit_breaker_and_ocr(tmp_paths, archive_and_fts):
    db, fts = archive_and_fts
    png = _make_png_bytes(120, 90)
    seen_headers: list[dict[str, str]] = []

    def handler(request: httpx.Request) -> httpx.Response:
        seen_headers.append(dict(request.headers))
        if "404" in str(request.url):
            return httpx.Response(404)
        if "403" in str(request.url):
            return httpx.Response(403)
        if "corrupt" in str(request.url):
            return httpx.Response(200, content=b"not-an-image-at-all")
        return httpx.Response(200, content=png, headers={"Content-Type": "image/png"})

    alerts: list[tuple[str, str, str]] = []
    worker = MediaWorker(
        tmp_paths,
        db,
        on_alert=lambda lvl, comp, msg: alerts.append((lvl, comp, msg)),
        resolver=lambda _h, _p: ["1.1.1.1"],
        http_transport=httpx.MockTransport(handler),
    )
    settings = AppSettings()

    # Seed record with image
    res = db.upsert_batch(
        [
            {
                "platform": "zhihu",
                "recordType": "answer",
                "platformId": "zh_img_1",
                "title": "带图回答",
                "content": "![pic](https://pic1.zhimg.com/ok.png)",
                "contentFormat": "markdown",
            }
        ],
        [],
    )
    fts.upsert_records(res["touched_records"])
    pending = worker.pick_pending_batch(10)
    assert len(pending) == 1

    # 1. Successful fetch + WebP thumb + anti-hotlink Referer verification
    r_ok = await worker.fetch_and_archive_url(pending[0]["url"], settings, media_id=pending[0]["id"])
    assert r_ok["status"] == "DONE"
    assert r_ok["orig_path"].is_file()
    assert r_ok["thumb_path"].is_file()
    assert any(h.get("referer") == "https://www.zhihu.com/" for h in seen_headers)

    # 2. OCR worker picks archived image & writes FTS OCR table
    ocr_worker = OcrWorker(tmp_paths, db, fts, ocr_runner=lambda _path: "截图里包含关键指标 99.9%")
    ocr_batch = ocr_worker.pick_pending_batch(10)
    assert len(ocr_batch) == 1
    assert await ocr_worker.process_media_item(ocr_batch[0]) is True
    assert len(fts.search_ocr_exact("关键指标")) == 1

    # 3. 404 immediately becomes GONE (no infinite retry loop!)
    r_404 = await worker.fetch_and_archive_url("https://pic1.zhimg.com/404.png", settings)
    assert r_404["status"] == "GONE"

    # 4. Corrupt image rejected safely
    r_bad = await worker.fetch_and_archive_url("https://pic1.zhimg.com/corrupt.png", settings)
    assert r_bad["status"] == "GONE"

    # 5. 5 consecutive 403s trip per-host circuit breaker for 30 minutes
    for _ in range(5):
        r_403 = await worker.fetch_and_archive_url("https://blocked.example.com/403.png", settings)
        assert r_403["status"] == "FAILED"
    r_open = await worker.fetch_and_archive_url("https://blocked.example.com/403.png", settings)
    assert r_open["status"] == "CIRCUIT_OPEN"
    assert len(worker.breaker.active_breakers()) == 1
