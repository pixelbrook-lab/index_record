"""Synthetic archives only. Verify reachability, pagination and the archive boundary."""

import json
from uuid import uuid4

import pytest
from app.main import create_app
from app.services.discussion_branches import branch_page
from fastapi.testclient import TestClient

API = "/api/v1"
LIB = API + "/library"
ROOT = LIB + "/branches"
VIEW = ROOT + "/view"
START = 1_770_000_000_000
THREAD = "stage1st_post_21"
ANCHOR = "stage1st_comment_21_12"


def rec(
    key,
    parent="",
    *,
    body="正文",
    ts=START,
    published=START,
    author="B",
    refs=(),
    **extra,
):
    platform, kind, *_ = key.split("_")
    return {
        "platform": platform,
        "platformId": key,
        "parentId": parent,
        "recordType": kind,
        "authorId": author,
        "authorName": author,
        "captureTime": ts,
        "publishTime": published,
        "contentFormat": "html",
        "content": body,
        "extraMetadata": json.dumps(dict(extra, reference_ids=refs)),
    }


def snap(r):
    return {
        "platform": r["platform"],
        "identityId": r["platformId"],
        "captureTime": r["captureTime"],
        "key": f"{r['platformId']}-{r['captureTime']}",
        "recordJson": json.dumps(r),
    }


def push(client, *records):
    res = client.post(
        API + "/sync/push",
        json={"records": records, "snapshots": [snap(r) for r in records]},
    )
    res.raise_for_status()
    assert not res.json()["recordsRejected"] and not res.json()["snapshotsRejected"]


@pytest.fixture()
def archive(tmp_path, monkeypatch):
    monkeypatch.setattr("app.api.branch_routes._now", lambda: START)
    app = create_app(data_dir=tmp_path, start_workers=False)
    with TestClient(app) as client:
        assert client.get(ROOT).status_code == 401
        client.post(
            API + "/auth/setup", json={"password": "OnlyTestBranches-9755"}
        ).raise_for_status()
        identity = client.get(API + "/sync/identity").json()
        client.headers["X-Archive-Id"] = identity["archiveId"]
        client.headers["X-Archive-Min-Generation"] = str(identity["archiveGeneration"])
        yield client, app.state.container


def args(key):
    return {"platform": key.split("_")[0], "platformId": key}


def edit(client, key, enabled=True, at=0):
    return client.put(
        ROOT, json=dict(**args(key), followed=enabled, expectedFollowedAt=at)
    )


def view(client, key=ANCHOR, **kw):
    res = client.get(VIEW, params=dict(**args(key), **kw))
    assert res.status_code == 200, res.text
    assert res.headers["Cache-Control"] == "no-store"
    assert res.json()["archiveId"] == client.headers["X-Archive-Id"]
    return res.json()


def ids(data):
    return [r["platformId"] for r in data["items"]]


def test_track_quote_paths_once_without_reading_siblings(archive):
    client, ctx = archive
    head = "stage1st_comment_21_17"
    newer = "stage1st_comment_21_18"
    late = "stage1st_comment_21_19"
    sibling = "stage1st_comment_21_20"
    push(
        client,
        rec(THREAD, author="A"),
        rec(ANCHOR, THREAD, floor=12),
        rec(head, THREAD, refs=[ANCHOR]),
    )
    assert edit(client, ANCHOR).json()["followedAt"] == START
    push(
        client,
        rec(
            newer,
            THREAD,
            refs=[head, late],
            floor=18,
            author="A",
            ts=START + 600,
            body="测评" * 60,
        ),
        rec(
            late,
            THREAD,
            refs=[ANCHOR, newer],
            floor=19,
            ts=START + 300,
            published=START - 10,
            body='<a href="https://github.com/demo/xyz">说明</a><img src="https://example.org/images/1.png">',
        ),
        rec(sibling, THREAD, floor=20),
        rec("stage1st_comment_22_21", "stage1st_post_22", refs=[ANCHOR]),
        rec(ANCHOR, THREAD, ts=START + 450, floor=12, body="完整正文"),
    )
    assert (
        edit(client, ANCHOR).json()["followedAt"] == START
    )  # duplicate must not reset baseline
    state = view(client)
    assert ids(state) == [newer, late, head]
    assert state["summary"] == {
        "count": 3,
        "new": 1,
        "late": 1,
        "author": 1,
        "images": 1,
        "links": 1,
        "long": 1,
        "versions": 0,
        "anchorVersions": True,
    }
    assert (
        state["items"][0]["relation"] == "quote"
        and state["items"][0]["parentId"] == head
    )
    assert ids(view(client, mode="updates", page=1, size=1)) == [late]
    assert ids(view(client, mode="new")) == [newer]
    assert ids(view(client, mode="late")) == [late]
    assert (
        ids(view(client, filterBy="author"))
        == ids(view(client, filterBy="long"))
        == [newer]
    )
    assert (
        ids(view(client, filterBy="links"))
        == ids(view(client, filterBy="images"))
        == [late]
    )
    assert ids(view(client, filterBy="substantial")) == [newer, late]
    assert ids(view(client, scope="topic", filterBy="versions")) == [ANCHOR]
    assert sibling in ids(view(client, scope="topic"))
    assert ids(view(client, since=START + 400)) == [newer]
    assert view(client, page=99)["total"] == 3 and not view(client, page=99)["items"]
    row = client.get(ROOT).json()["items"][0]
    assert row["newCount"] == row["lateCount"] == 1
    assert (
        ctx.archive_db.read(
            lambda c: c.execute("SELECT count(*) FROM reading_visits").fetchone()[0]
        )
        == 0
    )
    visit = dict(
        **args(newer),
        topicId=THREAD,
        eventId=str(uuid4()),
        openedAt=START + 1000,
        source="android",
    )
    client.put(LIB + "/visits", json={"visits": [visit]}).raise_for_status()
    assert ids(view(client, mode="updates")) == [late]
    assert client.get(ROOT).json()["items"][0]["newCount"] == 0
    assert edit(client, ANCHOR, False, START + 1).status_code == 409
    edit(client, ANCHOR, False, START).raise_for_status()
    assert not client.get(ROOT).json()["items"] and not view(client)["followed"]


def test_answer_comments_never_include_other_answers(archive):
    client, _ = archive
    q, a, b, root, child, grandchild = (
        "zhihu_question_7",
        "zhihu_answer_9",
        "zhihu_answer_10",
        "zhihu_comment_1",
        "zhihu_comment_2",
        "zhihu_comment_3",
    )
    push(client, rec(q), rec(a, q, author="答主"), rec(b, q), rec(root, a))
    edit(client, root).raise_for_status()
    push(
        client,
        rec(child, root, author="答主"),
        rec(grandchild, child),
        rec("zhihu_comment_4", a),
        rec("zhihu_comment_5", b),
        rec("zhihu_comment_6", "zhihu_comment_99"),
    )
    assert set(ids(view(client, root, mode="updates"))) == {child, grandchild}
    assert ids(view(client, root, filterBy="author")) == [child]
    assert set(ids(view(client, a))) == {root, child, grandchild, "zhihu_comment_4"}
    assert view(client, root)["items"][0]["relation"] == "reply"
    assert "zhihu_comment_5" in ids(view(client, root, scope="topic"))


def test_stale_library_guard_and_missing_anchor(archive):
    client, _ = archive
    assert edit(client, ANCHOR).status_code == 404
    push(client, rec(THREAD), rec(ANCHOR, THREAD))
    client.headers["X-Archive-Id"] = str(uuid4())
    assert edit(client, ANCHOR).status_code == 409
    assert client.get(ROOT).status_code == 409
    del client.headers["X-Archive-Id"]
    assert edit(client, ANCHOR).status_code == 422
    assert (
        client.get(VIEW, params=dict(**args(ANCHOR), filterBy="arbitrary")).status_code
        == 422
    )
    assert client.get(ROOT).json()["total"] == 0


def test_nga_branch_redacts_hidden_text_for_reader(archive):
    client, ctx = archive
    root, target, other = "nga_post_72", "nga_comment_22", "nga_comment_23"
    push(
        client,
        rec(root),
        rec(target, root),
        rec(other, root, refs=[target], body="仅归档可读"),
    )
    ctx.archive_db.write(
        lambda c: c.execute(
            "UPDATE records SET extra_metadata=json_set(extra_metadata,'$.archive_visibility','deleted') "
            "WHERE platform_id=?",
            (other,),
        )
    )
    with ctx.library.reader() as c:
        c.execute("BEGIN")
        data = branch_page(c, platform="nga", platform_id=target)
        assert ids(data) == [other]
        assert "仅归档可读" not in str(data)
        assert not data["items"][0]["author"]
    assert view(client, target)["items"][0]["excerpt"] == "仅归档可读"


def test_branch_does_not_rescan_all_quoted_floors_on_each_step(archive):
    client, ctx = archive
    keys = ["stage1st_comment_21_" + str(i) for i in range(2000, 2512)]
    push(
        client,
        rec(THREAD),
        rec(ANCHOR, THREAD),
        *(
            rec(key, THREAD, refs=[keys[(i - 1) // 2] if i else ANCHOR], floor=i + 2)
            for i, key in enumerate(keys)
        ),
    )
    with ctx.library.reader() as c:
        c.execute("BEGIN")
        calls = 0

        def limit_work():
            nonlocal calls
            calls += 1
            return calls > 120

        # Use an instruction budget instead of a wall-clock assertion. A plan
        # starting at topic_directory or all platform edges costs millions here.
        c.set_progress_handler(limit_work, 10_000)
        try:
            data = branch_page(c, platform="stage1st", platform_id=ANCHOR, size=10)
        finally:
            c.set_progress_handler(None, 0)
        assert data["total"] == len(keys)
        assert len(data["items"]) == 10
