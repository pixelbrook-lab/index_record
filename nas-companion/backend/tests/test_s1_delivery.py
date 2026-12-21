import io
from unittest.mock import AsyncMock

from fastapi.testclient import TestClient
from PIL import Image

from app.main import create_app
from app.services.content_render import url_match_candidates

API = "/api/v1/"
MEDIA = API + "media/"
IMAGE = "https://img.stage1st.com/forum/202612/21/fixture_pic.png"
MIRROR = IMAGE.replace("img.stage1st.com", "img.saraba1st.com")


def test_no_signed_or_ambiguous_paths_folded_into_others():
    assert MIRROR in url_match_candidates(IMAGE)
    assert IMAGE in url_match_candidates(MIRROR.replace("https:", "http:"))
    for u in (IMAGE + "?size=800", IMAGE + "#name", IMAGE.replace("forum/", "avatar/"),
              IMAGE.replace("img.stage1st.com", "images.example.org"), IMAGE.replace("fixture_pic", "p/x")):
        assert MIRROR not in url_match_candidates(u)
        assert len(url_match_candidates(u)) <= 2


def test_missing_and_relayed_s1_image_do_not_require_origin_access(tmp_path):
    app = create_app(data_dir=tmp_path, start_workers=False)
    with TestClient(app) as client:
        client.post(API + "auth/setup", json={"password":"Test!BackupOnly123"}).raise_for_status()
        token = client.post(API + "auth/tokens",json={"name":"image-test"}).json()["token"]
        submitted = client.post(API + "sync/push", json={"records":[dict(
            platform="stage1st", platformId="stage1st_comment_9_80", recordType="comment",
            content='<img src="'+IMAGE+'">', contentFormat="html", captureTime=1795000000000)]})
        assert submitted.json()["recordsInserted"] == 1
        ct = app.state.container
        assert ct.archive_db.write(lambda c:c.execute(
            "update media_map set status='GONE',last_error='HTTP 403' where url=?", (IMAGE,)
        ).rowcount) == 1
        ct.worker_manager.media_worker.fetch_and_archive_url = AsyncMock(side_effect=AssertionError("no network"))
        client.cookies.clear()
        auth = {"Authorization":"Bearer "+token, "X-Archive-Id":submitted.json()["archiveId"]}
        for endpoint, payload in (("status",{"urls":[IMAGE]}), ("stored",{"url":IMAGE})):
            assert client.post(MEDIA+endpoint,json=payload).status_code == 401
            assert client.post(MEDIA+endpoint,json=payload,headers={**auth,"X-Archive-Id":"other"}).status_code == 409
        urls={"urls":[IMAGE,MIRROR,IMAGE+"?variant=small"]}
        result=client.post(MEDIA+"status",json=urls,headers=auth)
        assert result.json()["states"]==["denied","denied","missing"] and IMAGE not in result.text
        assert client.post(MEDIA+"stored",json={"url":IMAGE},headers=auth).status_code==404
        assert client.get(MEDIA+"proxy",params={"url":IMAGE},headers=auth).status_code==404
        png=io.BytesIO()
        Image.new("RGB",(200,120),(34,62,91)).save(png,"PNG")
        up=client.post(MEDIA+"upload",params={"url":MIRROR},headers=auth,content=png.getvalue())
        assert up.json()["revived"]
        assert client.post(MEDIA+"status",json=urls,headers=auth).json()["states"]==["stored","stored","missing"]
        restored=client.post(MEDIA+"stored",json={"url":IMAGE},headers=auth)
        assert Image.open(io.BytesIO(restored.content)).size==(200,120)
        assert "no-store" in restored.headers["cache-control"]
        assert ct.archive_db.read(lambda c:c.execute("select count(*) from record_media").fetchone()[0])==1
        ct.worker_manager.media_worker.fetch_and_archive_url.assert_not_called()
