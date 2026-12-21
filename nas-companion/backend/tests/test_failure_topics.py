"""Topic-scoped media repair against the real SQLite projections, using invented records."""

from fastapi.testclient import TestClient

from tests import test_library_120 as harness
from tests.test_discussion_topology import push, rec

library = harness.library
URL = "/api/v1/library/failures"
TOPIC = {"platform": "stage1st", "topicId": "stage1st_post_7"}


def page(client, **params):
    result = client.get(URL, params=params)
    assert result.status_code == 200, result.text
    return result.json()


def images(*names):
    return "".join(f'<img src="https://img.stage1st.com/{name}.png">' for name in names)


def seed(client, app):
    push(
        client,
        [
            rec("stage1st_post_7", title="讨论一"),
            rec("stage1st_comment_7_22", "stage1st_post_7", body=images("shared", "forbidden"), meta={"floor": 4}),
            rec(
                "stage1st_comment_7_44",
                "stage1st_comment_7_22",
                body=images("shared", "waiting", "gone"),
                meta={"floor": 8},
            ),
            rec("stage1st_comment_8_22", "stage1st_post_8", body=images("shared"), meta={"floor": 3}),
            rec("zhihu_answer_42", "zhihu_question_10", body=images("shared", "unrelated")),
        ],
    )

    def update(c):
        entries = {row[1].split("/")[-1].split(".")[0]: row[0] for row in c.execute("SELECT id,url FROM media_map")}
        for name, state, error in [
            ("shared", "FAILED", "DNS 解析失败 https://secret.invalid/403.png"),
            ("forbidden", "GONE", "需登录 (HTTP 403, img.stage1st.com)"),
            ("gone", "GONE", "HTTP 404"),
            ("unrelated", "FAILED", "HTTP 4030"),
        ]:
            c.execute("UPDATE media_map SET status=?,last_error=? WHERE id=?", (state, error, entries[name]))
        return entries

    return app.archive_db.write(update)


def test_topic_rollup_and_scoped_sources(library):
    client, app = library
    ids = seed(client, app)
    groups = page(client, group="topic")
    assert groups["total"] == 3
    first, second, other = groups["items"]
    assert first["topicId"] == TOPIC["topicId"] and first["title"] == "讨论一" and first["recordId"]
    assert (first["imageCount"], first["recordCount"], first["floorCount"]) == (4, 2, 2)
    assert (first["deniedCount"], first["temporaryCount"], first["pendingCount"], first["goneCount"]) == (1, 1, 1, 1)
    assert second["topicId"] == "stage1st_post_8" and second["recordId"] is None
    assert other["topicId"] == "zhihu_question_10" and other["temporaryCount"] == 2
    assert page(client, group="topic", reason="denied")["total"] == 1
    assert page(client, group="topic", host="unknown.example")["total"] == 0
    assert page(client, group="topic", state="FAILED", platform="stage1st")["total"] == 2
    sources = page(client, **TOPIC, group="record")["items"]
    assert [r["floor"] for r in sources] == [4, 8]
    assert [r["imageCount"] for r in sources] == [2, 3]
    assert page(client, **TOPIC, group="record", mediaId=ids["shared"])["total"] == 2
    assert page(client, **TOPIC, group="record", mediaId=ids["forbidden"])["items"][0]["floor"] == 4
    files = page(client, **TOPIC)
    assert files["total"] == 4 and "secret.invalid" not in str(files)
    shared = next(v for v in files["items"] if v["id"] == ids["shared"])
    assert "url" not in shared and shared["reason"] == "temporary"
    assert {src["floor"] for src in shared["sources"]} == {4, 8}
    assert page(client, **TOPIC, recordId=sources[1]["recordId"])["total"] == 3
    assert page(client, **TOPIC, reason="denied")["items"][0]["id"] == ids["forbidden"]
    assert page(client, platform="zhihu", topicId=TOPIC["topicId"])["total"] == 0
    assert client.get(URL, params={"topicId": TOPIC["topicId"]}).status_code == 422
    assert client.get(URL, params={"group": "record"}).status_code == 422
    assert client.get(URL, params={"mediaId": ids["shared"]}).status_code == 422
    assert (
        client.post(f"/api/v1/library/repair/{ids['forbidden']}?confirm=true", content=harness.image()).status_code
        == 200
    )
    assert not page(client, group="topic", reason="denied")["items"]
    assert page(client, **TOPIC)["total"] == 3


def test_bulk_skips_denials_but_manual_retry_is_explicit(library):
    client, app = library
    ids = seed(client, app)
    blocked = ids["forbidden"]
    resp = client.post(URL + "/retry", json={"ids": [blocked, ids["shared"], ids["unrelated"]]})
    assert resp.json() == {"queued": 2, "skippedDenied": 1}
    assert client.post(URL + "/retry", json={"ids": [blocked], "bulk": True}).json()["queued"] == 0
    assert page(client, reason="denied")["items"][0]["status"] == "GONE"
    assert client.post(URL + "/retry", json={"ids": [blocked]}).json()["queued"] == 1
    assert page(client, reason="denied")["items"][0]["status"] == "PENDING"
    token = client.post("/api/v1/auth/tokens", json={"name": "synthetic"}).json()["token"]
    with TestClient(client.app) as mobile:
        headers = {"Authorization": "Bearer " + token}
        assert mobile.get(URL, params={"group": "topic"}, headers=headers).status_code == 403
        assert mobile.post(URL + "/retry", json={"ids": [blocked]}, headers=headers).status_code == 403


def test_topic_record_and_image_pages_remain_bounded(library):
    client, _ = library
    push(
        client,
        [
            *[rec(f"stage1st_comment_7_{i}", body=images("shared", str(i)), meta={"floor": i}) for i in range(1, 39)],
            *[rec(f"stage1st_comment_{i}_1", body=images("shared"), meta={"floor": 2}) for i in range(11, 42)],
        ],
    )
    topics = page(client, group="topic")
    assert topics["total"] == 32 and len(topics["items"]) == 30
    assert len(page(client, group="topic", page=1)["items"]) == 2
    assert page(client, group="topic", page=2) == {"total": 32, "size": 30, "items": []}
    floors = page(client, group="record", page=1, **TOPIC)
    assert floors["total"] == 38 and [r["floor"] for r in floors["items"]] == list(range(31, 39))
    assert page(client, page=1, **TOPIC)["total"] == 39
    shared = page(client, host="shared", **TOPIC)["items"][0]
    assert shared["sourceCount"] == 38 and len(shared["sources"]) == 12
    assert page(client, **TOPIC, group="record", mediaId=shared["id"], page=1)["total"] == 38
