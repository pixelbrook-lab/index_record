"""Synthetic platform and visit fixtures. No remote URLs are opened."""

import sqlite3
from contextlib import contextmanager
from datetime import datetime, timedelta, timezone
from uuid import uuid4

import pytest
from app.main import create_app
from app.services.research_library import install_research
from fastapi.testclient import TestClient

API = "/api/v1/"
LIB = API + "library/"
START = int(
    datetime(2025, 1, 1, tzinfo=timezone(timedelta(hours=8))).timestamp() * 1000
)
DAY = 86_400_000
TOPIC = "stage1st_post_8"


@contextmanager
def client_for(folder, first=True):
    app = create_app(data_dir=folder, start_workers=False)
    with TestClient(app) as c:
        for path in ("collections", "projects", "assets", "annual?year=2025"):
            assert c.get(LIB + path).status_code == 401
        c.post(
            API + ("auth/setup" if first else "auth/login"),
            json={"password": "SyntheticTest987#"},
        ).raise_for_status()
        c.headers["X-Archive-Id"] = c.get(API + "sync/identity").json()["archiveId"]
        yield c


@pytest.fixture
def client(tmp_path):
    with client_for(tmp_path) as c:
        yield c


def post(key, body, *, title="", platform="stage1st", kind="post", parent="", ts=START):
    return {
        "platform": platform,
        "platformId": key,
        "title": title,
        "authorName": "模拟用户",
        "recordType": kind,
        "content": body,
        "parentId": parent,
        "captureTime": ts,
        "publishTime": ts,
    }


def push(c, *records, snapshots=()):
    res = c.post(API + "sync/push", json={"records": records, "snapshots": snapshots})
    assert res.status_code == 200, res.text
    assert not res.json()["recordsRejected"]
    assert not res.json().get("snapshotsRejected")


def get(c, path, **params):
    r = c.get(LIB + path, params=params)
    assert r.status_code == 200, r.text
    assert r.headers["cache-control"] == "no-store"
    assert r.json()["archiveId"] == c.headers["X-Archive-Id"]
    return r.json()


def put(c, path, **params):
    r = c.put(LIB + path, json=params)
    assert r.status_code == 200, r.text
    return r.json()


def test_project_dedup_comments_context_status_and_device(client):
    c = client
    push(
        c,
        post(
            TOPIC,
            "相册部署指南 https://github.com/TestOrg/Photos.git?token=private "
            "https://github.com/testorg/photos/issues/25 "
            "https://github.com/settings/profile",
            title="家庭相册",
        ),
        post(
            "zhihu_answer_98",
            "关联项目 https://www.github.com/testorg/photos/blob/main/a.py",
            platform="zhihu",
            kind="answer",
            ts=START + 10,
        ),
        *(
            post(
                f"stage1st_comment_8_{n}",
                f"手机图片备份 {n} https://github.com/TestOrg/Photos/issues/{n}",
                kind="comment",
                parent=TOPIC,
                ts=START + n,
            )
            for n in range(1, 5)
        ),
    )
    r = get(c, "projects")
    assert r["total"] == 1 and not r["limited"]
    (item,) = r["items"]
    assert item["repo"] == "testorg/photos" and item["sourceCount"] == 6
    assert item["firstSeen"] == START and item["lastSeen"] == START + 10
    assert len(item["sources"]) == 4 and "private" not in str(item)
    assert item["purpose"] and item["url"] == "https://github.com/testorg/photos"
    assert get(c, "projects", q="手机图片备份")["items"][0]["sourceCount"] == 6
    assert get(c, "projects", platform="stage1st")["items"][0]["sourceCount"] == 5
    assert get(c, "projects", page=1)["items"] == []
    assert (
        get(c, "projects/sources", repo="TestOrg/Photos", page=1, size=5)["items"][0][
            "title"
        ]
        == "家庭相册"
    )
    assert get(c, "projects", state="using")["total"] == 0
    token = c.post(API + "auth/tokens", json={"name": "paired test"}).json()["token"]
    c.cookies.clear()
    c.headers["Authorization"] = "Bearer " + token
    put(c, "projects", repo="TESTORG/Photos.git", state="using")
    assert get(c, "projects", state="using")["items"][0]["state"] == "using"
    put(c, "projects", repo=item["repo"], state="none")
    assert get(c, "projects", state="none")["total"] == 1
    assert (
        c.put(
            LIB + "projects", json={"repo": "unused/testing", "state": "try"}
        ).status_code
        == 404
    )
    assert (
        c.put(
            LIB + "projects", json={"repo": "settings/profile", "state": "try"}
        ).status_code
        == 422
    )


def test_assets_classify_and_keep_sources(client):
    hosts = {
        "github": "github.com/example/demo",
        "code": "gitlab.com/g/example",
        "file": "example.org/tool.APK",
        "docker": "hub.docker.com/r/a/b",
        "paper": "arxiv.org/abs/2101.00001",
        "model": "huggingface.co/a/b",
        "video": "www.bilibili.com/video/xyz",
        "cloud": "pan.baidu.com/s/item",
        "web": "fakegithub.com/a/b",
    }
    push(
        client,
        post(
            TOPIC,
            "参考\n"
            + "\n".join("https://" + path for path in hosts.values())
            + "\nhttps://example.org/pic.jpg",
            title="参考资料",
        ),
    )
    data = get(client, "assets")
    assert data["total"] == len(hosts)
    for key, path in hosts.items():
        (row,) = get(client, "assets", category=key)["items"]
        assert row["url"] == "https://" + path
        assert row["source"]["platformId"] == TOPIC
    assert get(client, "assets", q="arxiv")["total"] == 1
    assert get(client, "assets", q="不存在")["items"] == []
    assert get(client, "assets", q="参考", page=1, size=5)["total"] == len(hosts)


def test_collections_keyword_and_pin_with_guard_and_restart(tmp_path):
    with client_for(tmp_path) as c:
        push(
            c,
            post(TOPIC, "机器视觉"),
            post("stage1st_post_9", "模型部署"),
            post("stage1st_post_10", "https://github.com/name/Tutorial"),
            post("stage1st_post_11", "a note"),
        )
        args = {"name": "我的专题", "keyword": "视觉，tutorial"}
        folder = put(c, "collections", **args)["item"]
        assert c.put(LIB + "collections", json=args).status_code == 422
        path = "collections/" + str(folder["id"])
        assert get(c, path)["total"] == 2
        assert get(c, path, q="a note")["items"][0]["matched"] is False
        target = {
            "platform": "stage1st",
            "platformId": "stage1st_post_11",
            "pinned": True,
        }
        for _ in range(2):
            assert put(c, path + "/entries", **target)["item"]["pinned"] == 1
        assert get(c, path)["total"] == 3
        assert get(c, path)["items"][0]["pinned"]
        assert (
            put(
                c, path + "/entries", platform="stage1st", platformId=TOPIC, pinned=True
            )["item"]["pinned"]
            == 2
        )
        assert get(c, path)["total"] == 3
        assert (
            put(
                c,
                path + "/entries",
                platform="stage1st",
                platformId=TOPIC,
                pinned=False,
            )["item"]["pinned"]
            == 1
        )
        assert get(c, path)["total"] == 3
        assert get(c, "collections")["items"][0]["pinned"] == 1
        assert (
            c.put(
                LIB + path + "/entries", json={**target, "platformId": "absent"}
            ).status_code
            == 404
        )
        assert (
            c.delete(LIB + path, headers={"X-Archive-Id": "wrong"}).status_code == 409
        )
        assert (
            c.get(
                LIB + "collections", headers={"X-Archive-Min-Generation": "99999"}
            ).status_code
            == 409
        )
        del c.headers["X-Archive-Id"]
        assert c.put(LIB + "collections", json={"name": "Other"}).status_code == 422
        assert c.delete(LIB + path).status_code == 422
    with client_for(tmp_path, first=False) as c:
        assert get(c, path)["total"] == 3
        put(c, "collections", id=folder["id"], name="保留固定", keyword="")
        assert get(c, path)["total"] == 1
        c.delete(LIB + path).raise_for_status()
        assert c.get(LIB + path).status_code == 404
        assert c.get(API + "sync/identity").json()["recordsCount"] == 4


def test_annual_beijing_boundary_dedup_and_true_opens(client):
    c = client
    snap_times = [
        START - 1,
        START,
        START + 1000,
        START + 40 * DAY,
        START + 365 * DAY - 1,
        START + 365 * DAY,
    ]
    snapshots = [
        {
            "key": f"s-{k}",
            "platform": "stage1st",
            "identityId": TOPIC,
            "captureTime": t,
            "recordJson": {"content": "same", "title": "测试标题"},
        }
        for k, t in enumerate(snap_times)
    ]
    push(c, post(TOPIC, "年度收录", title="示例讨论"), snapshots=snapshots)
    r = get(c, "annual", year=2025)
    assert r["totals"] == {
        "captures": 4,
        "records": 1,
        "activeOpens": 0,
        "activeDays": 0,
        "topics": 0,
    }
    assert len(r["months"]) == 12 and [m["captures"] for m in r["months"]] == [2, 1] + [
        0
    ] * 9 + [1]
    assert not r["revisited"] and not any(m["highlights"] for m in r["months"])
    events = [
        {
            "eventId": str(uuid4()),
            "platform": "stage1st",
            "topicId": TOPIC,
            "platformId": TOPIC,
            "source": "android",
            "openedAt": t,
        }
        for t in snap_times
    ]
    for _ in range(2):
        put(c, "visits", visits=events)
    r = get(c, "annual", year=2025)
    assert r["totals"] == {
        "captures": 4,
        "records": 1,
        "activeOpens": 4,
        "activeDays": 3,
        "topics": 1,
    }
    assert r["platforms"] == [
        {"platform": "stage1st", "captures": 4, "records": 1, "activeOpens": 4}
    ]
    assert r["months"][0]["highlights"][0]["platformId"] == TOPIC
    assert r["months"][0]["highlights"][0]["opens"] == 2
    assert r["revisited"][0]["opens"] == 4 and r["revisited"][0]["days"] == 3
    assert get(c, "annual", year=2025) == r
    assert get(c, "annual", year=1999)["totals"]["captures"] == 0


def test_grant_is_opt_in_and_survives_older_clients(client):
    item = put(client, "collections", name="设备资料")["item"]
    assert item["mcpAllowed"] is False
    ident = item["id"]
    assert (
        put(client, "collections", id=ident, name="设备资料", mcpAllowed=True)["item"][
            "mcpAllowed"
        ]
        is True
    )
    put(client, "collections", id=ident, name="设备资料", keyword="散热")
    assert get(client, "collections")["items"][0]["mcpAllowed"] is True
    assert get(client, "collections/" + str(ident))["item"]["mcpAllowed"] is True
    assert (
        client.put(
            LIB + "collections", json={"name": "参数错误", "mcpAllowed": "false"}
        ).status_code
        == 422
    )
    put(
        client,
        "collections",
        id=ident,
        name="设备资料",
        keyword="散热",
        mcpAllowed=False,
    )
    assert get(client, "collections")["items"][0]["mcpAllowed"] is False


def test_old_topic_schema_upgrades_without_granting_access():
    c = sqlite3.connect(":memory:")
    try:
        c.executescript("""
        CREATE TABLE archive_identity(uid BLOB, records_count INTEGER, snapshots_count INTEGER);
        CREATE TABLE research_collections(id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT NOT NULL, keyword TEXT NOT NULL);
        INSERT INTO research_collections(name,keyword) VALUES ('旧专题','家庭相册');
        """)
        install_research(c)
        install_research(c)
        assert list(
            c.execute("SELECT name,keyword,mcp_allowed FROM research_collections")
        ) == [("旧专题", "家庭相册", 0)]
        c.executescript("""
            INSERT INTO project_states VALUES ('test/guide','deployed');
            INSERT INTO research_pins VALUES (1,'zhihu','zhihu_answer_9');
            INSERT INTO archive_identity VALUES (randomblob(16),0,0);
            UPDATE archive_identity SET uid=randomblob(16);
        """)
        for table in ("research_pins", "research_collections", "project_states"):
            assert c.execute(f"SELECT count(*) FROM {table}").fetchone()[0] == 0
    finally:
        c.close()


def test_twitter_two_roles_one_source_and_folder_entry(client):
    c = client
    push(
        c,
        post(
            "twitter_tweet_42",
            "主题 https://github.com/demo/tools",
            platform="twitter",
            kind="tweet",
        ),
        post(
            "twitter_comment_42",
            "引用评论 https://github.com/demo/tools",
            platform="twitter",
            kind="comment",
        ),
    )
    (hit,) = get(c, "projects", q="引用评论")["items"]
    assert (
        hit["sourceCount"] == 1
        and hit["sources"][0]["platformId"] == "twitter_status_42"
    )
    folder_id = put(c, "collections", name="双角色", keyword="引用评论")["item"]["id"]
    route = "collections/" + str(folder_id)
    put(
        c,
        route + "/entries",
        platform="twitter",
        platformId="twitter_tweet_42",
        pinned=True,
    )
    (one,) = get(c, route)["items"]
    assert one["matched"] and one["pinned"]
    assert one["platformId"] == "twitter_status_42"
    put(
        c,
        route + "/entries",
        platform="twitter",
        platformId="twitter_status_42",
        pinned=False,
    )
    assert not get(c, route)["items"][0]["pinned"]
