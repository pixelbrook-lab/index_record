"""Isolated HTTP contracts for Android's paired lookup, without using an actual archive."""

from __future__ import annotations

import asyncio
import base64
import hashlib
import io
import threading
from unittest.mock import AsyncMock

import pytest
from app.config import EmbeddingSettings, VisionSettings
from app.main import create_app
from app.search.embedder import EmbeddingClient
from app.security import safe_media_path
from app.services.archive_lookup import lookup_url
from fastapi.testclient import TestClient
from PIL import Image

P = "/api/v1/search/"
WHEN = 1797600000000


@pytest.fixture()
def paired(tmp_path, monkeypatch):
    monkeypatch.delenv("INDEX_RECORD_BACKUP_DIR", raising=False)
    app = create_app(data_dir=tmp_path / "data", start_workers=False)
    with TestClient(app) as cli:
        cli.post(
            "/api/v1/auth/setup", json={"password": "Example#OnlyForTests8"}
        ).raise_for_status()
        token = cli.post("/api/v1/auth/tokens", json={"name": "mobile"}).json()["token"]
        cli.cookies.clear()
        assert (
            cli.post(P + "url", json={"url": "https://example.org/post"}).status_code
            == 401
        )
        cli.headers["Authorization"] = f"Bearer {token}"
        cli.headers["X-Archive-Id"] = str(
            app.state.container.archive_db.identity()["archiveId"]
        )
        yield cli, app.state.container


def record(key, content="长期留存", platform="zhihu", **kw):
    return dict(
        platform=platform,
        platformId=key,
        title=key,
        content=content,
        recordType="answer",
        captureTime=WHEN,
        **kw,
    )


def push(cli, records, snapshots=None):
    result = cli.post(
        "/api/v1/sync/push", json={"records": records, "snapshots": snapshots or []}
    )
    result.raise_for_status()
    assert (
        not result.json()["recordsRejected"] and not result.json()["snapshotsRejected"]
    )


def test_urls_only_in_archive(paired):
    cli, services = paired
    push(
        cli,
        [
            record(
                "zhihu_answer_102",
                sourceUrl="https://api.zhihu.com/v4/answers/102?token=secret",
            ),
            record("stage1st_post_456", platform="stage1st"),
            record("stage1st_comment_456_789", platform="stage1st"),
            record(
                "zhihu_answer_103", "参考 https://github.com/org/demo?utm_source=share"
            ),
            record("zhihu_answer_104", "类似 https://github.com/org/demo-more"),
            record(
                "zhihu_answer_105", sourceUrl="https://example.org/view?tid=25&key=abc"
            ),
            record("zhihu_answer_106", sourceUrl="https://example.org/view?tid=26"),
            record("zhihu_answer_107", "参考 https://github.com/ORG/Demo/issues/23"),
            record("twitter_comment_85", platform="twitter"),
            record(
                "bilibili_video_55",
                platform="bilibili",
                sourceUrl="https://www.bilibili.com/video/BV1234567890",
            ),
        ],
    )

    def ids(link):
        r = cli.post(P + "url", json={"url": link})
        assert r.status_code == 200 and r.headers["cache-control"].endswith("no-store")
        assert r.json()["archiveId"] == cli.headers["x-archive-id"]
        assert "secret" not in r.text
        return [s["platformId"] for s in r.json()["items"]]

    assert ids("https://www.zhihu.com/question/45/answer/102?utm_source=share") == [
        "zhihu_answer_102"
    ]
    assert ids("https://bbs.saraba1st.com/2b/thread-456-9-1.html") == [
        "stage1st_post_456"
    ]
    assert ids("https://bbs.saraba1st.com/2b/forum.php?ptid=456&pid=789") == [
        "stage1st_comment_456_789"
    ]
    assert set(ids("https://github.com/org/demo")) == {
        "zhihu_answer_103",
        "zhihu_answer_107",
    }
    assert ids("https://github.com/ORG/Demo/issues/23") == ["zhihu_answer_107"]
    assert ids("https://x.com/name/status/85/photo/1") == ["twitter_comment_85"]
    assert ids("https://m.bilibili.com/video/BV1234567890?p=3") == ["bilibili_video_55"]
    assert ids("https://www.bilibili.com/video/av55") == ["bilibili_video_55"]
    assert ids("https://example.org/view?tid=26#top") == ["zhihu_answer_106"]
    assert ids("https://www.zhihu.com.example.org/question/1/answer/102") == []
    assert ids("https://username:password@example.org/view?tid=26") == []
    found = services.archive_db.read(
        lambda c: lookup_url(c, "https://www.zhihu.com/answer/102")
    )
    assert found[0]["platformId"] == "zhihu_answer_102"


def test_history_reads_selected_version_and_not_latest(paired):
    cli, _ = paired
    old = "旧版咖啡" + "木" * 25_000
    snapshots = [
        {
            "key": f"snapshot-{i}",
            "platform": "zhihu",
            "identityId": "zhihu_answer_5",
            "captureTime": WHEN + i,
            "recordJson": {"title": "前一篇", "content": text},
        }
        for i, text in enumerate((old, old, "修改为茶"))
    ]
    push(cli, [record("zhihu_answer_5", "今天是茶")], snapshots)
    result = cli.post(P + "history", json={"query": "咖啡"}).json()
    (row,) = result["items"]
    assert row["count"] == 2 and not result["more"]
    request = {key: row[key] for key in ("id", "digest", "platform", "platformId")}
    part = cli.post(P + "history/read", json=request).json()
    assert part["nextOffset"] == 24_000
    tail = cli.post(
        P + "history/read", json={**request, "offset": part["nextOffset"]}
    ).json()
    assert part["body"] + tail["body"] == old and tail["nextOffset"] is None
    assert (
        cli.post(P + "history/read", json={**request, "digest": "0" * 64}).status_code
        == 404
    )
    assert (
        cli.post(
            P + "history/read", json={**request, "platformId": "other"}
        ).status_code
        == 404
    )


def test_mobile_uses_only_local_picture_processing(paired, monkeypatch):
    cli, services = paired
    raw = io.BytesIO()
    Image.new("RGB", (200, 125), "white").save(raw, "PNG")
    data = raw.getvalue()
    sha = hashlib.sha256(data).hexdigest()
    push(
        cli,
        [
            record(
                "zhihu_answer_300",
                '<img src="https://pic.zhimg.com/item.jpg">',
                contentFormat="html",
            )
        ],
    )
    services.archive_db.write(
        lambda c: c.execute("UPDATE media_map SET status='DONE',sha256=?", (sha,))
    )
    cfg = services.settings_manager.get().model_copy(deep=True)
    cfg.vision = VisionSettings(provider="openai_compatible", model="private")
    monkeypatch.setattr(services.settings_manager, "get", lambda: cfg)
    monkeypatch.setattr(
        services.vector_store, "active_info", lambda: {"vision": {"count": 2}}
    )
    remote = AsyncMock()
    monkeypatch.setattr(services.embedder, "embed_image", remote)
    preview = io.BytesIO()
    Image.new("RGB", (100, 65), "white").save(preview, "JPEG")
    response = cli.post(
        P + "pictures", content=preview.getvalue(), headers={"X-Original-Sha256": sha}
    )
    assert response.status_code == 200, response.text
    match = response.json()["items"][0]
    assert (
        match["kind"] == "exact"
        and match["sources"][0]["platformId"] == "zhihu_answer_300"
    )
    assert "preview" not in match
    tile = safe_media_path(services.paths.media_thumb_dir, sha, "webp")
    tile.parent.mkdir(parents=True, exist_ok=True)
    Image.new("RGB", (200, 180), "white").save(tile, "WEBP")
    fast = cli.post(
        P + "pictures?visual=false",
        content=preview.getvalue(),
        headers={"X-Original-Sha256": sha},
    )
    with Image.open(
        io.BytesIO(base64.b64decode(fast.json()["items"][0]["preview"]))
    ) as thumb:
        assert thumb.format == "JPEG" and max(thumb.size) == 144
    remote.assert_not_awaited()
    assert cli.post(P + "pictures", content=b"not image").status_code == 422
    assert (
        cli.post(
            P + "pictures", content=data, headers={"X-Original-Sha256": "x"}
        ).status_code
        == 422
    )
    assert cli.post("/api/v1/library/pictures", content=data).status_code == 403
    assert (
        services.archive_db.read(
            lambda c: c.execute("SELECT count(*) FROM media_map").fetchone()[0]
        )
        == 1
    )


@pytest.mark.parametrize("path", ["history", "pictures", "warmup", "url"])
def test_mismatch_blocks_lookup_before_work(paired, path):
    cli, _ = paired
    assert (
        cli.post(P + path, json={}, headers={"X-Archive-Id": "other"}).status_code
        == 409
    )


def test_warmup_returns_before_cold_start_and_dedupes(paired, monkeypatch):
    cli, services = paired
    settings = services.settings_manager.get().model_copy(deep=True)
    settings.embedding = EmbeddingSettings(provider="local_onnx", model="cached")
    config = settings.embedding
    monkeypatch.setattr(services.settings_manager, "get", lambda: settings)
    monkeypatch.setattr(
        services.vector_store,
        "active_info",
        lambda: {
            "text": {
                "count": 1,
                "dimensions": 64,
                "fingerprint": config.fingerprint(64),
            }
        },
    )
    loaded = threading.Event()
    release = threading.Event()
    calls = []

    def cold_start(name, *, offline):
        calls.append((name, offline))
        loaded.set()
        release.wait(4)

    monkeypatch.setattr(services.embedder, "_get_local_onnx_model", cold_start)
    try:
        hint = {"sources": ["TEXT_SEMANTIC"]}
        first = cli.post(P + "warmup", json=hint)
        assert first.status_code == 202 and first.json()["started"] == ["TEXT_SEMANTIC"]
        assert loaded.wait(1)
        assert cli.post(P + "warmup", json=hint).json()["started"] == []
        assert (
            cli.post(P + "warmup", json={**hint, "query": "not sent"}).status_code
            == 422
        )
        assert cli.post(P + "history", json={"query": "独立检索"}).status_code == 200
        assert calls == [("cached", True)]
    finally:
        release.set()


@pytest.mark.asyncio
async def test_no_remote_or_unindexed_model_warmups(monkeypatch):
    from types import SimpleNamespace

    engine = EmbeddingClient()
    settings = SimpleNamespace(
        embedding=EmbeddingSettings(
            provider="ollama", base_url="https://remote.example:11434"
        ),
        vision=VisionSettings(provider="openai_compatible", model="vision"),
    )
    names = ["TEXT_SEMANTIC", "IMAGE_VISUAL"]

    def meta(cfg):
        return {"count": 2, "dimensions": 64, "fingerprint": cfg.fingerprint(64)}

    active = {"text": meta(settings.embedding), "vision": meta(settings.vision)}
    assert engine.schedule_warmup(settings, active, names) == []
    settings.embedding.base_url = "http://index-record-ollama:11434"
    assert engine.schedule_warmup(settings, {"text": {"count": 0}}, names) == []
    assert (
        engine.schedule_warmup(
            settings, {"text": {**active["text"], "fingerprint": "stale"}}, names
        )
        == []
    )
    local = AsyncMock(return_value=[1.0])
    monkeypatch.setattr(engine, "embed_query", local)
    assert engine.schedule_warmup(settings, active, names) == ["TEXT_SEMANTIC"]
    await asyncio.sleep(0)
    local.assert_awaited_once_with("检索", settings.embedding)
