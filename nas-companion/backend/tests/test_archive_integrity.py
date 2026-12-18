from fastapi.testclient import TestClient
from app.main import create_app

RECORD_DIGEST = "59871528021b19fc7e016658fd32cf01ad5e8b6a5188e67ab5e268aab3908f09"
SNAP_DIGEST = "1673f7158bb7b98f7459792389caee9ca32cd85060bc8c667864287f17a1fe87"


def test_partial_ack_snapshot_collision_and_readback(tmp_path):
    app = create_app(data_dir=tmp_path / "db", start_workers=False)
    verify = "/api/v1/sync/verify-content"
    push = "/api/v1/sync/push"
    with TestClient(app) as client:
        assert client.post(verify, json={"snapshotKeys": ["a"]}).status_code == 401
        assert client.post("/api/v1/auth/setup", json={"password": "Temp#TestOnly2026"}).status_code == 200
        assert client.get("/api/v1/capabilities").json()["contentVerification"] == 1
        identity = dict(platform="zhihu", platformId="id")
        rec = dict(**identity, recordType="answer", title="中文🍃", content="line1\nline2",
                   contentFormat="markdown", captureTime=123)
        snap = dict(key="snap", platform="zhihu", identityId="id", captureTime=123, recordJson="{}")
        r = client.post(push, json=dict(records=[rec, {}], snapshots=[{}, snap])).json()
        assert r["ackedRecordKeys"] == ["zhihu:id"]
        assert r["ackedSnapshotKeys"] == ["snap"]
        assert r["recordsRejected"][0]["index"] == 1
        assert r["snapshotsRejected"][0]["index"] == 0
        r = client.post(push, json=dict(snapshots=[{}, dict(snap, recordJson="changed")])).json()
        assert r["ackedSnapshotKeys"] == []
        assert [e["index"] for e in r["snapshotsRejected"]] == [0, 1]
        payload = dict(identities=[identity], snapshotKeys=["snap", "absent"])
        assert client.post(verify, json=payload).json()["digests"] == [RECORD_DIGEST, SNAP_DIGEST, None]
        assert client.post(push, json=dict(snapshots=[snap])).json()["ackedSnapshotKeys"] == ["snap"]
        client.post(push, json=dict(records=[dict(rec, content="edited")])).raise_for_status()
        assert client.post(verify, json=payload).json()["digests"][0] != RECORD_DIGEST
        assert client.post(verify, json={}).status_code == 422
        assert client.post(verify, json=dict(identities=[identity], snapshotKeys=["a"]*200)).status_code == 422
        assert client.post(verify, json=dict(snapshotKeys=["snap"]*200)).json()["digests"] == [SNAP_DIGEST]*200


def test_failed_media_summary_never_returns_urls(archive_and_fts):
    db, _ = archive_and_fts
    def fill(c):
        for i, message in enumerate(["HTTP 403 denied", "HTTP 403 url", "HTTP 429", "DNS 解析失败", "timeout"]):
            c.execute("INSERT INTO media_map(url,url_hash,status,last_error,created_at,updated_at) VALUES(?,?,?,?,0,0)",
                      (str(i), str(i), "FAILED", message))
    db.write(fill)
    assert db.get_counts_and_stats()["media"]["failureReasons"] == {
        "forbidden": 2, "rateLimited": 1, "dns": 1, "other": 1
    }
