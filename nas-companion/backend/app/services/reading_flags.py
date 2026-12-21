"""One library selection per item, even when a platform stores multiple capture roles."""
from __future__ import annotations

import json
import time
from app.services.relations import _storage_ids_for_identity


def roles(c, platform, key):
    aliases = _storage_ids_for_identity(platform, key)
    marks = ",".join("?" for _ in aliases)
    return c.execute(
        f"""SELECT r.id,r.is_starred,r.tags_json,coalesce(m.later,0) AS later,
            coalesce(m.later_at,0) AS later_at,coalesce(m.tags_at,0) AS tags_at,
            coalesce(m.starred_at,0) AS starred_at
            FROM records r LEFT JOIN reading_marks m ON r.id=m.record_id
            WHERE r.platform=? AND r.platform_id IN ({marks}) ORDER BY r.id""",
        [platform, *aliases],
    ).fetchall()


def flags(rows):
    fav = max(rows, key=lambda r: (r["starred_at"], r["is_starred"]))
    later = max(rows, key=lambda r: (r["later_at"], r["later"]))
    latest = max(r["tags_at"] for r in rows)
    tags = []
    for row in rows:
        if row["tags_at"] != latest:
            continue
        try:
            labels = json.loads(row["tags_json"])
        except (TypeError, ValueError):
            continue
        if isinstance(labels, list):
            tags.extend(t for t in labels if isinstance(t, str) and t.strip())
    return dict(starred=bool(fav["is_starred"]), later=bool(later["later"]),
                tags=list(dict.fromkeys(tags))[:32], starredAt=fav["starred_at"],
                laterAt=later["later_at"], tagsAt=latest)


def apply_flags(c, rows, *, stamp=None, starred=None, later=None, tags=None):
    """Update all storage roles atomically. Only clocks for explicitly edited fields advance."""
    result = flags(rows)
    now = int(time.time()*1000)
    for name, value in (("starred", starred), ("later", later), ("tags", tags)):
        if value is None:
            continue
        clock = name + "At"
        tick = max(now, result[clock]+1) if stamp is None else stamp
        if tick > result[clock]:
            result[clock] = tick
            result[name] = value
    encoded = json.dumps(result["tags"], ensure_ascii=False)
    changed = []
    for row in rows:
        rid = row["id"]
        if bool(row["is_starred"]) != result["starred"] or row["tags_json"] != encoded:
            c.execute("UPDATE records SET is_starred=?,tags_json=?,updated_at=? WHERE id=?",
                      (int(result["starred"]), encoded, now, rid))
            changed.append(rid)
        c.execute(
            """INSERT INTO reading_marks(record_id,later,later_at,starred_at,tags_at) VALUES(?,?,?,?,?)
               ON CONFLICT(record_id) DO UPDATE SET later=excluded.later,later_at=excluded.later_at,
                   starred_at=excluded.starred_at,tags_at=excluded.tags_at""",
            (rid, int(result["later"]), result["laterAt"], result["starredAt"], result["tagsAt"]),
        )
    return result, changed


def publish_flags(services, result, ids):
    for rid in ids:
        services.fts_db.update_record_meta_flags(rid, is_starred=int(result["starred"]), tags=result["tags"])
