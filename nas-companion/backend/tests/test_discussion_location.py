"""Location, page boundaries and reference-only entries in the discussion directory."""

import sqlite3

from app.api.discussion import _listing
from tests import test_discussion_topology as topology
from tests.test_discussion_topology import get, ids, push, rec, stamp

appdata = topology.appdata
TOPIC = "stage1st_post_47"


def comment(i):
    return f"stage1st_comment_47_{i}"


def test_s1_locate_keeps_ties_and_cross_page_neighbors(appdata):
    client, _ = appdata
    a, b, c, d, e, f, g = map(comment, range(1, 8))

    def reply(key, floor, published, captured, votes):
        row = rec(key, TOPIC, ts=stamp + captured, meta={"floor": floor, "vote_good": votes})
        return dict(row, publishTime=stamp + published if published else 0)

    push(
        client,
        [
            rec(TOPIC),
            reply(a, 3, 4, 8, 1),
            reply(b, 2, 5, 7, 9),
            reply(c, 2, 5, 7, 9),
            reply(d, None, 2, 6, 9),
            reply(e, 3, 0, 8, 1),
            reply(f, 2, 3, 2, 100),
            reply(g, 2, 3, 3, 100),
        ],
    )
    for sort, expected in {
        "default": [f, g, b, c, a, e, d],
        "publish_desc": [e, b, c, a, f, g, d],
        "capture_desc": [a, e, b, c, d, g, f],
        "votes": [f, g, b, c, d, e, a],
    }.items():
        directory = get(client, a, sort=sort)
        assert ids(directory) == expected
        for index in (0, 1, 2, 6):
            result = get(client, a, sort=sort, page=99, size=2, locate=expected[index])
            start = index // 2 * 2
            assert result["items"] == directory["items"][start : start + 2]
            assert (result["total"], result["page"], result["targetIndex"]) == (7, index // 2, index)
            assert result["previousId"] == (expected[index - 1] if index else None)
            assert result["nextId"] == (expected[index + 1] if index + 1 < len(expected) else None)


def test_s1_floor_and_filtered_resume_with_missing_target(appdata):
    client, _ = appdata
    a, b, c, d, e, f = map(comment, range(1, 7))
    floor = {"floor": 8}
    push(
        client,
        [
            rec(TOPIC),
            rec(a, TOPIC, ts=stamp, author="甲", title="needle", meta=floor),
            rec(b, TOPIC, ts=stamp + 1, author="甲", title="NEEDLE", meta=floor),
            rec(c, TOPIC, ts=stamp + 2, author="甲", body="needle", meta=floor),
            dict(rec(d, TOPIC, ts=stamp + 3, author="甲", meta=floor), authorName="Needle"),
            rec(e, TOPIC, ts=stamp + 4, author="乙", body="needle", meta=floor),
            rec(f, TOPIC, ts=stamp + 5, author="甲", body="needle"),
            rec("stage1st_comment_48_1", "stage1st_post_48", ts=stamp + 6, author="甲", body="needle", meta=floor),
        ],
    )
    filters = {"query": "  neEdle  ", "authorId": "甲", "sinceMillis": stamp, "floor": 8, "size": 1}
    assert ids(get(client, a, floor=8)) == [a, b, c, d, e]
    located = get(client, c, locate=c, **filters)
    assert ids(located) == [c]
    assert (located["total"], located["page"], located["targetIndex"]) == (3, 1, 1)
    assert (located["previousId"], located["nextId"]) == (b, d)
    for target, page, expected in ((a, 1, [c]), (f, 3, []), (comment(777), 99, [])):
        result = get(client, a, locate=target, page=page, **filters)
        assert ids(result) == expected
        assert (result["total"], result["page"]) == (3, page)
        assert result["targetIndex"] is result["previousId"] is result["nextId"] is None
    empty = get(client, a, locate=f, floor=0, page=4)
    assert (empty["items"], empty["total"], empty["page"], empty["targetIndex"]) == ([], 0, 4, None)


def test_s1_long_topic_reads_only_a_page_and_neighbors_into_python(appdata):
    client, container = appdata
    push(client, [rec(comment(i), TOPIC, meta={"floor": i}) for i in range(1, 302)])
    size, target = 7, comment(141)
    with container.library.reader() as con:
        returned = 0

        def count_rows(cursor, row):
            nonlocal returned
            returned += 1
            return sqlite3.Row(cursor, row)

        con.row_factory = count_rows
        rows, total, page, index, prev, following = _listing(
            con, "stage1st", TOPIC, TOPIC, "comment", None, "members", "default", "", "", None, 0, size, target, None
        )
    assert [row["key"] for row in rows] == [comment(i) for i in range(141, 148)]
    assert (total, page, index, prev, following) == (301, 20, 140, comment(140), comment(142))
    assert returned <= 2 * size + 2


def test_reference_only_entries_keep_their_navigation_rules(appdata):
    client, _ = appdata
    a, missing, b, source = map(comment, range(1, 5))
    question = "zhihu_question_21"
    push(
        client,
        [
            rec(a, TOPIC),
            rec(b, TOPIC),
            rec(source, TOPIC, meta={"reference_ids": [a, missing, b, "stage1st_comment_48_1"]}),
            rec(question, meta={"answer_refs": [{"id": 1}, {"id": 2, "voteup_count": 2}]}),
        ],
    )
    refs = get(client, source, "references", locate=missing, size=1)
    assert ids(refs) == [missing] and refs["items"][0]["state"] == "missing"
    assert (refs["total"], refs["targetIndex"], refs["previousId"], refs["nextId"]) == (3, 1, a, b)
    assert get(client, source, "references", locate=a)["nextId"] is None
    summary = get(client, question, locate="zhihu_answer_1", size=1)
    assert ids(summary) == ["zhihu_answer_1"] and summary["items"][0]["state"] == "summary"
    assert (summary["total"], summary["page"], summary["targetIndex"]) == (2, 1, 1)
    assert summary["previousId"] is summary["nextId"] is None
