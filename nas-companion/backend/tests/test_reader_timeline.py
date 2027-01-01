"""MCP event ordering and query-cost checks on local synthetic archives only."""

import json

from app.services.reader_research import library_query
from test_mcp_reader import DATE, KEY, REF, TOPIC, call, issue, push

from app import reader_models as models

pytest_plugins = ("test_mcp_reader",)

MIDNIGHT = DATE - 8 * 3_600_000  # 2026-01-01 00:00 in the reader's timezone
DAY = {"start": "2026-01-01", "end": "2026-01-01"}


def test_aba_window_predecessors_interleaving_and_follow_scope(client):
    # The day begins with A again. A repeated at midnight is not a new version,
    # and the previous value for the topic's first in-window change is outside it.
    push(client, KEY, "A", MIDNIGHT - 1)
    push(client, TOPIC, "C", MIDNIGHT - 2)
    push(client, KEY, "A", MIDNIGHT)
    push(client, TOPIC, "D", MIDNIGHT + 1)
    push(client, KEY, "B", MIDNIGHT + 2)
    push(client, KEY, "A", MIDNIGHT + 3)
    push(client, KEY, "A", MIDNIGHT + 4)
    push(client, KEY, "next day", MIDNIGHT + 86_400_000)
    k = issue(client)["token"]
    items = call(client, k, "topic_timeline", **REF, **DAY)["items"]
    assert [(r["previous_excerpt"], r["excerpt"]) for r in items] == [
        ("C", "D"),
        ("A", "B"),
        ("B", "A"),
    ]
    all_versions = call(client, k, "topic_timeline", **REF)
    assert [r["excerpt"] for r in all_versions["items"] if r["platform_id"] == KEY] == [
        "A",
        "B",
        "A",
        "next day",
    ]
    assert all_versions["items"][0]["change"] == "first"
    assert not call(client, k, "archive_diff", **DAY)["items"]
    archive = client.get("/api/v1/sync/identity").json()
    client.put(
        "/api/v1/library/focus",
        headers={"X-Archive-Id": archive["archiveId"]},
        json={
            "platform": REF["platform"],
            "topicId": TOPIC,
            "changedAt": DATE,
            "state": "followed",
        },
    ).raise_for_status()
    delta = call(client, k, "archive_diff", **DAY, size=2)
    assert delta["total"] == 3 and delta["next_page"] == 1
    assert [r["excerpt"] for r in delta["items"]] == ["A", "B"]
    assert call(client, k, "archive_diff", **DAY, size=2, page=1)["items"] == items[:1]
    last = call(client, k, "archive_diff", **DAY, size=2, page=2)
    assert last["items"] == [] and last["total"] == 3 and last["next_page"] is None
    assert not call(client, k, "archive_diff", followed_only=False, platform="zhihu")[
        "items"
    ]


def _many(client, events):
    push(client, KEY, "start", MIDNIGHT - 3)
    snaps = []
    for i, (ts, text) in enumerate(events):
        rec = {
            "platform": "stage1st",
            "platformId": KEY,
            "recordType": "comment",
            "captureTime": ts,
            "content": text,
            "contentFormat": "plain_text",
        }
        snaps.append(
            {
                "platform": rec["platform"],
                "identityId": KEY,
                "captureTime": ts,
                "key": f"visit-{i}",
                "recordJson": json.dumps(rec),
            }
        )
    resp = client.post("/api/v1/sync/push", json={"snapshots": snaps})
    resp.raise_for_status()
    assert len(resp.json()["ackedSnapshotKeys"]) == len(snaps)


def test_equal_timestamps_break_ties_by_snapshot_order_and_backfill_by_time(client):
    _many(
        client,
        [
            (DATE, "A"),
            (DATE, "B"),
            (DATE, "B"),
            (DATE, "A"),
            (DATE + 10, "D"),
            (DATE - 1, "C"),
            (MIDNIGHT - 1, "prior"),
        ],
    )
    k = issue(client)["token"]
    timeline = call(client, k, "topic_timeline", **REF, **DAY)
    assert [i["excerpt"] for i in timeline["items"]] == ["C", "A", "B", "A", "D"]
    assert timeline["items"][0]["previous_excerpt"] == "prior"
    diff = call(client, k, "archive_diff", **DAY, followed_only=False)
    assert diff["items"] == list(reversed(timeline["items"]))


def test_large_topic_repeated_captures_use_window_scan(client):
    _many(client, [(DATE + i, "A" if i % 2 == 0 else "B") for i in range(1_200)])
    services = client.app.state.container
    with services.library.reader() as conn:
        conn.execute("BEGIN")
        for name, request in (
            ("topic_timeline", models.Timeline(**REF, **DAY)),
            ("archive_diff", models.Diff(followed_only=False, **DAY)),
        ):
            ticks = 0

            def budget():
                nonlocal ticks
                ticks += 1
                return ticks > 150

            # Enforce a VM instruction budget, independent of CI wall time.
            conn.set_progress_handler(budget, 10_000)
            try:
                result = library_query(conn, name, request, "")
            finally:
                conn.set_progress_handler(None, 0)
            assert result["total"] == 1_200
            assert len(result["items"]) == request.size
