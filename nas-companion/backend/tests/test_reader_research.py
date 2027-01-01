"""Read-only RPC coverage on an isolated TestClient, including archive/permission boundaries."""

import base64
import hashlib
import json

from app.security import safe_media_path
from test_mcp_reader import DATE, KEY, REF, TOPIC, call, issue, push, rpc, seed

pytest_plugins = ("test_mcp_reader",)


def test_bundle_and_discovery(client):
    c = client
    seed(c)
    k = issue(c)["token"]
    assert (
        call(
            c, k, "find_by_clue", platform="stage1st", author="Test", with_images=True
        )["items"][0]["platform_id"]
        == KEY
    )
    assert call(c, k, "find_by_clue", query="river", group="record")["total"] == 2
    assert call(c, k, "find_by_clue", start="2026-02-01")["total"] == 0
    assert call(c, k, "find_by_clue", fail=True)
    target = "https://github.com/example/river/releases/tag/test"
    refs = call(c, k, "find_by_url", url=target)
    assert refs["items"][0]["platform_id"] == KEY
    assert refs["items"][0]["matched_by"] == "mention"
    assert call(c, k, "find_by_url", url="http://127.0.0.1/local", fail=True)
    articles = call(c, k, "resource_search", category="github")
    assert articles["items"][0]["url"] == target
    assert articles["items"][0]["context"]["platform_id"] == KEY
    pack = call(c, k, "evidence_pack", query="workbench", size=2)
    assert len(pack["items"]) == 1
    one = pack["items"][0]
    assert (
        one["platform_id"] == KEY
        and "workbench" in one["context"]
        and one["context_is_hit"]
    )
    assert target in one["resources"]
    assert "synthetic-token" not in json.dumps([pack, refs, articles])
    assert call(c, k, "evidence_pack", query="river", size=9, fail=True)
    push(c, "stage1st_comment_553_301", "same " + target, DATE + 3000, floor=44)
    rows = call(c, k, "related", **REF)
    assert rows["items"][0]["shared_url"] == target
    assert not call(c, k, "related", **REF, other_platforms_only=True)["items"]


def test_annual_history_and_discussion_read_only(client):
    seed(client)
    k = issue(client)["token"]
    brief = call(client, k, "thread_digest", **REF)
    assert brief["topic_id"] == TOPIC and brief["summary"]["count"] >= 2
    assert call(client, k, "branch_updates", **REF)["scope"] == "branch"
    assert call(client, k, "thread_digest", **dict(REF, platform_id="bad"), fail=True)
    series = call(client, k, "topic_timeline", **REF)
    assert len(series["items"]) == 3 and series["items"][-1]["change"] == "changed"
    assert not call(client, k, "archive_diff")["items"]
    diff = call(client, k, "archive_diff", followed_only=False)
    assert (
        len(diff["items"]) == 1
        and diff["items"][0]["previous_excerpt"] == "archivedkeyword"
    )
    assert not call(client, k, "archive_diff", followed_only=False, end="2025-12-31")[
        "items"
    ]
    back = call(client, k, "annual_review", year=2026)
    assert len(back["months"]) == 12 and back["totals"]["activeOpens"] == 0
    assert back["totals"]["captures"] == 3 and back["totals"]["records"] == 2
    assert call(client, k, "recap")["active_opens"] == 0


def test_optional_originals_authorization(client):
    seed(client)
    basic = issue(client)["token"]
    allowed = issue(client, True)["token"]
    assert "find_by_image" not in {
        i["name"] for i in rpc(client, basic).json()["result"]["tools"]
    }
    assert call(client, basic, "find_by_image", **REF, fail=True)
    assert call(client, allowed, "find_by_image", **REF, fail=True)
    svc = client.app.state.container
    data = base64.b64decode(
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII="
    )
    sha = hashlib.sha256(data).hexdigest()
    path = safe_media_path(svc.paths.media_orig_dir, sha, "png")
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(data)
    svc.archive_db.write(
        lambda c: (
            c.execute(
                "UPDATE media_map SET status='DONE',sha256=?,ext='png'", (sha,)
            ).rowcount
        )
    )
    res = call(client, allowed, "find_by_image", **REF)
    assert res["items"][0]["kind"] == "exact"
    assert res["items"][0]["sources"][0]["platform_id"] == KEY
    assert sha not in json.dumps(res) and "synthetic-thumbnail" not in json.dumps(res)


def test_folders_are_opt_in_and_revoke_without_reissuing_reader(client):
    seed(client)
    token = issue(client)["token"]
    arc = client.get("/api/v1/sync/identity").json()
    headers = {"X-Archive-Id": arc["archiveId"]}
    url = "/api/v1/library/collections"
    edit = {"name": "private collection", "keyword": "river"}
    created = client.put(url, json=edit, headers=headers).json()["item"]
    edit["id"] = created["id"]
    assert not created["mcpAllowed"]
    assert call(client, token, "collection_read")["total"] == 0
    assert call(client, token, "collection_read", folder_id=edit["id"], fail=True)
    client.put(
        url, json=dict(edit, mcpAllowed=True), headers=headers
    ).raise_for_status()
    assert call(client, token, "collection_read")["items"][0]["name"] == edit["name"]
    result = call(client, token, "collection_read", folder_id=edit["id"])
    assert result["total"] == 2 and result["items"][0]["matched"]
    assert call(
        client, token, "collection_read", folder_id=edit["id"], query="any", fail=True
    )
    client.put(
        url, json=dict(edit, mcpAllowed=False), headers=headers
    ).raise_for_status()
    assert call(client, token, "collection_read", folder_id=edit["id"], fail=True)
