"""Old pixels must never receive an acknowledgement for the replacement image."""

import asyncio
import hashlib
import io

import pytest
from fastapi.testclient import TestClient
from PIL import Image

from app.main import create_app
from app.security import safe_media_path
from app.workers.ocr_worker import OcrWorker
from tests.conftest import DeterministicFakeEmbedder

URL = "https://img.stage1st.com/forum/202610/26/freshness.png"
TEXT = "archivedsampletext"
VISUAL = "image_cat_sunset"


def pixels(color):
    stream = io.BytesIO()
    Image.new("RGB", (30, 35), color).save(stream, "PNG")
    return stream.getvalue()


def upload(client, color):
    response = client.post("/api/v1/media/upload", params={"url": URL}, content=pixels(color))
    response.raise_for_status()
    return response.json()["sha256"]


@pytest.fixture
def archive(tmp_path):
    app = create_app(data_dir=tmp_path / "data", start_workers=False, embedder=DeterministicFakeEmbedder())
    with TestClient(app) as client:
        client.post("/api/v1/auth/setup", json={"password": "UnitTest-Only#908"}).raise_for_status()
        service = app.state.container
        service.settings_manager.patch({"vision": {"provider": "ollama", "model": "unit-test-image"}})
        record = {
            "platform": "stage1st",
            "platformId": "stage1st_post_100",
            "recordType": "post",
            "content": f'<img src="{URL}">',
            "contentFormat": "html",
            "captureTime": 100,
        }
        client.post("/api/v1/sync/push", json={"records": [record]}).raise_for_status()
        upload(client, "orange")
        item = service.worker_manager.vector_worker.pick_pending_vision()[0]
        yield service, client, item


def indexed(services, entry, term):
    ocr = OcrWorker(services.paths, services.archive_db, services.fts_db, ocr_runner=lambda _: term)
    vision = services.worker_manager.vector_worker
    assert asyncio.run(ocr.process_media_item(entry))
    assert asyncio.run(vision.process_vision_item(entry, services.settings_manager.get()))


def find(client, source, term, **filters):
    result = client.post("/api/v1/search", json={"query": term, "sources": [source], **filters})
    result.raise_for_status()
    return result.json()["results"]


def state(services):
    row = services.archive_db.read(
        lambda c: c.execute("SELECT ocr_status,vision_status,ocr_text FROM media_map").fetchone()
    )
    return tuple(row)


def test_only_a_real_byte_change_invalidates_the_current_media_routes(archive):
    services, client, item = archive
    indexed(services, item, TEXT)
    assert upload(client, "orange") == item["sha256"]
    assert state(services) == ("DONE", "DONE", TEXT)
    assert len(find(client, "OCR_EXACT", TEXT)) == 1
    assert len(find(client, "IMAGE_VISUAL", VISUAL)) == 1
    assert upload(client, "green") != item["sha256"]
    assert state(services) == ("PENDING", "PENDING", "")
    assert not services.fts_db.search_ocr_exact(TEXT)
    # Even stale derived rows left by a crash cannot surface in mobile or MCP queries.
    services.fts_db.upsert_ocr(item["id"], [1], URL, TEXT)
    assert not find(client, "OCR_EXACT", TEXT)
    assert not find(client, "IMAGE_VISUAL", VISUAL)
    assert not find(client, "IMAGE_VISUAL", VISUAL, platforms=["stage1st"])
    replacement = services.worker_manager.vector_worker.pick_pending_vision()[0]
    indexed(services, replacement, "newpixeltext")
    assert not find(client, "OCR_EXACT", TEXT)
    assert len(find(client, "OCR_EXACT", "newpixeltext")) == 1
    assert len(find(client, "IMAGE_VISUAL", VISUAL)) == 1
    # New primary status is DONE, but an old FTS row by itself still cannot make a hit.
    services.fts_db.upsert_ocr(item["id"], [1], URL, TEXT)
    assert not find(client, "OCR_EXACT", TEXT)
    services.archive_db.write(lambda c: c.execute("UPDATE media_map SET status='FAILED'").rowcount)
    assert not find(client, "IMAGE_VISUAL", VISUAL)


@pytest.mark.parametrize("stage", ["ocr", "ocr_error", "vision", "vision_error", "vision_publish"])
def test_worker_finishing_after_a_replacement_cannot_acknowledge_the_wrong_image(archive, stage, monkeypatch):
    services, client, item = archive
    raw = pixels("purple")
    new_sha = hashlib.sha256(raw).hexdigest()
    path = safe_media_path(services.paths.media_orig_dir, new_sha, "png")
    path.parent.mkdir(exist_ok=True, parents=True)
    path.write_bytes(raw)

    def swap():
        services.archive_db.write(
            lambda c: (
                c.execute("UPDATE media_map SET sha256=?,thumb_ready=0 WHERE id=?", (new_sha, item["id"])).rowcount
            )
        )
        if stage.endswith("_error"):
            raise ValueError("delayed worker exception")

    if stage.startswith("ocr"):

        def process(_):
            swap()
            return TEXT

        worker = OcrWorker(services.paths, services.archive_db, services.fts_db, ocr_runner=process)
        assert not asyncio.run(worker.process_media_item(item))
    else:
        worker = services.worker_manager.vector_worker
        embed = worker.embedder.embed_image
        persist = worker.vector_store.add_vision_vectors

        async def changed(data, cfg):
            if stage != "vision_publish":
                swap()
            return await embed(data, cfg)

        def concurrent_write(*args, **kwargs):
            assert stage == "vision_publish"
            swap()
            persist(*args, **kwargs)

        monkeypatch.setattr(worker.embedder, "embed_image", changed)
        monkeypatch.setattr(worker.vector_store, "add_vision_vectors", concurrent_write)
        assert not asyncio.run(worker.process_vision_item(item, services.settings_manager.get()))
    assert state(services) == ("PENDING", "PENDING", "")
    assert not find(client, "OCR_EXACT", TEXT)
    assert not find(client, "IMAGE_VISUAL", VISUAL)
