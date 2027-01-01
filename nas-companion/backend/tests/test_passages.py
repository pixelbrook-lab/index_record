"""Passages stay independent from current record text, device order and reading counters."""

from test_reading import BASE, KEY, login, opened, push

URL = BASE + "passages"
WHEN = 1753051234000
TEXT = dict(
    **KEY,
    index=4,
    title="锚点",
    captureTime=WHEN,
    quote="保留原段落",
    before="甲",
    after="乙",
    changedAt=WHEN,
    slot="0123456789abcdef",
    note="资料",
)
POS = dict(TEXT, slot="position", note="")


def test_progress_and_notes_are_independent(tmp_path):
    with opened(tmp_path) as (client, ctx):
        assert client.get(URL).status_code == 401
        h = login(client)
        push(client)
        assert client.put(URL, json=TEXT).status_code == 428
        for bad in [
            {"X-Archive-Id": "wrong-library"},
            dict(h, **{"X-Archive-Min-Generation": "999999"}),
        ]:
            assert client.put(URL, json=TEXT, headers=bad).status_code == 409
            assert client.get(URL, params=KEY, headers=bad).status_code == 409
        for value in [
            dict(TEXT, quote=" "),
            dict(TEXT, slot="weird"),
            dict(TEXT, index=-1),
        ]:
            assert client.put(URL, json=value, headers=h).status_code == 422
        for value in (
            TEXT,
            POS,
            dict(POS, index=15, quote="更近一段", changedAt=WHEN + 20),
        ):
            assert (
                client.put(URL, json=value, headers=h).json()["item"]["index"]
                == value["index"]
            )
        assert client.put(URL, json=POS, headers=h).json()["item"]["index"] == 15
        assert client.get(URL).json()["total"] == 1
        assert (
            ctx.archive_db.read(
                lambda c: c.execute("SELECT count(*) FROM reading_visits").fetchone()[0]
            )
            == 0
        )
    with opened(tmp_path) as (client, ctx):
        h = login(client, False)
        snapshot = client.get(URL, params=KEY).json()
        assert snapshot["items"][0]["quote"] == "更近一段"
        assert snapshot["items"][1]["note"] == "资料"
        erased = client.put(URL, json=dict(TEXT, removed=True), headers=h).json()[
            "item"
        ]
        assert erased["removed"] and not erased["note"] and not erased["quote"]
        assert client.put(URL, json=TEXT, headers=h).json()["item"]["removed"]
        assert client.get(URL).json()["items"] == []
        assert client.get(URL, params=KEY).json()["items"][0]["index"] == 15
        assert (
            ctx.archive_db.read(
                lambda c: c.execute("SELECT count(*) FROM records").fetchone()[0]
            )
            == 2
        )
