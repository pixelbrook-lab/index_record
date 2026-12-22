"""Synthetic activity fixtures. Background reads must never consume an update."""

import json
from contextlib import contextmanager
from uuid import uuid4

from fastapi.testclient import TestClient

from app.main import create_app
from app.services import reading_activity as activity

API = "/api/v1/"
LIB = API + "library/"
S1 = "stage1st"
TOPIC = "stage1st_post_77"
TARGET = "stage1st_comment_77_101"
PAIR = {"platform": S1, "topicId": TOPIC}
STAMP = 1_700_000_000_000


@contextmanager
def opened(folder, first=True):
    app = create_app(data_dir=folder, start_workers=False)
    with TestClient(app) as client:
        assert client.get(LIB + "focus/list").status_code == 401
        op = "setup" if first else "login"
        client.post(API + "auth/" + op, json={"password": "ActivityFixture!only8"}).raise_for_status()
        assert client.get(API + "capabilities").json()["readingActivity"] == 1
        ident = client.get(API + "sync/identity").json()
        client.headers["X-Archive-Id"] = ident["archiveId"]
        client.headers["X-Archive-Min-Generation"] = str(ident["archiveGeneration"])
        yield client, app.state.container


def post(key=TOPIC, parent="", *, text="模拟回复", ts=STAMP, published=STAMP, floor=1, meta=None):
    platform, kind, *_ = key.split("_")
    return {
        "platform": platform,
        "platformId": key,
        "parentId": parent,
        "recordType": kind,
        "content": text,
        "title": "测试主题" if key == TOPIC else "",
        "captureTime": ts,
        "publishTime": published,
        "extraMetadata": json.dumps(meta or {"floor": floor}),
    }


def push(client, *records):
    response = client.post(API + "sync/push", json={"records": list(records)})
    response.raise_for_status()
    assert not response.json()["recordsRejected"]


def visit(target=TARGET, *, at=STAMP, source="android", pair=PAIR):
    return dict(**pair, eventId=str(uuid4()), platformId=target, openedAt=at, source=source)


def send(client, *events):
    result = client.put(LIB + "visits", json={"visits": list(events)})
    assert result.status_code == 200, result.text
    assert result.json()["accepted"] == [v["eventId"] for v in events]


def follow(client, *, pair=PAIR, state="followed", at=STAMP, target=None):
    result = client.put(LIB + "focus", json=dict(**pair, platformId=target, state=state, changedAt=at))
    assert result.status_code == 200, result.text
    return result.json()["item"]


def read(client, route="focus/list", **params):
    result = client.get(LIB + route, params=params)
    assert result.status_code == 200, result.text
    assert result.headers["cache-control"] == "no-store"
    assert result.json()["archiveId"] == client.headers["X-Archive-Id"]
    return result.json()


def test_only_human_visits_and_retries_do_not_skew_session_counts(tmp_path, monkeypatch):
    now = STAMP + 5 * activity.DAY
    monkeypatch.setattr(activity.time, "time", lambda: now / 1000)
    with opened(tmp_path) as (client, ctx):
        push(client, post(), post(TARGET, TOPIC))
        for _ in range(3):
            read(client, "focus", **PAIR)
            read(client, "changes", **PAIR)
            client.get(LIB + "topic", params={"platform": S1, "platformId": TARGET}).raise_for_status()
            client.put(
                LIB + "progress", json=dict(**PAIR, platformId=TARGET, openedAt=STAMP)
            ).raise_for_status()
        assert read(client, scope="repeated")["total"] == 0
        assert (
            ctx.archive_db.read(lambda c: c.execute("SELECT count(*) FROM reading_visits").fetchone()[0]) == 0
        )
        early = visit(at=STAMP - 31 * activity.DAY)
        a = visit(source="web")
        b = visit(TOPIC, at=STAMP + activity.SESSION_GAP, source="host")
        c = visit(at=STAMP + activity.DAY)
        send(client, early, c, a, b)
        send(client, a, c, b)
        stats = read(client, scope="repeated")
        assert stats["total"] == 1
        item = stats["items"][0]
        assert (item["sessions"], item["days"], item["lastOpenedAt"]) == (3, 2, c["openedAt"])
        assert item["title"] == "测试主题" and item["stored"]
        assert item["platformId"] == TARGET
        # Delayed evidence bridges two visits that originally looked independent.
        send(client, visit(TOPIC, at=STAMP + activity.SESSION_GAP // 2, source="web"))
        assert read(client, scope="repeated")["total"] == 0
        assert read(client, "focus", **PAIR)["item"]["sessions"] == 2
        send(client, visit(at=now))
        follow(client, state="muted")
        assert read(client, scope="muted")["total"] == 1 and not read(client, scope="repeated")["items"]
        assert follow(client, state="default", at=STAMP + 1)["state"] == "default"
        assert follow(client, state="followed", at=STAMP)["state"] == "default"
        assert read(client, scope="repeated")["total"] == 1
        follow(client, at=STAMP + 2)
        assert not read(client, scope="repeated")["items"]
        assert read(client)["total"] == 1
        assert (
            ctx.archive_db.read(lambda c: c.execute("SELECT count(*) FROM reading_visits").fetchone()[0]) == 6
        )


def test_ignores_automatic_reloads_and_marks_only_the_actual_open_across_restart(tmp_path):
    later = "stage1st_comment_77_300"
    newer = "stage1st_comment_77_301"
    with opened(tmp_path) as (client, ctx):
        push(client, post(), post(TARGET, TOPIC, floor=2))
        # Authoritative rows may exist before the directory job first runs.
        assert not follow(client)["newCount"]
        push(
            client,
            post(TARGET, TOPIC, text="已修订", ts=STAMP + 500, floor=3),
            post(later, TOPIC, floor=4, ts=STAMP + 500, published=STAMP - 8000),
            post(newer, TOPIC, floor=20, ts=STAMP + 600, published=STAMP + 400),
        )
        before = ctx.archive_db.identity()
        state = follow(client, at=STAMP + 650)
        assert (state["newCount"], state["lateCount"]) == (1, 1)
        assert read(client)["items"][0] == state
        assert read(client, "focus", platform=S1, platformId=later)["item"] == state
        assert read(client, "changes", **PAIR, page=1, size=1)["items"][0]["platformId"] == later
        assert read(client, "changes", **PAIR, page=99, size=1)["total"] == 2
        assert read(client, "changes", **PAIR, page=99, size=1)["items"] == []
        send(client, visit(TOPIC, at=STAMP + 700, source="host"))
        assert [x["kind"] for x in read(client, "changes", **PAIR)["items"]] == ["new", "late"]
        send(client, visit(newer, at=STAMP + 800, source="web"))
        assert ctx.archive_db.identity() == before
    with opened(tmp_path, False) as (client, ctx):
        result = read(client, "changes", **PAIR)
        assert result["total"] == 1
        assert result["items"][0]["platformId"] == later
        assert result["items"][0]["floor"] == 4 and result["items"][0]["kind"] == "late"
        assert follow(client, state="default", at=STAMP + 900)["state"] == "default"
        assert read(client, "changes", **PAIR)["total"] == 0
        follow(client, at=STAMP + 901)
        assert read(client, "changes", **PAIR)["total"] == 0
        ctx.archive_db.write(lambda c: c.execute("DELETE FROM records").rowcount)
        assert (
            ctx.archive_db.read(
                lambda c: c.execute(
                    "SELECT (SELECT count(*) FROM reading_visits)+(SELECT count(*) FROM topic_focus)"
                ).fetchone()[0]
            )
            == 0
        )
        assert client.get(LIB + "focus/list").status_code == 409


def test_no_premature_binding_and_no_cross_library_writes(tmp_path):
    with opened(tmp_path) as (client, ctx):
        bad = {"X-Archive-Id": "new-archive"}
        for method, path, body in (
            ("GET", "focus/list", None),
            ("GET", "changes", None),
            ("PUT", "visits", {"visits": [visit()]}),
            ("PUT", "focus", dict(**PAIR, state="followed", changedAt=STAMP)),
        ):
            assert client.request(method, LIB + path, headers=bad, params=PAIR, json=body).status_code == 409
        a = visit(TOPIC, source="host")
        send(client, a)
        assert not follow(client, target=TOPIC)["stored"]
        push(client, post(TARGET, TOPIC))
        current = read(client)["items"][0]
        assert current["stored"] and current["platformId"] == TARGET
        assert read(client, "changes", **PAIR)["total"] == 1
        conflict = dict(a, platformId=TARGET)
        assert client.put(LIB + "visits", json={"visits": [visit(), conflict]}).status_code == 409
        assert read(client, "changes", **PAIR)["total"] == 1
        assert client.put(LIB + "visits", json={"visits": [visit(source="mcp")]}).status_code == 422
        assert client.put(LIB + "visits", json={"visits": [a] * 101}).status_code == 422
        push(client, post())
        read(client)
        wrong = dict(a, topicId="stage1st_post_999", eventId=str(uuid4()))
        assert client.put(LIB + "visits", json={"visits": [wrong]}).status_code == 422
        assert (
            client.put(
                LIB + "focus", json=dict(**PAIR, platformId=TARGET, state="followed", changedAt=0)
            ).status_code
            == 422
        )
        assert read(client, page=4)["items"] == []
        assert read(client, page=4)["total"] == 1
        assert (
            ctx.archive_db.read(lambda c: c.execute("SELECT count(*) FROM reading_visits").fetchone()[0]) == 1
        )
        client.headers.pop("X-Archive-Id")
        client.headers.pop("X-Archive-Min-Generation")
        assert client.put(LIB + "visits", json={"visits": [a]}).status_code == 422


def test_canonical_topic_roles_and_missing_parent(tmp_path):
    with opened(tmp_path) as (client, _ctx):
        xpair = {"platform": "twitter", "topicId": "twitter_status_55"}
        root = "twitter_tweet_55"
        comment = "twitter_comment_100"
        role = "twitter_tweet_100"
        push(client, post(root), post(comment, root, meta={"conversation_id": "55"}))
        follow(client, pair=xpair)
        push(client, post(role, meta={"conversation_id": "55"}), post("twitter_comment_101", root))
        assert [x["platformId"] for x in read(client, "changes", **xpair)["items"]] == ["twitter_comment_101"]
        send(client, visit("twitter_status_101", pair=xpair, source="web"))
        assert not read(client, "changes", **xpair)["items"]
        q = {"platform": "zhihu", "topicId": "zhihu_question_128"}
        push(client, post("zhihu_answer_23", q["topicId"]), post("xiaohongshu_note_a"))
        follow(client, pair=q, target="zhihu_answer_23")
        state = read(client, "focus", platform="zhihu", platformId="zhihu_answer_23")["item"]
        assert state["topicId"] == q["topicId"] and state["platformId"] == "zhihu_answer_23"
        assert read(client, scope="followed", size=1, page=0)["total"] == 2
        assert read(client, scope="followed", size=1, page=1)["items"][0] != read(client, size=1)["items"][0]
        note = {"platform": "xiaohongshu", "topicId": "xiaohongshu_note_a"}
        send(client, visit("xiaohongshu_note_a", pair=note))
        assert follow(client, pair=note)["stored"]


def test_queued_follow_uses_first_arrival_not_last_capture_or_sync_order(tmp_path, monkeypatch):
    with opened(tmp_path) as (client, _ctx):
        monkeypatch.setattr("app.db.archive_db._now_ms", lambda: STAMP - 100)
        push(client, post())
        monkeypatch.setattr("app.db.archive_db._now_ms", lambda: STAMP + 100)
        push(client, post(ts=STAMP + 120), post(TARGET, TOPIC, ts=STAMP + 140, published=STAMP - 200))
        # Wi-Fi reconnect uploaded the data before the deferred follow command.
        response = client.put(LIB + "focus", json=dict(**PAIR, state="followed", changedAt=STAMP, offline=True))
        assert response.json()["item"]["lateCount"] == 1
        assert [v["platformId"] for v in read(client, "changes", **PAIR)["items"]] == [TARGET]
        # Repeating the same state while online cannot consume the unseen reply.
        assert follow(client, at=STAMP + 150)["lateCount"] == 1
        assert read(client, scope="repeated")["total"] == 0


def test_read_only_lists_do_not_disclose_hidden_record_text(tmp_path):
    with opened(tmp_path) as (client, ctx):
        follow(client)
        push(client, post(TARGET, TOPIC, text="old retained evidence"))
        # Simulate an older, readable archived item with a source-side notice.
        ctx.archive_db.write(
            lambda c: (
                c.execute(
                    "UPDATE records SET extra_metadata=? WHERE platform_id=?",
                    (json.dumps({"archive_visibility": "deleted"}), TARGET),
                ).rowcount
            )
        )
        with ctx.library.reader() as c:
            assert c.execute("PRAGMA query_only").fetchone()[0] == 1
            topic = activity.focus_list(c)["items"][0]
            changes = activity.topic_changes(c, platform=S1, topic_id=TOPIC)
            assert topic["visibility"] == changes["items"][0]["visibility"] == "deleted"
            assert "retained evidence" not in str([topic, changes])
            assert c.total_changes == 0
        assert read(client, "changes", **PAIR)["items"][0]["excerpt"] == "old retained evidence"


def test_continuous_overnight_session_is_not_an_extra_active_day(tmp_path, monkeypatch):
    day = 20000 * activity.DAY - activity.ZONE
    monkeypatch.setattr(activity.time, "time", lambda: (day + 2 * activity.DAY) / 1000)
    with opened(tmp_path) as (client, _ctx):
        send(client, *[visit(at=day + n * 60000) for n in (-130, -90, -10, 5)])
        row = read(client, "focus", **PAIR)["item"]
        assert (row["sessions"], row["days"]) == (3, 1)
        assert not read(client, scope="repeated")["items"]
        send(client, visit(at=day + 35 * 60000))
        assert read(client, scope="repeated")["items"][0]["days"] == 2
