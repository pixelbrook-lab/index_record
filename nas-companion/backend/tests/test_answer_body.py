import json

import pytest


def answer(stamp, text, state):
    return dict(platform="zhihu", platformId="zhihu_answer_45", recordType="answer", parentId="zhihu_question_78",
                title="Test", content=text, contentFormat="markdown", sourceUrl=f"https://example.org/{stamp}",
                captureTime=stamp, extraMetadata=json.dumps(dict(voteup_count=stamp, **({"zhihu_body": state} if state else {}))))


@pytest.mark.parametrize("original,revision,winner", [
    ("body","excerpt",1), ("body","partial",1), ("body","body",2), ("excerpt","body",2),
    (None, "excerpt", 1), ("excerpt", None, 2), ("partial","excerpt",1), ("excerpt","partial",2)
])
def test_zhihu_body_quality_keeps_better_text_not_longer_text(archive_and_fts,original,revision,winner):
    db, _ = archive_and_fts
    rows=[answer(10,"the complete, earlier version",original),answer(20,"revised",revision)]
    for r in reversed(rows):
        db.upsert_batch([r],[])
    rec=db.read(lambda c:dict(c.execute("SELECT * FROM records").fetchone()))
    assert rec["content"] == rows[winner-1]["content"]
    assert rec["source_url"] == rows[winner-1]["sourceUrl"]
    assert rec["capture_time"] == 20
    metadata=json.loads(rec["extra_metadata"])
    assert metadata.get("zhihu_body","unknown")==([original,revision][winner-1] or "unknown")
    assert metadata["voteup_count"]==20


def test_degraded_body_retains_snapshot_and_searchable_text(archive_and_fts):
    db,fts=archive_and_fts
    for r in [answer(10,"originalword","body"),answer(20,"summaryword","excerpt")]:
        snap={"key":str(r["captureTime"]),"platform":"zhihu","identityId":r["platformId"],"recordJson":json.dumps(r)}
        result=db.upsert_batch([r],[snap])
        fts.upsert_records(result["touched_records"])
    assert len(fts.search_text_exact("originalword"))==1
    assert not fts.search_text_exact("summaryword")
    assert db.read(lambda c:c.execute("select count(*) from snapshots").fetchone()[0])==2
