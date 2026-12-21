"""Synthetic archive round trips. No device, real archive, or upstream site involved."""

import sqlite3

from app.services.library_index import LibraryIndex
from tests import test_discussion_topology as topology
from tests.test_discussion_topology import get, ids, push, rec, stamp

appdata = topology.appdata


def detail(client, key):
    response = client.get("/api/v1/records/by-identity", params={"platform": key.split("_")[0], "platform_id": key})
    assert response.status_code == 200, response.text
    return response.json()


def search(client, **kw):
    response = client.post(
        "/api/v1/search", json={"query": "存档内容", "sources": ["TEXT_EXACT"], "includeThreadContext": True, **kw}
    )
    assert response.status_code == 200, response.text
    return response.json()["results"]


def test_bili_root_reply_and_late_parent(appdata):
    client, container = appdata
    video = "bilibili_video_12"
    a, b, c, d = [f"bilibili_comment_1_12_{i}" for i in (11, 12, 13, 14)]
    push(client, [rec(c, b, meta={"root": "11", "parent": "12", "like": 5}, ts=stamp + 3)])
    data = get(client, c)
    assert data["partial"] and not data["topic"]["record"]
    assert data["topic"]["platformId"] == video
    assert data["branch"]["platformId"] == a and data["branch"]["state"] == "missing"
    assert data["target"]["parentId"] == b and data["target"]["voteCount"] == 5
    assert ids(data) == [c]
    push(
        client,
        [
            rec(video, title="合成视频"),
            rec(a, video, meta={"root": "0", "parent": "0"}, ts=stamp + 1),
            rec(d, video, ts=stamp + 4),
            rec("bilibili_comment_1_120_11", a),
        ],
    )
    data = get(client, c)
    assert data["partial"] and data["target"]["parentId"] == b
    assert data["branch"]["platformId"] == a
    assert ids(data) == [a, d]
    assert get(client, c, locate=c, size=1)["targetIndex"] == 0
    assert ids(get(client, a, "replies")) == [c]
    assert data["topic"]["record"]["title"] == "合成视频"
    record_id = data["target"]["record"]["id"]
    thread = client.get(f"/api/v1/library/thread/{record_id}").json()
    assert thread["partial"] and not thread["ancestors"]
    assert next(r for r in thread["items"] if r["platformId"] == c)["parentRecordId"] is None
    push(client, [rec(b, a, meta={"parent": 11, "root": 11}, ts=stamp + 2)])
    data = get(client, c, "all", brief=True, locate=c, size=2)
    assert not data["partial"] and data["page"] == 1
    assert data["previousId"] == b and data["nextId"] == d
    assert [n["platformId"] for n in data["ancestors"]] == [a, b]
    assert data["branch"]["replyCount"] == 2
    thread = client.get(f"/api/v1/library/thread/{record_id}").json()
    assert not thread["partial"] and [r["platformId"] for r in thread["ancestors"]] == [a, b]
    assert next(r for r in thread["items"] if r["platformId"] == c)["parentRecordId"] == thread["ancestors"][-1]["id"]
    assert ids(get(client, b, "replies")) == [c]
    assert ids(get(client, video, "replies")) == [a, b, c, d]
    assert ids(get(client, video, "members", sinceMillis=stamp + 1)) == [d]
    assert ids(get(client, video, "all", sinceMillis=stamp + 1)) == [b, c, d]
    context = next(r["context"] for r in search(client) if r["record"]["platformId"] == c)
    assert context["threadId"] == video and context["topicId"] == video
    assert context["parentId"] == b and context["branchId"] == a and not context["partial"]
    assert {r["platformId"] for r in detail(client, video)["comments"]} == {a, b, c, d}
    container.archive_db.write(lambda con: con.execute("DELETE FROM records WHERE platform_id=?", (a,)))
    after = get(client, c)
    assert after["partial"] and after["branch"]["state"] == "missing"
    assert ids(after) == [b, d]
    container.archive_db.write(lambda con: con.execute("DELETE FROM records WHERE platform_id=?", (video,)))
    assert [node["platformId"] for node in get(client, c)["ancestors"]] == [b]


def test_bili_oid_scoped_by_type(appdata):
    client, _ = appdata
    push(
        client,
        [
            rec("bilibili_video_700"),
            rec("bilibili_opus_11_700", meta={"opus_id": "99"}),
            rec("bilibili_opus_17_700", meta={"opus_id": "101"}),
            rec("bilibili_comment_1_700_4"),
            rec("bilibili_comment_11_700_4"),
            rec("bilibili_comment_17_700_4"),
            rec("bilibili_comment_11_700_5", "bilibili_comment_17_700_4", meta={"parent": 4, "root": 4}),
            rec("bilibili_comment_11_700_6", meta={"topic_type": 17, "topic_id": 700}),
        ],
    )
    for kind in (1, 11, 17):
        post = "bilibili_video_700" if kind == 1 else f"bilibili_opus_{kind}_700"
        reply = f"bilibili_comment_{kind}_700_4"
        assert ids(get(client, post)) == [reply]
        assert get(client, reply)["topic"]["platformId"] == post
        assert [r["platformId"] for r in detail(client, post)["comments"]] == [reply]


def test_x_dual_role_parent_and_search_context(appdata):
    client, app = appdata
    root, child, leaf = ["twitter_status_" + str(i) for i in (1, 2, 3)]
    push(
        client,
        [
            rec("twitter_tweet_1", author="同作者", meta={"conversation_id": "1"}),
            rec("twitter_comment_2", "twitter_tweet_1", author="同作者", meta={"conversation_id": "1"}, ts=stamp + 1),
            rec("twitter_comment_3", "twitter_comment_2", author="其他人", ts=stamp + 3),
            rec("twitter_tweet_8", author="同作者", meta={"quoted_status_id": "twitter_tweet_1"}),
        ],
    )
    before = get(client, leaf)
    assert ids(before) == [root, child, leaf]
    assert before["ancestors"][0]["platformId"] == child
    old_id = before["ancestors"][0]["record"]["id"]
    push(client, [rec("twitter_tweet_2", body="存档内容更新", author="同作者", ts=stamp + 2)])
    for key in ("twitter_tweet_2", "twitter_comment_2", child):
        data = get(client, key, locate="twitter_comment_2", size=1)
        assert data["topic"]["platformId"] == root and data["topic"]["memberCount"] == 3
        assert data["page"] == 1 and data["previousId"] == root and data["nextId"] == leaf
        assert ids(data) == [child]
        assert not data["partial"] and data["target"]["parentId"] == root
        assert data["target"]["record"]["platformId"] == "twitter_tweet_2"
        assert data["target"]["record"]["content"] == "存档内容更新"
        assert data["target"]["replyCount"] == 1
        assert ids(get(client, key, "replies")) == [leaf]
        full = detail(client, key)
        assert full["record"]["content"] == "存档内容更新" and full["record"]["parentId"] == "twitter_tweet_1"
        assert full["relatedParent"]["platformId"] == "twitter_tweet_1"
    assert ids(get(client, root, authorId="同作者")) == [root, child]
    assert ids(get(client, root, "replies")) == [child, leaf]
    assert ids(get(client, root, "all", sinceMillis=stamp + 1)) == [child, leaf]
    assert len(detail(client, root)["comments"]) == 2
    hits = {hit["record"]["platformId"]: hit["context"] for hit in search(client)}
    for key in ("twitter_tweet_2", "twitter_comment_2", "twitter_comment_3"):
        ctx = hits[key]
        assert ctx["platformId"] == key and ctx["threadId"] == root and ctx["topicId"] == root
        assert ctx["branchId"] == root and not ctx["partial"]
    assert hits["twitter_tweet_2"]["parentId"] == root
    grouped = search(client, groupTopics=True)
    discussion = next(hit["thread"] for hit in grouped if hit["thread"]["topicId"] == root)
    assert len(discussion["matches"]) == 3
    thread = client.get(f"/api/v1/library/thread/{old_id}").json()
    assert thread["total"] == 2 and thread["target"] == thread["items"][0]["id"]
    assert thread["target"] != old_id
    # Mere revisits can switch the current role without altering any body.
    push(
        client,
        [rec("twitter_comment_2", "twitter_tweet_1", author="同作者", meta={"conversation_id": "1"}, ts=stamp + 5)],
    )
    assert get(client, child)["target"]["record"]["id"] == old_id
    push(client, [rec("twitter_tweet_2", body="存档内容更新", author="同作者", ts=stamp + 6)])
    assert get(client, child)["target"]["record"]["id"] != old_id
    app.archive_db.write(lambda c: c.execute("DELETE FROM records WHERE platform_id='twitter_tweet_2'"))
    assert get(client, child)["target"]["record"]["id"] == old_id
    # No publish timestamp in this fixture. The revisited copy therefore sorts
    # after the leaf by capture time without changing the parent relation.
    assert ids(get(client, leaf)) == [root, leaf, child]
    assert get(client, leaf)["target"]["parentId"] == child


def test_x_declared_and_fragmentary_chains(appdata):
    client, _ = appdata
    push(
        client,
        [
            rec("twitter_comment_13", "twitter_comment_12", author="同作者", meta={"conversation_id": "10"}),
            rec("twitter_comment_14", "twitter_tweet_13", author="同作者"),
            rec("twitter_comment_15", "twitter_comment_888", author="同作者"),
            rec("twitter_tweet_16", author="同作者", meta={"quoted_status_id": "twitter_tweet_10"}),
            rec("twitter_comment_17", "twitter_comment_18"),
            rec("twitter_comment_18", "twitter_comment_17"),
        ],
    )
    root, middle, child, leaf = ["twitter_status_" + str(i) for i in (10, 12, 13, 14)]
    data = get(client, leaf)
    assert data["topic"]["platformId"] == root and not data["topic"]["record"]
    assert data["partial"] and ids(data) == [child, leaf]
    assert get(client, "twitter_comment_17")["partial"]
    assert get(client, "twitter_comment_17", "replies")["total"] <= 1
    push(client, [rec("twitter_tweet_10", author="同作者", ts=stamp - 2)])
    assert ids(get(client, root)) == [root, child, leaf]
    assert get(client, child)["partial"]
    assert not ids(get(client, root, "replies"))
    push(client, [rec("twitter_tweet_12", meta={"in_reply_to_status_id": "10"}, ts=stamp - 1)])
    assert ids(get(client, root)) == [root, middle, child, leaf]
    assert ids(get(client, middle, "replies")) == [child, leaf]
    assert not get(client, leaf)["partial"]


def test_x_author_paging_and_projection_upgrade(appdata):
    client, app = appdata
    push(
        client,
        [
            rec("twitter_tweet_301", author="同作者", ts=stamp - 1),
            *[
                rec(
                    f"twitter_comment_{i}",
                    f"twitter_comment_{i - 1}",
                    author="同作者" if i % 2 else "旁人",
                    ts=stamp + i,
                )
                for i in range(302, 393)
            ],
            rec("zhihu_question_13"),
            rec("zhihu_answer_14", "zhihu_question_13"),
        ],
    )
    data = get(client, "twitter_comment_389", locate="twitter_tweet_389", size=40, authorId="同作者", brief=True)
    assert data["total"] == 46 and data["page"] == 1 and data["targetIndex"] == 44
    assert data["previousId"] == "twitter_status_387" and data["nextId"] == "twitter_status_391"
    assert len(data["ancestors"]) == 64
    with sqlite3.connect(app.library.path) as c:
        c.execute("UPDATE meta SET v=1 WHERE k='topology'")
        c.execute("DROP TABLE social_nodes")
        c.execute("UPDATE topic_members SET topic='' WHERE platform='twitter'")
        c.execute("UPDATE docs SET root=0 WHERE platform='twitter'")
        original = c.execute("SELECT * FROM topic_members WHERE platform='zhihu'").fetchall()
    app.library = LibraryIndex(app.paths)
    after = get(client, "twitter_comment_389", locate="twitter_comment_389", size=40, authorId="同作者", brief=True)
    assert after == data
    with sqlite3.connect(app.library.path) as c:
        assert c.execute("SELECT * FROM topic_members WHERE platform='zhihu'").fetchall() == original
        assert c.execute("SELECT v FROM meta WHERE k='topology'").fetchone() == (2,)
        assert c.execute("SELECT count(*) FROM graph_dirty").fetchone() == (0,)
