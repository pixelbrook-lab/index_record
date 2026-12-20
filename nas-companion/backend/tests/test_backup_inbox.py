import hashlib
import io
import json
import uuid
import zipfile

import pytest
from fastapi.testclient import TestClient

from app.main import create_app
from app.services.backup_inbox import Inbox

ADMIN = "/api/v1/admin/drops"
DROP = "/api/v1/drop"


def fixture_zip(archive, prev=None, key="A", malformed=False, count=1):
    fields = dict(format="index_record_backup", version=1, mode="incremental" if prev else "full",
                  archiveId=archive, recordsCount=count, snapshotsCount=1, rawDataCount=1)
    if prev:
        fields["previousArchiveId"] = prev
    record = dict(version=1, platform="zhihu", recordType="answer", platformId="zhihu_answer_" + key,
                  title="演示", content="synthetic", captureTime=1, contentFormat="plain_text")
    snap = dict(key="key"+key, platform="zhihu", identityId=record["platformId"],
                captureTime=1, recordJson=json.dumps(record))
    stream = io.BytesIO()
    with zipfile.ZipFile(stream,"w") as z:
        z.writestr("records.jsonl", json.dumps(record) if not malformed else "{")
        z.writestr("snapshots.jsonl", json.dumps(snap))
        z.writestr("raw_data.jsonl", '{"marker":"unzipped-only-from-original"}')
        z.writestr("manifest.json", json.dumps(fields))
    return stream.getvalue()


@pytest.fixture
def clients(tmp_path):
    app = create_app(data_dir=tmp_path / "container", start_workers=False)
    with TestClient(app) as c:
        assert c.post("/api/v1/auth/setup", json={"password":"Example-Test-Only-130"}).status_code == 200
        owner = c.post(ADMIN + "/tokens",json={"name":"归档助手"}).json()
        other = c.post(ADMIN + "/tokens",json={"name":"其他设备"}).json()
        sync = c.post("/api/v1/auth/tokens", json={"name":"普通同步"}).json()
        c.cookies.clear()
        yield app.state.inbox, c, owner, other, sync


def headers(key):
    return {"Authorization": "Bearer "+key["token"]}


def send(c, token, data, digest=None):
    return c.post(DROP+"/zip", headers={**headers(token),"Content-Type":"application/zip",
                    "X-Archive-SHA256":digest or hashlib.sha256(data).hexdigest()}, content=data)


def test_dedup_receipt_revoke_and_separate_auth(clients):
    box,c,owner,other,sync=clients
    raw=fixture_zip(str(uuid.uuid4()))
    sha=hashlib.sha256(raw).hexdigest()
    assert c.get(DROP+"/self",headers=headers(owner)).status_code == 200
    for path in ("/api/v1/records", "/api/v1/capabilities", ADMIN, ADMIN+"/1/file"):
        assert c.get(path, headers=headers(owner)).status_code in (401,403)
    assert send(c,sync,raw).status_code == 401
    assert send(c,owner,raw).json()["state"] == "queued"
    assert c.get(DROP+"/receipts/"+sha,headers=headers(other)).status_code==404
    assert box.process_one()
    assert c.get(DROP+"/receipts/"+sha,headers=headers(owner)).json()["state"]=="imported"
    assert send(c,owner,raw).json()["state"] == "imported"
    assert not box.process_one()
    assert c.post("/api/v1/auth/login", json={"password":"Example-Test-Only-130"}).status_code==200
    view=c.get(ADMIN).json()
    assert len(view["receipts"])==1 and view["totalBytes"]==len(raw)
    assert owner["token"] not in json.dumps(view)
    assert c.get(ADMIN+"/1/file").content==raw
    assert c.delete(ADMIN+"/tokens/"+str(owner["id"])).is_success
    assert send(c,owner,raw).status_code==401


def test_missing_parent_recovers_after_restart(clients):
    box,c,token,_,_=clients
    base=str(uuid.uuid4())
    late=fixture_zip(str(uuid.uuid4()),base,"B")
    assert send(c,token,late).status_code==202 and box.process_one()
    assert box.dashboard()["receipts"][0]["state"]=="waiting"
    assert not box.process_one()
    assert send(c,token,fixture_zip(base)).is_success
    fresh=Inbox(box.container)
    assert fresh.process_one() and fresh.process_one()
    assert {i["state"] for i in fresh.dashboard()["receipts"]}=={"imported"}
    assert box.container.archive_db.read(lambda c:c.execute("SELECT count(*) FROM records").fetchone()[0])==2


def test_incomplete_or_corrupt_upload_not_acknowledged(clients):
    box,c,token,_,_=clients
    aid=str(uuid.uuid4())
    raw=fixture_zip(aid)
    assert send(c,token,raw,digest="0"*64).status_code==400
    assert send(c,token,raw[:-13]).status_code==422
    assert send(c,token,fixture_zip(aid,malformed=True)).status_code==422
    assert send(c,token,fixture_zip(aid,count=7)).status_code==422
    assert not box.dashboard()["receipts"] and not list(box.root.glob("*.part"))
    assert send(c,token,raw).is_success
    assert send(c,token,fixture_zip(aid,key="C")).status_code==409
    assert box.original(1).read_bytes()==raw
