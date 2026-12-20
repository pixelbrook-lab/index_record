import json
import sqlite3

import pytest
from fastapi.testclient import TestClient

from app.main import create_app
from app.services.library_index import LibraryIndex

U = "/api/v1/library/topic"
stamp = 1797600000000


@pytest.fixture
def appdata(tmp_path):
    app = create_app(data_dir=tmp_path / "data", start_workers=False)
    with TestClient(app) as client:
        assert client.get(U, params={"platform": "zhihu", "platformId": "zhihu_question_1"}).status_code == 401
        client.post("/api/v1/auth/setup", json={"password": "Example#OnlyForTests8"}).raise_for_status()
        assert client.get("/api/v1/capabilities").json()["discussionTopology"] == 1
        yield client, app.state.container


def rec(key, parent="", *, title="", body="存档内容", kind=None, ts=stamp, src="", author="", meta=None):
    platform, typ, *_ = key.split("_")
    return {
        "platform": platform,
        "recordType": kind or typ,
        "platformId": key,
        "parentId": parent,
        "title": title,
        "content": body,
        "authorName": author,
        "authorId": author,
        "sourceUrl": src,
        "contentFormat": "html",
        "extraMetadata": json.dumps(meta or {}),
        "captureTime": ts,
    }


def push(client, records):
    r = client.post("/api/v1/sync/push", json={"records": records})
    assert r.status_code == 200, r.text
    assert r.json()["recordsRejected"] == []


def get(client, key, view="members", **kw):
    r = client.get(U, params=dict(platform=key.split("_")[0], platformId=key, view=view, **kw))
    assert r.status_code == 200, r.text
    return r.json()


def ids(data):
    return [obj["platformId"] for obj in data["items"]]


def test_zhihu_missing_page_and_late_summaries(appdata):
    client, container = appdata
    q = "zhihu_question_1"
    a, b, c, s = "zhihu_answer_1", "zhihu_answer_2", "zhihu_answer_3", "zhihu_answer_4"
    push(
        client,
        [
            rec(a, q, title="问题", author="甲", meta={"voteup_count": 3}),
            rec(b, title="问题（改题）", meta={"question_id": 1, "voteup_count": 12}, ts=stamp + 1, author="乙"),
            rec("zhihu_comment_1", a),
            rec("zhihu_comment_2", "zhihu_comment_1"),
            rec("zhihu_comment_3", b),
            rec(c, "zhihu_question_2", title="问题"),
        ],
    )
    directory = get(client, "zhihu_comment_2")
    assert directory["topic"]["record"] is None
    assert directory["topic"]["title"] == "问题（改题）"
    assert directory["branch"]["platformId"] == a
    assert ids(directory) == [b, a]
    assert directory["items"][1]["replyCount"] == 2
    assert directory["items"][1]["record"]["content"] == "存档内容"
    assert ids(get(client, q, brief="true", authorId="甲")) == [a]
    assert ids(get(client, b, "replies")) == ["zhihu_comment_3"]
    assert ids(get(client, a, "replies")) == ["zhihu_comment_1", "zhihu_comment_2"]
    assert ids(get(client, "zhihu_comment_1", "replies")) == ["zhihu_comment_2"]
    push(
        client,
        [
            rec(
                q,
                title="原始问题",
                body="问题说明",
                meta={
                    "answer_refs": [
                        {"id": "2"},
                        {"id": "3"},
                        {"id": "4", "author": {"name": "丙", "id": "3"}, "excerpt": "<b>只有摘要</b>"},
                    ]
                },
            ),
            rec("zhihu_comment_4", q),
        ],
    )
    data = get(client, q, brief=True)
    assert ids(data) == [b, a, s]
    assert data["topic"]["title"] == "原始问题"
    assert data["topic"]["hasDescription"] and data["topic"]["description"] == "问题说明"
    assert data["topic"]["memberCount"] == 2 and data["topic"]["summaryCount"] == 1
    assert data["items"][1]["record"]["content"] == ""
    assert data["items"][-1]["state"] == "summary" and data["items"][-1]["record"] is None
    assert data["items"][-1]["excerpt"] == "只有摘要"
    assert ids(get(client, q, query="摘要")) == [s]
    assert get(client, s)["target"]["state"] == "summary"
    assert get(client, q, "replies")["total"] == 1
    assert ids(get(client, q, "all", query="乙")) == [b]
    raw = client.get("/api/v1/records/" + str(data["topic"]["record"]["id"])).json()
    assert raw["commentsCount"] == 1
    assert raw["commentTree"][0]["platformId"] == "zhihu_comment_4"
    push(client, [rec(s, body="新来正文")])
    data = get(client, q)
    assert data["topic"]["memberCount"] == 3 and data["topic"]["summaryCount"] == 0
    assert {row["state"] for row in data["items"]} == {"stored"}
    # A change to metadata alone removes the reference and adds a different one.
    container.archive_db.write(
        lambda con: con.execute(
            "UPDATE records SET extra_metadata=? WHERE platform_id=?", (json.dumps({"answer_refs": [{"id": 5}]}), q)
        )
    )
    assert ids(get(client, q)) == [b, a, "zhihu_answer_5"]
    assert get(client, s)["topic"]["platformId"] == s


def test_group_by_topic_preserves_answer_boundaries(appdata):
    client, _container = appdata
    push(
        client,
        [
            rec("zhihu_answer_1", "zhihu_question_66"),
            rec("zhihu_answer_2", "zhihu_question_66"),
            rec("zhihu_comment_2", "zhihu_answer_2"),
            rec("zhihu_answer_3", "zhihu_question_65"),
        ],
    )

    def search(**kw):
        return client.post("/api/v1/search", json={"query": "存档内容", "sources": ["TEXT_EXACT"], **kw}).json()

    assert search()["total"] == 4
    assert search(groupThreads=True)["total"] == 3
    grouped = search(groupTopics=True)
    assert grouped["total"] == 2
    record = next(hit["thread"] for hit in grouped["results"] if hit["thread"]["topicId"] == "zhihu_question_66")
    assert not record["rooted"]
    assert {item["platformId"] for item in record["matches"]} == {
        "zhihu_answer_1",
        "zhihu_answer_2",
        "zhihu_comment_2",
    }


def test_stage1st_html_quotes_are_not_replies(appdata):
    client, container = appdata
    t = "stage1st_post_7"
    a, b, c, d = [f"stage1st_comment_7_{i}" for i in range(1, 5)]
    html = """<a href="?goto=findpost&amp;ptid=7&amp;pid=50">outside</a>
    <blockquote><a href="https://bbs.saraba1st.com/2b/forum.php?mod=redirect&amp;goto=findpost&amp;pid=1&amp;ptid=7">一</a>
    <a href="?mod=redirect&amp;goto=findpost&amp;ptid=7&amp;pid=2">二</a>
    <a href="?mod=redirect&amp;goto=findpost&amp;ptid=8&amp;pid=12">跨主题</a>
    <a href="//example.org/?goto=findpost&amp;ptid=7&amp;pid=15">其他站</a>
    <a href="?mod=redirect&amp;goto=findpost&amp;ptid=7&amp;pid=3">自引</a></blockquote>"""
    push(
        client,
        [
            rec(t, author="楼主"),
            rec(a, t, meta={"floor": 2}),
            rec(c, a, body=html, meta={"floor": 4, "reference_ids": [a, d]}),
            rec(b, t, meta={"floor": 3}, author="楼主"),
        ],
    )
    data = get(client, c)
    assert ids(data) == [a, b, c]
    assert data["target"]["referenceIds"] == [a, b, d]
    assert data["target"]["parentId"] == t
    assert data["target"]["record"]["parentId"] == a
    assert data["items"][0]["backlinkCount"] == 1 and data["items"][0]["replyCount"] == 0
    assert get(client, c, "references")["items"][-1]["state"] == "missing"
    assert ids(get(client, a, "backlinks")) == [c]
    assert ids(get(client, t, authorId="楼主")) == [b]
    assert ids(get(client, c, floor=4)) == [c]
    assert get(client, c, locate=c, size=1)["page"] == 2
    push(client, [rec(d, t, meta={"floor": 5})])
    assert get(client, c, "references")["items"][-1]["state"] == "stored"
    container.archive_db.write(lambda con: con.execute("DELETE FROM records WHERE platform_id=?", (a,)))
    assert get(client, c, "references")["items"][0]["state"] == "missing"
    container.archive_db.write(lambda con: con.execute("DELETE FROM records WHERE platform_id=?", (t,)))
    no_root = get(client, c)
    assert no_root["partial"] and no_root["topic"]["record"] is None and ids(no_root) == [b, c, d]


def test_thread_membership_and_user_ids(appdata):
    client, _ = appdata
    t = "tieba_thread_23"
    push(
        client,
        [
            rec(t, kind="lou"),
            rec("tieba_post_99", t, kind="floor", meta={"floor": 2}),
            rec(
                "tieba_post_100",
                "tieba_post_99",
                kind="comment",
                meta={"thread_id": 23, "floor": 2, "reply_to_id": 101},
            ),
            rec("tieba_post_101", "tieba_post_99", kind="comment", meta={"thread_id": 23, "floor": 2}),
            rec("nga_post_2"),
            rec("nga_comment_4", "nga_comment_3", meta={"post_id": "nga_post_2", "lou": 6}),
        ],
    )
    data = get(client, "tieba_post_100")
    assert data["branch"]["platformId"] == "tieba_post_99"
    assert ids(data) == ["tieba_post_99"]
    assert data["target"]["parentId"] == "tieba_post_99"
    assert data["items"][0]["replyCount"] == 2
    assert ids(get(client, "tieba_post_99", "replies")) == ["tieba_post_100", "tieba_post_101"]
    nga = get(client, "nga_comment_4")
    assert nga["topic"]["platformId"] == "nga_post_2" and nga["partial"]
    assert nga["target"]["parentId"] == "nga_comment_3"
    push(client, [rec("nga_comment_3", "nga_post_2", meta={"lou": 5})])
    assert not get(client, "nga_comment_4")["partial"]
    assert ids(get(client, "nga_comment_3", "replies")) == ["nga_comment_4"]


def test_missing_zhihu_parent_and_reparented_deep_subtree(appdata):
    client, app = appdata
    records = [
        rec("zhihu_answer_1", "zhihu_question_4"),
        rec("zhihu_question_4"),
        rec("zhihu_answer_2", "zhihu_question_4"),
    ]
    records.extend(rec(f"zhihu_comment_{i}", f"zhihu_comment_{i - 1}", ts=stamp + i) for i in range(2, 40))
    records.append(
        rec("zhihu_comment_42", "zhihu_comment_0", src="https://api.zhihu.com/comment_v5/answers/2/root_comment")
    )
    push(client, records)
    assert get(client, "zhihu_comment_39")["partial"]
    assert get(client, "zhihu_comment_42")["partial"]
    assert ids(get(client, "zhihu_answer_2", "replies")) == ["zhihu_comment_42"]
    push(client, [rec("zhihu_comment_1", "zhihu_answer_1")])
    before = get(client, "zhihu_comment_39")
    assert len(before["ancestors"]) == 38 and not before["partial"]
    assert get(client, "zhihu_answer_1", "replies")["total"] == 39
    app.archive_db.write(
        lambda con: con.execute("UPDATE records SET parent_id='zhihu_answer_2' WHERE platform_id='zhihu_comment_1'")
    )
    assert get(client, "zhihu_comment_39")["branch"]["platformId"] == "zhihu_answer_2"
    assert not get(client, "zhihu_answer_1", "replies")["items"]
    app.archive_db.write(lambda con: con.execute("DELETE FROM records WHERE platform_id='zhihu_comment_12'"))
    assert get(client, "zhihu_comment_39")["partial"]
    assert get(client, "zhihu_answer_2", "replies")["total"] == 12


def test_existing_library_upgrade_and_cycles(appdata):
    client, app = appdata
    push(
        client,
        [
            rec("zhihu_answer_7", "zhihu_question_7"),
            rec("zhihu_comment_8", "zhihu_comment_9"),
            rec("zhihu_comment_9", "zhihu_comment_8"),
        ],
    )
    assert get(client, "zhihu_comment_8")["partial"]
    path = app.library.path
    with sqlite3.connect(path) as c:
        c.execute("DELETE FROM meta WHERE k='topology'")
        for table in ["topic_members", "record_edges", "answer_refs", "graph_dirty"]:
            c.execute("DROP TABLE " + table)
    app.library = LibraryIndex(app.paths)
    assert ids(get(client, "zhihu_question_7")) == ["zhihu_answer_7"]
    assert not get(client, "zhihu_comment_8", "replies")["total"] > 1
    assert client.get(U, params={"platform": "zhihu", "platformId": "zhihu_question_900"}).status_code == 404
    assert client.get(U, params={"platform": "zhihu", "platformId": "zhihu_answer_7", "size": 5000}).status_code == 422


def test_topic_token_rendering_neighbors_and_long_pages(appdata):
    client, _app = appdata
    token = client.post("/api/v1/auth/tokens", json={"name": "handset"}).json()["token"]
    q = "zhihu_question_23"
    answers = [
        rec(
            "zhihu_answer_" + str(i),
            q,
            ts=stamp + i,
            title="问题",
            body="<p>归档回答</p><script>alert(1)</script>",
            meta={"voteup_count": i},
        )
        for i in range(1, 64)
    ]
    push(client, answers)
    with TestClient(client.app) as remote:
        r = remote.get(
            U,
            params={
                "platform": "zhihu",
                "platformId": "zhihu_answer_34",
                "locate": "zhihu_answer_34",
                "size": 30,
                "brief": True,
                "renderTarget": True,
            },
            headers={"Authorization": "Bearer " + token},
        )
        assert r.status_code == 200, r.text
        data = r.json()
        assert data["targetIndex"] == 29 and data["page"] == 0
        assert data["nextId"] == "zhihu_answer_33" and data["previousId"] == "zhihu_answer_35"
        assert data["target"]["record"]["content"].startswith("<p>")
        assert "script" not in data["target"]["record"]["safeHtml"]
        assert all(not n["record"]["content"] for n in data["items"])
        found = set()
        for page in range(3):
            page_data = remote.get(
                U,
                params={"platform": "zhihu", "platformId": q, "size": 30, "brief": True, "page": page},
                headers={"Authorization": "Bearer " + token},
            ).json()
            assert page_data["total"] == 63
            assert not found.intersection(ids(page_data))
            found.update(ids(page_data))
        assert len(found) == 63


def test_orphan_and_conflicting_endpoints_do_not_mix_branches(appdata):
    client, _ = appdata
    q, a, b = "zhihu_question_101", "zhihu_answer_3", "zhihu_answer_4"
    push(
        client,
        [
            rec(q),
            rec(a, q),
            rec(b, q),
            rec("zhihu_comment_1", a),
            rec("zhihu_comment_2", "zhihu_comment_1", src="https://api.zhihu.com/comment_v5/answers/4/root_comment"),
            rec("zhihu_comment_3", "zhihu_comment_2"),
            rec(
                "zhihu_comment_4", "zhihu_comment_999", src="https://invalid.example/comment_v5/answers/3/root_comment"
            ),
            rec("zhihu_comment_5", "zhihu_comment_999", meta={"reply_root_comment_id": 1}),
        ],
    )
    assert set(ids(get(client, a, "replies"))) == {"zhihu_comment_1", "zhihu_comment_5"}
    assert ids(get(client, b, "replies")) == []
    assert ids(get(client, "zhihu_comment_2", "replies")) == ["zhihu_comment_3"]
    assert get(client, "zhihu_comment_2")["topic"]["record"] is None
    assert get(client, "zhihu_comment_3")["partial"]
    assert get(client, "zhihu_comment_4")["partial"]
    assert get(client, "zhihu_comment_5")["branch"]["platformId"] == a


def test_unrelated_graph_keys_not_reindexed_and_interrupted_work_resumes(appdata):
    client, app = appdata
    records = [rec("zhihu_answer_1", "zhihu_question_9"), rec("zhihu_answer_2", "zhihu_question_8")]
    records.extend(rec(f"zhihu_comment_{i}", "zhihu_answer_1") for i in range(1, 840))
    push(client, records)
    assert get(client, "zhihu_answer_1", "replies")["total"] == 839
    with sqlite3.connect(app.library.path) as conn:
        conn.executescript("""CREATE TABLE audit(id INTEGER);
        CREATE TRIGGER audit AFTER UPDATE ON topic_members BEGIN INSERT INTO audit(id) VALUES(new.id); END;""")
    app.archive_db.write(
        lambda c: c.execute("UPDATE records SET parent_id='zhihu_question_10' WHERE platform_id='zhihu_answer_1'")
    )

    # Stop after accepting a delta but before every affected descendant can be refreshed.
    class Stop:
        calls = 0

        def is_set(self):
            self.calls += 1
            return self.calls > 2

    app.library.stop_event = Stop()
    app.library.sync()
    with sqlite3.connect(app.library.path) as conn:
        assert conn.execute("SELECT count(*) FROM graph_dirty").fetchone()[0] > 0
    app.library = LibraryIndex(app.paths)
    assert get(client, "zhihu_comment_839")["topic"]["platformId"] == "zhihu_question_10"
    with sqlite3.connect(app.library.path) as conn:
        assert conn.execute("SELECT count(*) FROM graph_dirty").fetchone()[0] == 0
        assert conn.execute("SELECT count(*) FROM audit WHERE id=2").fetchone()[0] == 0


def test_s1_citations_not_misrepresented_in_legacy_details(appdata):
    client, _ = appdata
    root = "stage1st_post_4"
    one = "stage1st_comment_4_10"
    two = "stage1st_comment_4_11"
    push(client, [rec(root), rec(one, root), rec(two, one)])
    data = get(client, one)
    detail = client.get("/api/v1/records/" + str(data["target"]["record"]["id"])).json()
    assert detail["commentsCount"] == 0
    post = client.get("/api/v1/records/" + str(data["topic"]["record"]["id"])).json()
    assert len(post["commentTree"]) == 2
    old = client.get("/api/v1/records/by-identity", params={"platform": "stage1st", "platform_id": two}).json()
    assert old["relatedParent"]["platformId"] == root
    assert old["record"]["parentId"] == one
