"""Only local synthetic archives. No customer tokens, browsing content or model calls."""

from __future__ import annotations

import base64
import hashlib
import json
import time
from uuid import uuid4

import pytest
from fastapi.testclient import TestClient

from app.main import create_app
from app.security import safe_media_path

BASE = "http://127.0.0.1:8787"
ADMIN = "/api/v1/admin/mcp/keys"
TOPIC = "stage1st_post_553"
KEY = "stage1st_comment_553_300"
REF = {"platform": "stage1st", "platform_id": KEY}
DATE = 1767225600000
IMAGE = "https://img.example.org/demo.png?token=synthetic-thumbnail"


@pytest.fixture
def client(tmp_path):
    app = create_app(data_dir=tmp_path / "reader", start_workers=False)
    with TestClient(app, base_url=BASE) as c:
        c.post(
            "/api/v1/auth/setup", json={"password": "OnlySyntheticTest123!"}
        ).raise_for_status()
        yield c


def issue(client, originals=False):
    r = client.post(ADMIN, json={"label": "Private reader", "originals": originals})
    assert r.status_code == 201 and "no-store" in r.headers["cache-control"]
    return r.json()


def rpc(c, token, method="tools/list", params=None, **kwargs):
    headers = {"accept": "application/json, text/event-stream", **kwargs}
    if token:
        headers["Authorization"] = "Bearer " + token
    return c.post(
        "/mcp",
        headers=headers,
        json={"jsonrpc": "2.0", "id": 1, "method": method, "params": params or {}},
    )


def call(c, k, name, fail=False, **args):
    r = rpc(c, k, "tools/call", {"name": name, "arguments": args})
    assert r.status_code == 200, r.status_code
    assert "no-store" in r.headers["cache-control"]
    j = r.json()["result"]
    assert bool(j.get("isError")) == fail, j["content"][0].get("text", "")[:180]
    if name == "image" or fail:
        return j["content"][0]
    assert j["structuredContent"] == json.loads(j["content"][0]["text"])
    return j["structuredContent"]


def push(c, key, text, timestamp=DATE, *, floor=1):
    post = key == TOPIC
    record = {
        "platform": "stage1st",
        "platformId": key,
        "recordType": "post" if post else "comment",
        "title": "River tools" if post else "",
        "authorName": "Test author",
        "parentId": "" if post else TOPIC,
        "content": text,
        "contentFormat": "html",
        "captureTime": timestamp,
        "publishTime": timestamp,
        "sourceUrl": "https://example.org/thread?tid=553&token=synthetic-token",
        "extraMetadata": json.dumps({"floor": floor}),
    }
    snapshot = {
        "platform": "stage1st",
        "identityId": key,
        "key": f"{timestamp}/{key}",
        "captureTime": timestamp,
        "recordJson": json.dumps(record),
    }
    r = c.post("/api/v1/sync/push", json={"records": [record], "snapshots": [snapshot]})
    assert (
        r.status_code == 200
        and len(r.json()["ackedRecordKeys"]) == len(r.json()["ackedSnapshotKeys"]) == 1
    )


def seed(c):
    push(c, TOPIC, "river intro")
    push(c, KEY, "<p>archivedkeyword</p>", DATE + 1000, floor=42)
    push(
        c,
        KEY,
        "<p>river workbench https://github.com/example/river/releases/tag/test</p>"
        + "<p>"
        + "长篇内容 " * 130
        + '</p><img src="'
        + IMAGE
        + '">',
        DATE + 2000,
        floor=42,
    )


def test_transport_and_role_separation(client):
    c = client
    mobile = c.post("/api/v1/auth/tokens", json={"name": "demo"}).json()["token"]
    k = issue(c)
    raw = k["token"]
    assert (
        rpc(c, "").status_code == 401
    )  # Even when an admin browser cookie is present.
    assert rpc(c, mobile).status_code == 401
    assert rpc(c, raw, origin="https://unrelated.example").status_code == 403
    assert rpc(c, raw, host="unrelated.example").status_code == 404
    init = rpc(
        c,
        raw,
        "initialize",
        {
            "protocolVersion": "2025-11-25",
            "capabilities": {},
            "clientInfo": {"name": "fixture", "version": "1"},
        },
    )
    assert init.json()["result"]["serverInfo"]["name"] == "index-record"
    tools = rpc(c, raw).json()["result"]["tools"]
    assert len(tools) == 22 and all(t["annotations"]["readOnlyHint"] for t in tools)
    assert {t["name"] for t in tools}.isdisjoint(
        {"image", "find_by_image", "push", "admin", "delete", "upload"}
    )
    assert not any(v in json.dumps(c.get(ADMIN).json()) for v in (raw, mobile))
    assert c.get("/mcp").status_code == 405
    assert call(c, raw, "image", fail=True, **REF, image=1)["type"] == "text"
    assert call(c, raw, "unknown", fail=True)["type"] == "text"
    assert call(c, raw, "search", fail=True, query="   ")["type"] == "text"
    assert call(c, raw, "search", fail=True, query="river", size=999)["type"] == "text"
    assert call(c, raw, "recap", fail=True, start="2025-02-29")["type"] == "text"
    assert call(c, raw, "read", fail=True, **REF, raw=True)["type"] == "text"
    assert c.delete(ADMIN + "/" + str(k["id"])).status_code == 200
    assert rpc(c, raw).status_code == 401
    new = issue(c)
    c.cookies.clear()
    h = {"authorization": "Bearer " + new["token"]}
    for url in [
        "/api/v1/sync/identity",
        ADMIN,
        "/api/v1/export/archive",
        "/api/v1/library/progress/recent",
    ]:
        assert c.get(url, headers=h).status_code == 401
    assert (
        c.post("/api/v1/sync/push", headers=h, json={"records": []}).status_code == 401
    )
    assert c.put("/api/v1/library/focus", headers=h, json={}).status_code == 401
    assert c.post(ADMIN, headers=h, json={"label": "no"}).status_code == 401


def test_bound_to_original_archive_and_expiry(client):
    k = issue(client)["token"]
    db = client.app.state.container.archive_db
    db.write(
        lambda c: (
            c.execute("UPDATE archive_identity SET generation=generation+10").rowcount
        )
    )
    assert rpc(client, k).status_code == 200
    db.write(
        lambda c: (
            c.execute("UPDATE archive_identity SET generation=generation-1").rowcount
        )
    )
    assert rpc(client, k).status_code == 401
    other = issue(client)["token"]
    db.write(
        lambda c: c.execute("UPDATE archive_identity SET uid=randomblob(16)").rowcount
    )
    assert rpc(client, other).status_code == 401
    last = issue(client)
    with client.app.state.container.reader_keys.db() as c:
        c.execute("UPDATE access SET expires=1 WHERE id=?", (last["id"],))
    assert rpc(client, last["token"]).status_code == 401


def test_search_history_ocr_and_recap(client):
    seed(client)
    svc = client.app.state.container
    k = issue(client)["token"]
    initial = svc.archive_db.identity()
    status = call(client, k, "status")
    assert not status["originals"] and status["dated_captures"] == 3
    res = call(client, k, "search", query="river")
    assert res["total"] == 1 and res["items"][0]["topic_id"] == TOPIC
    assert "synthetic-token" not in json.dumps(res)
    first = call(client, k, "search", query="river", group="record", size=1)
    assert first["next_page"] == 1
    nxt = call(client, k, "search", query="river", group="record", size=1, page=1)
    assert nxt["items"][0]["platform_id"] != first["items"][0]["platform_id"]
    assert not call(client, k, "search", query="river", start="2026-01-02")["items"]
    one = call(client, k, "read", **REF, length=120)
    assert (
        one["next_offset"]
        and one["image_count"] == 1
        and "synthetic-" not in json.dumps(one)
    )
    assert call(client, k, "read", **REF, offset=one["next_offset"])["text"]
    assert call(client, k, "ocr", **REF)["items"][0]["ocr_status"] == "PENDING"
    thread = call(client, k, "discussion", **REF, floor=42)
    assert thread["items"][0]["platform_id"] == KEY
    results = call(client, k, "history", **REF)
    assert results["total"] >= 2 and IMAGE not in json.dumps(results)
    a, b = results["items"][0]["version"], results["items"][-1]["version"]
    assert "archivedkeyword" in call(client, k, "history", **REF, version=b)["text"]
    diff = call(client, k, "history", **REF, version=b, compare_to=a)
    assert "archivedkeyword" in diff["changed_span"]["before"]
    old = call(
        client,
        k,
        "search_history",
        query="archivedkeyword",
        start="2026-01-01",
        end="2026-01-01",
    )
    assert old["items"][0]["platform_id"] == KEY
    assert not call(
        client, k, "search_history", query="archivedkeyword", start="2026-01-02"
    )["items"]
    assert (
        call(client, k, "projects", query="workbench")["items"][0]["repository"]
        == "example/river"
    )
    assert call(client, k, "projects", include_comments=False)["total"] == 0
    stats = call(client, k, "recap", start="2026-01-01", end="2026-01-01")
    assert stats["totals"] == {
        "records": 2,
        "captures": 3,
        "primary_records": 1,
        "text_versions": 3,
        "with_multiple_versions": 1,
    }
    assert not stats["active_opens"] and initial == svc.archive_db.identity()


def test_reads_never_mark_visited(client):
    seed(client)
    c = client
    svc = c.app.state.container
    c.headers["X-Archive-Id"] = svc.archive_db.identity()["archiveId"]
    k = issue(c)["token"]
    now = int(time.time() * 1000)
    target = {"platform": "stage1st", "topicId": TOPIC}
    events = [
        dict(
            **target,
            eventId=str(uuid4()),
            platformId=KEY,
            source="android",
            openedAt=now - i,
        )
        for i in [200_000_000, 100_000_000, 1000]
    ]
    c.put("/api/v1/library/visits", json={"visits": events}).raise_for_status()
    assert call(c, k, "interests", scope="repeated")["items"][0]["sessions"] == 3
    c.put(
        "/api/v1/library/focus",
        json=dict(**target, platformId=KEY, state="followed", changedAt=now - 6000),
    ).raise_for_status()
    push(c, "stage1st_comment_553_888", "newtopic", now, floor=88)
    before = svc.archive_db.identity()
    assert not call(c, k, "interests", scope="repeated")["items"]
    assert call(c, k, "interests")["items"][0]["sessions"] == 3
    changes = call(c, k, "changes", platform="stage1st", topic_id=TOPIC)
    assert changes["total"] == 1
    assert call(
        c,
        k,
        "read",
        platform="stage1st",
        platform_id=changes["items"][0]["platform_id"],
    )["text"]
    call(c, k, "discussion", **REF)
    assert call(c, k, "changes", platform="stage1st", topic_id=TOPIC) == changes
    assert call(c, k, "recap")["active_opens"] == 3
    assert before == svc.archive_db.identity()


def test_ocr_independent_of_originals_and_no_scope_leak(client):
    seed(client)
    svc = client.app.state.container
    k = issue(client)["token"]
    opt = issue(client, True)["token"]
    data = base64.b64decode(
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII="
    )
    sha = hashlib.sha256(data).hexdigest()
    path = safe_media_path(svc.paths.media_orig_dir, sha, "png")
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(data)
    mid, rid = svc.archive_db.read(
        lambda db: tuple(
            db.execute("SELECT media_id,record_id FROM record_media").fetchone()
        )
    )
    svc.archive_db.write(
        lambda db: (
            db.execute(
                "UPDATE media_map SET status='DONE',ocr_status='DONE',ocr_text='ocrkeyword',sha256=?,ext='png' WHERE id=?",
                (sha, mid),
            ).rowcount
        )
    )
    svc.fts_db.upsert_ocr(mid, [rid], IMAGE, "ocrkeyword")
    assert "image" in [
        item["name"] for item in rpc(client, opt).json()["result"]["tools"]
    ]
    assert "image" not in [
        item["name"] for item in rpc(client, k).json()["result"]["tools"]
    ]
    assert call(client, k, "ocr", **REF)["items"][0]["text"] == "ocrkeyword"
    assert (
        call(client, k, "search", mode="ocr", query="ocrkeyword")["items"][0][
            "platform_id"
        ]
        == KEY
    )
    assert call(client, k, "image", **REF, image=1, fail=True)["type"] == "text"
    assert base64.b64decode(call(client, opt, "image", **REF, image=1)["data"]) == data
    path.write_bytes(b"invalid")
    assert call(client, opt, "image", **REF, image=1, fail=True)["type"] == "text"


def test_history_search_and_recaps_use_observation_dates(client):
    key = issue(client)["token"]
    text = "a prior version with word timingcheck"
    push(client, TOPIC, text, DATE)
    push(client, TOPIC, text, DATE + 2 * 86400000)
    for day in ("01", "03"):
        dates = {"start": "2026-01-" + day, "end": "2026-01-" + day}
        old = call(client, key, "search_history", query="timingcheck", **dates)
        assert old["total"] == 1
        assert old["items"][0]["seen_in_range"].startswith(dates["start"])
        assert call(client, key, "recap", **dates)["totals"]["captures"] == 1
    assert (
        call(client, key, "recap", start="2026-01-02", end="2026-01-02")["totals"][
            "captures"
        ]
        == 0
    )
    assert call(client, key, "recap")["totals"]["text_versions"] == 1


def test_read_is_bounded_reconstructable_and_not_a_media_proxy(client):
    k = issue(client)["token"]
    push(client, TOPIC, "<p>" + "词语长度" * 400 + "</p><p>段落二</p>")
    args = {"platform": "stage1st", "platform_id": TOPIC}
    whole = call(client, k, "read", **args, length=5000)
    parts = []
    start = 0
    while start is not None:
        portion = call(client, k, "read", **args, offset=start, length=135)
        assert portion["offset"] == start and 0 < len(portion["text"]) <= 135
        parts.append(portion["text"])
        start = portion["next_offset"]
    assert "".join(parts) == whole["text"]
    assert call(client, k, "read", **args, offset=100000, fail=True)["type"] == "text"
    assert (
        call(client, k, "read", **args, url="https://example.org", fail=True)["type"]
        == "text"
    )
    assert (
        call(client, k, "search", query="词语", page=40, size=15, fail=True)["type"]
        == "text"
    )


def test_nonempty_error_never_exposes_query_or_model_credentials(client, monkeypatch):
    key = issue(client)["token"]
    service = client.app.state.container

    async def broken(*args):
        raise RuntimeError("provider-private-error")

    monkeypatch.setattr(service.search_service, "search", broken)
    err = call(client, key, "search", query="private-query-term", fail=True)
    assert "private" not in err["text"]


def test_credential_revoked_while_processing(client, monkeypatch):
    seed(client)
    service = client.app.state.container
    issued = issue(client)
    original = service.search_service.search

    async def pending(*args):
        result = await original(*args)
        assert result["results"]
        assert service.reader_keys.revoke(issued["id"])
        return result

    monkeypatch.setattr(service.search_service, "search", pending)
    err = call(client, issued["token"], "search", query="river", fail=True)
    assert "失效" in err["text"] and "river" not in err["text"]
