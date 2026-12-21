import pytest
from tests.test_reading import API,BASE,opened,login

@pytest.mark.parametrize("platform,first,second,key", [
    ("twitter","twitter_comment_12","twitter_tweet_12","twitter_status_12"),
    ("coolapk","coolapk_rating_98","coolapk_feed_98","coolapk_feed_98"),
])
def test_flags_survive_second_role_and_clear_once(tmp_path,platform,first,second,key):
    with opened(tmp_path) as (c,app):
        login(c)
        def add(k,ts):
            req=c.post(API+"sync/push",json={"records":[dict(
                platform=platform,platformId=k,recordType=k.split("_")[1],content="sample record",captureTime=ts
            )]})
            assert req.json()["recordsInserted"]==1
        def edit(ts,**updates):
            return c.put(BASE+"collection",json=dict(platform=platform,platformId=key,changedAt=ts,**updates)).json()["item"]
        def get(k):
            return c.get(BASE+"collection",params=dict(platform=platform,platformId=k)).json()["item"]
        def entries(scope):
            res=c.get(BASE+"collection/list",params=dict(scope=scope)).json()
            assert res['total']==len(res['items'])
            return res['items']
        add(first,1)
        original=edit(101,starred=True,tags=['影视'],later=True)
        add(second,2)
        assert app.archive_db.read(lambda db:db.execute("select count(*) from records where is_starred=1").fetchone()[0])==2
        assert get(key)["starred"] and get(second)["tags"]==['影视'] and get(first)["later"]
        assert edit(102,tags=["骑行"])["starred"]
        assert all(len(entries(s))==1 for s in ['starred','tagged','later','all'])
        assert not edit(103,later=False)["later"]
        c.post(API+f"records/{original['id']}/bookmark",json={'starred':False}).raise_for_status()
        c.put(API+f"records/{original['id']}/tags",json={'tags':[]}).raise_for_status()
        assert not get(second)["starred"] and get(first)["tags"]==[]
        assert all(entries(s)==[] for s in ['starred','tagged','later','all'])
