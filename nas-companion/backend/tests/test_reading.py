from contextlib import contextmanager

import pytest
from fastapi.testclient import TestClient

from app.main import create_app

API = "/api/v1/"
BASE = API + "library/"
P = "stage1st"
TOPIC = "stage1st_post_931"
ITEM = "stage1st_comment_931_776"
POS = dict(platform=P, topicId=TOPIC, platformId=ITEM, openedAt=1753100000000, seenThrough=1753050000000, floor=14)
PAIR = dict(platform=P, topicId=TOPIC)
KEY = dict(platform=P, platformId=ITEM)


@contextmanager
def opened(path):
    app = create_app(data_dir=path, start_workers=False)
    with TestClient(app) as c:
        yield c, app.state.container


def login(c, setup=True):
    c.post(API + ("auth/setup" if setup else "auth/login"), json={"password": "Fixture_Test!1234"}).raise_for_status()
    identity = c.get(API + "sync/identity").json()
    return {"X-Archive-Id": identity["archiveId"], "X-Archive-Min-Generation": str(identity["archiveGeneration"])}


def push(c):
    res = c.post(API + "sync/push", json={"records": [
        dict(platform=P, platformId=TOPIC, recordType="post", title="Example discussion", content="source", captureTime=1753040000000),
        dict(**KEY, parentId=TOPIC, recordType="comment", content="trainstation", captureTime=1753050000000),
    ]}).json()
    assert res["recordsInserted"] == 2


def test_read_state_requires_a_session_and_honors_archive_guard(tmp_path):
    with opened(tmp_path) as (c, ctx):
        for method, link in [("get", "progress"), ("get", "progress/recent"), ("get", "collection"),
                             ("get", "collection/list"), ("put", "progress"), ("put", "collection")]:
            assert c.request(method, BASE + link).status_code == 401
        headers = login(c)
        headers["X-Archive-Id"] = "another-archive"
        for method, name, params in [
            ("GET", "progress", {"params": PAIR}), ("PUT", "progress", {"json": POS}),
            ("GET", "progress/recent", {}), ("GET", "collection", {"params": KEY}),
            ("GET", "collection/list", {}), ("PUT", "collection", {"json": dict(**KEY, later=True, changedAt=1)}),
        ]:
            assert c.request(method, BASE + name, **params, headers=headers).status_code == 409
        assert ctx.archive_db.read(lambda db: db.execute("select count(*) from reading_progress").fetchone()[0]) == 0


def test_progress_before_upload_and_reopen(tmp_path):
    with opened(tmp_path) as (c, ctx):
        h = login(c)
        assert c.get(BASE + "progress", params=PAIR).json()["progress"] is None
        assert c.put(BASE + "progress", json=POS, headers=h).json()["progress"] == POS
        assert not c.get(BASE + "progress/recent").json()["items"][0]["stored"]
        push(c)
        ctx.library.sync()
        gen = ctx.archive_db.identity()
        assert c.get(BASE + "progress/recent").json()["items"][0]["title"] == "Example discussion"
        prev = dict(POS, platformId=TOPIC, openedAt=POS["openedAt"] - 1)
        assert c.put(BASE + "progress", json=prev, headers=h).json()["progress"] == POS
        new = dict(POS, floor=3, openedAt=POS["openedAt"] + 1, seenThrough=0)
        assert c.put(BASE + "progress", json=new, headers=h).json()["progress"]["seenThrough"] == POS["seenThrough"]
        assert c.put(BASE + "progress", json=dict(POS, topicId="stage1st_post_14"), headers=h).status_code == 422
        assert ctx.archive_db.identity() == gen
    with opened(tmp_path) as (c, ctx):
        login(c, False)
        assert c.get(BASE + "progress", params=PAIR).json()["progress"]["floor"] == 3
        ctx.archive_db.write(lambda db: db.execute("delete from records").rowcount)
        assert c.get(BASE + "progress/recent").json()["items"] == []


def test_collections_independent_edits_and_existing_web_apis(tmp_path):
    with opened(tmp_path) as (c, ctx):
        headers = login(c)
        token = c.post(API + "auth/tokens", json={"name": "paired"}).json()["token"]
        headers["Authorization"] = "Bearer " + token
        def edit(stamp, **changes):
            return c.put(BASE + "collection", json=dict(**KEY, changedAt=stamp, **changes), headers=headers)
        assert edit(110, later=True).status_code == 404
        push(c)
        c.cookies.clear()
        assert edit(110, later=True).json()["item"]["later"] is True
        assert edit(105, starred=True, tags=["  资料 ", "资料", " "]).json()["item"]["tags"] == ["资料"]
        assert edit(108, later=False).json()["item"]["later"] is True
        for scope in ("starred", "tagged", "later"):
            res = c.get(BASE + "collection/list", params={"scope": scope, "tag": "资料"}, headers=headers).json()
            assert res["total"] == 1 and res["items"][0]["platformId"] == ITEM
        record_id = res["items"][0]["id"]
        res = c.post(API + "search", json={"query": "trainstation", "onlyStarred": True, "sources": ["TEXT_EXACT"]}, headers=headers)
        assert res.json()["total"] == 1
        c.post(API + f"records/{record_id}/bookmark", json={"starred": False}, headers=headers).raise_for_status()
        c.put(API + f"records/{record_id}/tags", json={"tags": ["更新"]}, headers=headers).raise_for_status()
        state = edit(120, starred=True, later=False, tags=["以前"]).json()["item"]
        assert state["tags"] == ["更新"] and not state["later"] and not state["starred"]
        assert c.get(BASE + "collection/list", params={"scope": "later"}, headers=headers).json()["total"] == 0
        assert edit(200).status_code == 422
        assert c.get(BASE + "collection", params=KEY, headers=headers).json()["item"] == state
