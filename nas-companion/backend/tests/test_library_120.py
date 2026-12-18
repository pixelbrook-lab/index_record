import io
import sqlite3
import time
from pathlib import Path

import pytest
from fastapi.testclient import TestClient
from PIL import Image

from app.main import create_app
from app.services.library_index import extract_links, resolve_graph

P = "/api/v1/library/"
stamp = 1797600000000


@pytest.fixture()
def library(tmp_path, monkeypatch):
    monkeypatch.delenv("INDEX_RECORD_BACKUP_DIR", raising=False)
    app = create_app(data_dir=tmp_path / "data", start_workers=False)
    with TestClient(app) as client:
        assert client.get(P + "maintenance").status_code == 401
        assert client.post(P + "jobs", json={"action": "backup"}).status_code == 401
        client.post("/api/v1/auth/setup", json={"password": "Example#OnlyForTests8"}).raise_for_status()
        yield client, app.state.container


def record(key, body="知识检索", parent="", ts=stamp):
    return dict(
        platform="zhihu",
        platformId=key,
        recordType="comment" if parent else "answer",
        content=body,
        title="测试标题" if not parent else "",
        authorName="作者",
        parentId=parent,
        captureTime=ts,
    )


def snap(key, body="旧的安卓教程", ts=stamp):
    return dict(
        key=key, platform="zhihu", identityId="a", captureTime=ts, recordJson=dict(content=body, title="以前的标题")
    )


def push(client, records, snapshots=None):
    r = client.post("/api/v1/sync/push", json={"records": records, "snapshots": snapshots or []})
    assert r.status_code == 200, r.text
    assert not r.json()["recordsRejected"]
    return r.json()


def task(client, action, ok=True, **kw):
    reply = client.post(P + "jobs", json=dict(action=action, **kw))
    assert reply.status_code == 200, reply.text
    for _ in range(300):
        body = client.get(P + "maintenance").json()
        job = body["job"]
        if job["state"] != "running":
            assert job["state"] == ("done" if ok else "failed"), job
            return job.get("result")
        time.sleep(0.025)
    pytest.fail("job did not finish")


def image():
    buf = io.BytesIO()
    im = Image.new("RGB", (120, 120), "#6050ab")
    im.paste((32, 178, 153), (10, 20, 65, 85))
    im.save(buf, "PNG")
    return buf.getvalue()


def test_long_thread_locates_leaf_and_stable_search(library):
    client, app = library
    push(
        client,
        [record("a")]
        + [record(f"c{i}", parent="a", ts=stamp + i) for i in range(560)]
        + [record("leaf", parent="c532", ts=stamp + 600), record("b"), record("dangling", parent="unknown")],
    )
    detail = client.get(P + "thread/562").json()
    assert detail["root"]["id"] == 1 and detail["total"] == 561 and detail["targetIndex"] == 560
    assert detail["page"] == 14 and detail["items"][0]["id"] == 562
    assert [r["id"] for r in detail["ancestors"]] == [534]
    assert client.get(P + "thread/564").json()["partial"]
    records = []
    for page in range(15):
        res = client.get(P + "thread/1", params=dict(page=page)).json()
        records.extend(item["id"] for item in res["items"])
    assert len(set(records)) == 561

    def search(grouped, offset):
        return client.post(
            "/api/v1/search",
            json=dict(
                query="知识检索",
                sources=["TEXT_EXACT"],
                limit=40,
                groupThreads=grouped,
                webPage=True,
                offset=offset,
            ),
        ).json()

    a, b = search(False, 0), search(False, 40)
    assert not {r["record"]["id"] for r in a["results"]} & {r["record"]["id"] for r in b["results"]}
    groups = search(True, 0)
    assert groups["total"] == 3
    assert max(len(x["thread"]["matches"]) for x in groups["results"]) == 562
    push(client, [record("unknown")])
    assert not client.get(P + "thread/564").json()["partial"]


def test_graph_cycle_and_prefix_resolution():
    rows = [
        (1, "zhihu", "a", "a", "b", 0, 0, None, 0),
        (2, "zhihu", "b", "b", "a", 0, 0, None, 0),
        (3, "bilibili", "bilibili_video_123", "video", "", 1, 0, None, 0),
        (4, "bilibili", "bilibili_comment_1_123_55", "reply", "unknown", 0, 0, None, 0),
    ]
    result = list(resolve_graph(rows))
    assert result == [(1, None, 0, 1), (1, 1, 1, 2), (3, None, 0, 3), (3, 3, 1, 4)]


def test_versions_fold_keep_duplicates_search_and_calendar(library):
    client, app = library
    push(client, [record("a")], [snap("s" + str(i), ts=stamp + i) for i in range(56)] + [snap("s57", "新版本")])
    found = client.get(P + "versions?q=安卓&changed=true").json()
    assert found["total"] == 1 and found["items"][0]["count"] == 56
    vid = found["items"][0]["id"]
    assert len(client.get(P + f"versions/{vid}?page=1").json()["captures"]) == 16
    assert client.get(P + "versions?record=1").json()["total"] == 2
    assert client.get(P + "calendar?month=2026-12&zone=480").json()["days"][0]["captures"] == 57
    assert client.get(P + "timeline?day=2026-12-18").json()["total"] == 57
    assert client.get(P + "stats").json()["changed"] == 1
    assert client.get(P + "calendar?month=2026-66").status_code == 422
    assert client.get(P + "versions/999999").status_code == 404


def test_links_folders_and_export(library):
    client, app = library
    text = "网址 https://github.com/example/dev?token=redacted&utm_medium=foo 下载 https://example.com/file.pdf"
    push(client, [record("a", text)])
    links = client.get(P + "resources?category=code").json()
    assert links["total"] == 1 and links["items"][0]["url"] == "https://github.com/example/dev"
    assert not extract_links("https://user:password@example.com/file")
    assert client.get(P + "resources?category=file").json()["total"] == 1
    push(client, [record("a", "新内容", ts=stamp + 500)])
    assert client.get(P + "resources").json()["total"] == 0
    folder = dict(name="收藏查找", query="新内容", sources=["TEXT_EXACT"])
    assert client.post(P + "folders", json=folder).status_code == 200
    assert client.post(P + "folders", json=folder).status_code == 409
    assert client.get(P + "folders").json()["items"][0]["filters"]["query"] == "新内容"
    assert client.delete(P + "folders/1").status_code == 200
    assert client.get(P + "export/1?fmt=md").text.startswith("# 测试标题")
    assert client.get(P + "export/999").status_code == 422


def test_admin_only_and_no_external_image_forwarding(library):
    client, app = library
    t = client.post("/api/v1/auth/tokens", json={"name": "mobile"}).json()["token"]
    with TestClient(client.app) as other:
        headers = {"Authorization": "Bearer " + t}
        assert other.get(P + "maintenance", headers=headers).status_code == 403
        assert other.post(P + "jobs", headers=headers, json={"action": "backup"}).status_code == 403
        assert other.post(P + "pictures", headers=headers, content=image()).status_code == 403


def test_image_repair_similarity_and_offline_html(library):
    client, app = library
    raw = image()
    uri = "https://pic.zhimg.com/image.png"
    rec = record("zhihu_answer_555", '<p>长内容</p><script>bad()</script><img src="' + uri + '"/>')
    rec.update(contentFormat="html", sourceUrl="https://www.zhihu.com/api?token=hidden")
    push(client, [rec, record("reply", "不导出回复", parent="zhihu_answer_555")])
    app.archive_db.write(lambda c: c.execute("UPDATE media_map SET status='FAILED',last_error='DNS 解析失败'"))
    assert client.get(P + "failures?state=FAILED").json()["total"] == 1
    assert client.post(P + "failures/retry", json={"ids": [1]}).json()["queued"] == 1
    assert client.post(P + "repair/1", content=raw).status_code == 409
    assert client.post(P + "repair/1?confirm=true", content=b"invalid").status_code == 422
    assert client.post(P + "repair/1?confirm=true", content=raw).status_code == 200
    app.worker_manager.media_worker._mark_media_gone(1, "late error")
    assert client.get(P + "failures").json()["total"] == 0
    assert client.post(P + "pictures", content=raw).json()["items"][0]["kind"] == "exact"
    assert client.post(P + "pictures?media=1").json()["items"][0]["sources"][0]["recordId"] == 1
    assert client.post(P + "pictures", content=b"not image").status_code == 422
    assert task(client, "fingerprints")["indexed"] == 1
    assert task(client, "fingerprints")["indexed"] == 0
    similar = io.BytesIO()
    Image.open(io.BytesIO(raw)).save(similar, "JPEG", quality=90)
    assert client.post(P + "pictures", content=similar.getvalue()).json()["items"][0]["kind"] == "near"
    out = client.get(P + "export/1")
    assert "data:image/" in out.text and "长内容" in out.text
    assert not any(v in out.text for v in ("<script", "hidden", "/api/v1", "不导出回复", "pic.zhimg.com"))
    assert "不导出回复" in client.get(P + "export/1?discussion=true").text
    assert "data:image/" not in client.get(P + "export/1?images=false").text
    assert task(client, "inspect")["missing"] == 0
    assert client.get(P + "storage").json()["uniqueFiles"] == 1


def test_recovery_dedup_no_overwrite_and_corrupt_manifest(library):
    client, app = library
    push(client, [record("a", "<img src='https://example.org/a.jpg'>") | {"contentFormat": "html"}], [snap("1")])
    assert client.post(P + "repair/1?confirm=true", content=image()).status_code == 200
    client.post(P + "folders", json=dict(name="示例", query="内容", sources=["TEXT_EXACT"])).raise_for_status()
    first = task(client, "backup")
    second = task(client, "backup")
    assert second["written"] < second["bytes"] and first["images"] == 1
    assert task(client, "verify", name=first["id"])["checked"] == 1
    push(client, [record("b", "后来添加")])
    assert client.post(P + "jobs", json=dict(action="recover", name=first["id"])).status_code == 409
    assert client.post(P + "jobs", json=dict(action="recover", name="../db", confirm=True)).status_code == 422
    result = task(client, "recover", name=first["id"], confirm=True)
    root = Path(result["directory"])
    assert root.is_relative_to(app.paths.root / "library-backups" / "restored")
    assert app.archive_db.read(lambda c: c.execute("select count(*) from records").fetchone()[0]) == 2
    with sqlite3.connect(root / "db" / "archive.sqlite") as c:
        for table in ("records", "snapshots", "smart_folders"):
            assert c.execute("SELECT count(*) FROM " + table).fetchone()[0] == 1
        assert c.execute("SELECT count(*) FROM sessions").fetchone()[0] == 0
    assert len(list((root / "media/orig").rglob("*.png"))) == 1
    (app.vault.sets / first["id"] / "files.jsonl").write_text("corrupt")
    task(client, "verify", False, name=first["id"])
    task(client, "recover", False, name=first["id"], confirm=True)
    assert len(app.vault.overview()["restored"]) == 1
    orig = next(app.paths.media_orig_dir.rglob("*.png"))
    orig.unlink()
    assert task(client, "inspect")["missing"] == 1
    task(client, "backup", False)
    assert len(app.vault.overview()["sets"]) == 2
