from fastapi.testclient import TestClient
from app.main import create_app
import pytest

@pytest.mark.parametrize("case", ["image", "revisit"])
def test_sync_filter_metadata(tmp_path,case):
    app=create_app(data_dir=tmp_path/"temp",start_workers=False)
    with TestClient(app) as c:
        assert c.post("/api/v1/auth/setup",json={"password":"Tmp-UnitTest#2026"}).status_code==200
        rec=dict(platform="zhihu",platformId="zhihu_answer_45",recordType="answer",
                 title="deltafilter",content='<p>test</p><img src="https://pic.zhimg.com/test.jpg">',
                 contentFormat="html",captureTime=1700000000000)
        def push():
            r=c.post("/api/v1/sync/push",json={"records":[rec]})
            assert r.json()["ackedRecordKeys"]==["zhihu:zhihu_answer_45"]
            return r.json()
        def search(**kw):
            return c.post("/api/v1/search",json=dict(query="deltafilter",sources=["TEXT_EXACT"],**kw)).json()["results"]
        push()
        assert search()[0]["record"]["imageCount"]==1
        if case=="image":
            assert len(search(onlyWithImages=True))==1
        else:
            rec["captureTime"]+=86400000
            assert push()["recordsUnchanged"]==1
            assert search()[0]["record"]["captureTime"]==rec["captureTime"]
            assert len(search(startMillis=rec["captureTime"]-1000))==1

def test_repair_legacy_metadata(archive_and_fts):
    db, fts = archive_and_fts
    result = db.upsert_batch([dict(platform="zhihu",platformId="item",recordType="answer",
        content='<img src="https://pic.zhimg.com/test.jpg">',contentFormat="html",
        captureTime=1700000000000)], [])
    fts.upsert_records([dict(result["touched_records"][0],image_count=0,capture_time=1)])
    assert fts.repair_filter_metadata(db.db_path) == 1
    assert fts.repair_filter_metadata(db.db_path) == 0
    assert tuple(fts._conn.execute("SELECT image_count,capture_time FROM records_meta").fetchone()) == (1,1700000000000)
