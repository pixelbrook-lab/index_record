from __future__ import annotations

import json
import sqlite3
import threading
from collections.abc import Iterator
from contextlib import contextmanager
from dataclasses import dataclass
from pathlib import Path
from typing import Any

from app.search.tokenizer import build_fts5_match_query, chunk_text, tokenize_for_fts

FTS_SCHEMA_SQL = """
CREATE TABLE IF NOT EXISTS records_meta (
    record_id INTEGER PRIMARY KEY,
    platform TEXT NOT NULL,
    record_type TEXT NOT NULL,
    capture_time INTEGER NOT NULL DEFAULT 0,
    publish_time INTEGER NOT NULL DEFAULT 0,
    is_primary INTEGER NOT NULL DEFAULT 1,
    is_starred INTEGER NOT NULL DEFAULT 0,
    image_count INTEGER NOT NULL DEFAULT 0,
    tags_text TEXT NOT NULL DEFAULT '',
    tags_json TEXT NOT NULL DEFAULT '[]',
    author_name TEXT NOT NULL DEFAULT '',
    author_id TEXT NOT NULL DEFAULT ''
);

CREATE INDEX IF NOT EXISTS idx_fts_meta_platform ON records_meta(platform);
CREATE INDEX IF NOT EXISTS idx_fts_meta_capture ON records_meta(capture_time);

CREATE VIRTUAL TABLE IF NOT EXISTS records_fts USING fts5(
    record_id UNINDEXED,
    title_tokens,
    author_tokens,
    body_tokens,
    tokenize='unicode61 remove_diacritics 0'
);

CREATE VIRTUAL TABLE IF NOT EXISTS ocr_fts USING fts5(
    media_id UNINDEXED,
    record_id UNINDEXED,
    image_url UNINDEXED,
    ocr_tokens,
    raw_ocr UNINDEXED,
    tokenize='unicode61 remove_diacritics 0'
);

CREATE TABLE IF NOT EXISTS text_chunks (
    chunk_id INTEGER PRIMARY KEY,
    record_id INTEGER NOT NULL,
    chunk_index INTEGER NOT NULL,
    char_start INTEGER NOT NULL,
    char_end INTEGER NOT NULL,
    text_preview TEXT NOT NULL,
    full_text TEXT NOT NULL DEFAULT '',
    UNIQUE(record_id, chunk_index)
);

CREATE INDEX IF NOT EXISTS idx_chunks_record ON text_chunks(record_id);
"""


def deterministic_chunk_id(record_id: int, chunk_index: int) -> int:
    """Stable 64-bit chunk key immune to FTS rebuilds (supports up to 256 chunks per record)."""
    return (int(record_id) << 8) | (int(chunk_index) & 0xFF)


@dataclass
class FtsFilter:
    start_millis: int | None = None
    end_millis: int | None = None
    platforms: list[str] | None = None
    types: list[str] | None = None
    only_primary: bool = False
    only_with_images: bool = False
    only_starred: bool = False
    tag: str | None = None
    author: str | None = None


def _open_conn(db_path: Path) -> sqlite3.Connection:
    conn = sqlite3.connect(str(db_path), check_same_thread=False, uri=True)
    conn.row_factory = sqlite3.Row
    conn.execute("PRAGMA journal_mode=WAL;")
    conn.execute("PRAGMA busy_timeout=10000;")
    conn.execute("PRAGMA synchronous=NORMAL;")
    return conn


class SearchFtsDB:
    """Purely derived FTS5 + chunk metadata index. Can be dropped and rebuilt anytime from archive.sqlite."""

    def __init__(self, db_path: Path):
        self.db_path = db_path.resolve()
        self.db_path.parent.mkdir(parents=True, exist_ok=True)
        self._lock = threading.RLock()
        self._conn = _open_conn(self.db_path)
        self._conn.executescript(FTS_SCHEMA_SQL)
        # Forward-compatible schema migrations for existing derived FTS DBs
        meta_cols = {r[1] for r in self._conn.execute("PRAGMA table_info(records_meta)").fetchall()}
        if "tags_json" not in meta_cols:
            self._conn.execute("ALTER TABLE records_meta ADD COLUMN tags_json TEXT NOT NULL DEFAULT '[]'")
        if "author_name" not in meta_cols:
            self._conn.execute("ALTER TABLE records_meta ADD COLUMN author_name TEXT NOT NULL DEFAULT ''")
        if "author_id" not in meta_cols:
            self._conn.execute("ALTER TABLE records_meta ADD COLUMN author_id TEXT NOT NULL DEFAULT ''")
        chunk_cols = {r[1] for r in self._conn.execute("PRAGMA table_info(text_chunks)").fetchall()}
        if "full_text" not in chunk_cols:
            self._conn.execute("ALTER TABLE text_chunks ADD COLUMN full_text TEXT NOT NULL DEFAULT ''")
        self._conn.commit()
        # Existing FTS5 rowids need not match record IDs. OCR can have many rows per image.
        # Keep the lookup local to this connection so older indexes need no migration.
        self._conn.execute(
            """CREATE TEMP TABLE fts_links(
                   kind TEXT, owner INTEGER, doc INTEGER, PRIMARY KEY(kind, owner, doc)
               ) WITHOUT ROWID"""
        )
        self._links_version: int | None = None

    def close(self) -> None:
        with self._lock:
            self._conn.close()

    @contextmanager
    def _index_write(self) -> Iterator[sqlite3.Cursor]:
        """Update FTS rows and their lookup together, including on rollback."""
        with self._lock:
            with self._conn:
                cur = self._conn.cursor()
                cur.execute("BEGIN IMMEDIATE")
                # data_version advances only for commits by other connections. Acquire
                # the writer lock first so another writer cannot reuse a rowid mid-batch.
                version = cur.execute("PRAGMA main.data_version").fetchone()[0]
                if self._links_version != version:
                    cur.execute("DELETE FROM temp.fts_links")
                    cur.execute("INSERT INTO temp.fts_links SELECT 'text', record_id, rowid FROM records_fts")
                    cur.execute("INSERT INTO temp.fts_links SELECT 'ocr', media_id, rowid FROM ocr_fts")
                yield cur
            self._links_version = version

    @staticmethod
    def _remove_text(cur: sqlite3.Cursor, rid: int) -> None:
        cur.execute(
            """DELETE FROM records_fts WHERE rowid IN
               (SELECT doc FROM temp.fts_links WHERE kind='text' AND owner=?)""", (rid,)
        )
        cur.execute("DELETE FROM temp.fts_links WHERE kind='text' AND owner=?", (rid,))

    @staticmethod
    def _remove_ocr(cur: sqlite3.Cursor, mid: int) -> None:
        cur.execute(
            """DELETE FROM ocr_fts WHERE rowid IN
               (SELECT doc FROM temp.fts_links WHERE kind='ocr' AND owner=?)""", (mid,)
        )
        cur.execute("DELETE FROM temp.fts_links WHERE kind='ocr' AND owner=?", (mid,))

    def _build_filter_clause(self, flt: FtsFilter | None, alias: str = "m") -> tuple[str, list[Any]]:
        if flt is None:
            return "", []
        clauses: list[str] = []
        params: list[Any] = []
        if flt.start_millis is not None:
            clauses.append(f"{alias}.capture_time >= ?")
            params.append(int(flt.start_millis))
        if flt.end_millis is not None:
            clauses.append(f"{alias}.capture_time <= ?")
            params.append(int(flt.end_millis))
        if flt.platforms:
            placeholders = ",".join("?" for _ in flt.platforms)
            clauses.append(f"{alias}.platform IN ({placeholders})")
            params.extend(flt.platforms)
        if flt.types:
            # Support both "platform:type" (Android SearchFilter format) and bare "type"
            type_ors: list[str] = []
            for t in flt.types:
                if ":" in t:
                    p, rt = t.split(":", 1)
                    type_ors.append(f"({alias}.platform = ? AND {alias}.record_type = ?)")
                    params.extend([p, rt])
                else:
                    type_ors.append(f"{alias}.record_type = ?")
                    params.append(t)
            if type_ors:
                clauses.append("(" + " OR ".join(type_ors) + ")")
        if flt.only_primary:
            clauses.append(f"{alias}.is_primary = 1")
        if flt.only_with_images:
            clauses.append(f"{alias}.image_count > 0")
        if flt.only_starred:
            clauses.append(f"{alias}.is_starred = 1")
        if flt.tag:
            clauses.append(f"EXISTS (SELECT 1 FROM json_each({alias}.tags_json) WHERE value = ?)")
            params.append(flt.tag.strip())
        if flt.author and flt.author.strip():
            escaped_author = flt.author.strip().lower().replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
            clauses.append(f"(LOWER({alias}.author_name) LIKE ? ESCAPE '\\' OR LOWER({alias}.author_id)=?)")
            params.extend((f"%{escaped_author}%", flt.author.strip().lower()))
        return (" AND " + " AND ".join(clauses)) if clauses else "", params

    def upsert_records(
        self,
        records: list[dict[str, Any]],
        *,
        chunk_size: int = 500,
        chunk_overlap: int = 80,
        update_chunks: bool = True,
        fresh: bool = False,
    ) -> list[int]:
        """Upsert records into FTS5 + metadata and return any stale chunk_ids removed by re-chunking."""
        if not records:
            return []
        removed_chunk_ids: list[int] = []
        with self._index_write() as cur:
            for r in records:
                rid = int(r["id"])
                tags = r.get("tags_json") or "[]"
                try:
                    tag_list = json.loads(tags) if isinstance(tags, str) else list(tags)
                except Exception:
                    tag_list = []
                norm_tags = [str(t).strip() for t in tag_list if str(t).strip()]
                tags_text = "|" + "|".join(norm_tags) + "|" if norm_tags else ""
                tags_json_str = json.dumps(norm_tags, ensure_ascii=False)
                plain = str(r.get("plain_text") or r.get("content") or "")
                title = str(r.get("title") or "")
                author = str(r.get("author_name") or "")

                cur.execute(
                    """
                    INSERT INTO records_meta (
                        record_id, platform, record_type, capture_time, publish_time,
                        is_primary, is_starred, image_count, tags_text, tags_json, author_name, author_id
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    ON CONFLICT(record_id) DO UPDATE SET
                        platform=excluded.platform,
                        record_type=excluded.record_type,
                        capture_time=excluded.capture_time,
                        publish_time=excluded.publish_time,
                        is_primary=excluded.is_primary,
                        is_starred=excluded.is_starred,
                        image_count=excluded.image_count,
                        tags_text=excluded.tags_text,
                        tags_json=excluded.tags_json,
                        author_name=excluded.author_name,
                        author_id=excluded.author_id
                    """,
                    (
                        rid,
                        str(r.get("platform") or ""),
                        str(r.get("record_type") or ""),
                        int(r.get("capture_time") or 0),
                        int(r.get("publish_time") or 0),
                        int(r.get("is_primary") or 0),
                        int(r.get("is_starred") or 0),
                        int(r.get("image_count") or 0),
                        tags_text,
                        tags_json_str,
                        author,
                        str(r.get("author_id") or ""),
                    ),
                )
                if not fresh:
                    self._remove_text(cur, rid)
                cur.execute(
                    "INSERT INTO records_fts (record_id, title_tokens, author_tokens, body_tokens) VALUES (?, ?, ?, ?)",
                    (rid, tokenize_for_fts(title), tokenize_for_fts(author), tokenize_for_fts(plain)),
                )
                cur.execute("INSERT INTO temp.fts_links VALUES ('text', ?, ?)", (rid, cur.lastrowid))

                if update_chunks:
                    old_ids = {
                        int(row[0])
                        for row in cur.execute("SELECT chunk_id FROM text_chunks WHERE record_id = ?", (rid,)).fetchall()
                    }
                    searchable = f"{title}\n{plain}".strip() if title else plain
                    chunks = chunk_text(searchable, chunk_size=chunk_size, overlap=chunk_overlap)
                    new_ids: set[int] = set()
                    cur.execute("DELETE FROM text_chunks WHERE record_id = ?", (rid,))
                    for c in chunks:
                        cid = deterministic_chunk_id(rid, c.chunk_index)
                        new_ids.add(cid)
                        cur.execute(
                            """
                            INSERT INTO text_chunks (chunk_id, record_id, chunk_index, char_start, char_end, text_preview, full_text)
                            VALUES (?, ?, ?, ?, ?, ?, ?)
                            """,
                            (cid, rid, c.chunk_index, c.char_start, c.char_end, c.text[:400], c.text),
                        )
                    removed_chunk_ids.extend(sorted(old_ids - new_ids))
        return removed_chunk_ids

    def replace_text_chunks_batch(self, chunk_rows: list[tuple[int, list[Any]]]) -> None:
        """Atomically replace text_chunks rows (used AFTER a shadow vector index has been promoted)."""
        if not chunk_rows:
            return
        with self._lock, self._conn:
            cur = self._conn.cursor()
            for rid, chunks in chunk_rows:
                cur.execute("DELETE FROM text_chunks WHERE record_id = ?", (int(rid),))
                for c in chunks:
                    cid = deterministic_chunk_id(rid, c.chunk_index)
                    cur.execute(
                        """
                        INSERT INTO text_chunks (chunk_id, record_id, chunk_index, char_start, char_end, text_preview, full_text)
                        VALUES (?, ?, ?, ?, ?, ?, ?)
                        """,
                        (cid, int(rid), c.chunk_index, c.char_start, c.char_end, c.text[:400], c.text),
                    )

    def update_revisits(self, revisits: dict[int, int]) -> None:
        if not revisits:
            return
        with self._lock, self._conn:
            self._conn.executemany(
                "UPDATE records_meta SET capture_time = ? WHERE record_id = ? AND capture_time < ?",
                ((ts, rid, ts) for rid, ts in revisits.items()),
            )

    def repair_filter_metadata(self, archive_path: Path) -> int:
        """Reconcile existing rows before workers start, without rebuilding tokens or vectors."""
        with self._lock:
            self._conn.execute("ATTACH DATABASE ? AS origin", (archive_path.resolve().as_uri() + "?mode=ro",))
            try:
                with self._conn:
                    return self._conn.execute(
                        """UPDATE records_meta AS m
                           SET capture_time = r.capture_time, image_count = r.image_count,
                               author_id = r.author_id, author_name = r.author_name
                           FROM origin.records AS r
                           WHERE m.record_id = r.id AND
                                 (m.capture_time != r.capture_time OR m.image_count != r.image_count
                                  OR m.author_id != r.author_id OR m.author_name != r.author_name)"""
                    ).rowcount
            finally:
                self._conn.execute("DETACH DATABASE origin")

    def update_record_meta_flags(self, record_id: int, *, is_starred: int, tags: list[str]) -> None:
        norm_tags = [t.strip() for t in tags if t.strip()]
        tags_text = "|" + "|".join(norm_tags) + "|" if norm_tags else ""
        tags_json_str = json.dumps(norm_tags, ensure_ascii=False)
        with self._lock, self._conn:
            self._conn.execute(
                "UPDATE records_meta SET is_starred = ?, tags_text = ?, tags_json = ? WHERE record_id = ?",
                (int(is_starred), tags_text, tags_json_str, int(record_id)),
            )

    def upsert_ocr(self, media_id: int, record_ids: list[int], image_url: str, ocr_text: str, *, fresh: bool = False) -> None:
        with self._index_write() as cur:
            self._write_ocr(cur, media_id, record_ids, image_url, ocr_text, fresh=fresh)

    def _write_ocr(
        self, cur: sqlite3.Cursor, media_id: int, record_ids: list[int],
        image_url: str, ocr_text: str, *, fresh: bool = False,
    ) -> None:
        if not fresh:
            self._remove_ocr(cur, int(media_id))
        cleaned = (ocr_text or "").strip()
        if cleaned and record_ids:
            tokens = tokenize_for_fts(cleaned)
            for rid in record_ids:
                cur.execute(
                    "INSERT INTO ocr_fts (media_id, record_id, image_url, ocr_tokens, raw_ocr) VALUES (?, ?, ?, ?, ?)",
                    (int(media_id), int(rid), image_url, tokens, cleaned),
                )
                cur.execute("INSERT INTO temp.fts_links VALUES ('ocr', ?, ?)", (int(media_id), cur.lastrowid))

    def refresh_ocr_links(self, archive_db: Any, media_ids: list[int]) -> None:
        """Use current owners, even when sync, import and recognition finish out of order."""
        for offset in range(0, len(media_ids), 128):
            batch = media_ids[offset:offset + 128]
            args = ",".join("?" for _ in batch)

            def load(conn):
                return conn.execute(
                    f"""SELECT m.id, m.url, m.ocr_text, group_concat(rm.record_id)
                        FROM media_map m JOIN record_media rm ON rm.media_id=m.id
                        WHERE m.id IN ({args}) AND m.ocr_status='DONE' AND m.ocr_text!=''
                        GROUP BY m.id""", batch,
                ).fetchall()

            # Acquire the index lock before taking the archive snapshot. The archive
            # transaction has already committed. Never hold its writer during FTS work.
            with self._lock:
                current = {mid: (url, text, ids) for mid, url, text, ids in archive_db.read(load)}
                with self._index_write() as cur:
                    for mid in batch:
                        if mid not in current:
                            self._remove_ocr(cur, mid)
                            continue
                        url, text, ids = current[mid]
                        self._write_ocr(cur, mid, [int(rid) for rid in ids.split(",")], url, text)

    def repair_ocr_links(self, archive_db: Any) -> int:
        """At startup compare only ID pairs. Retokenize only mismatched images."""
        with self._lock:
            self._conn.execute("ATTACH DATABASE ? AS origin", (archive_db.db_path.as_uri() + "?mode=ro",))
            try:
                affected = self._conn.execute(
                    """WITH wanted AS (
                           SELECT rm.media_id, rm.record_id FROM origin.record_media rm
                           JOIN origin.media_map m ON m.id=rm.media_id
                           WHERE m.ocr_status='DONE' AND trim(m.ocr_text)!=''
                       ), indexed AS (SELECT media_id, record_id FROM ocr_fts),
                       missing AS (SELECT * FROM wanted EXCEPT SELECT * FROM indexed),
                       obsolete AS (SELECT * FROM indexed EXCEPT SELECT * FROM wanted)
                       SELECT media_id FROM missing UNION SELECT media_id FROM obsolete"""
                ).fetchall()
            finally:
                self._conn.execute("DETACH DATABASE origin")
            self.refresh_ocr_links(archive_db, [row[0] for row in affected])
            return len(affected)

    def search_text_exact(self, query: str, limit: int = 40, flt: FtsFilter | None = None) -> list[int]:
        fts_query = build_fts5_match_query(query)
        if not fts_query:
            return []
        where_extra, params = self._build_filter_clause(flt, alias="m")
        sql = f"""
            SELECT f.record_id
            FROM records_fts f
            JOIN records_meta m ON m.record_id = f.record_id
            WHERE records_fts MATCH ? {where_extra}
            ORDER BY bm25(records_fts, 4.0, 2.0, 1.0) ASC, m.capture_time DESC
            LIMIT ?
        """
        with self._lock:
            try:
                rows = self._conn.execute(sql, [fts_query, *params, int(limit)]).fetchall()
            except sqlite3.OperationalError:
                return []
            return [int(r["record_id"]) for r in rows]

    def search_ocr_exact(self, query: str, limit: int = 40, flt: FtsFilter | None = None) -> list[dict[str, Any]]:
        fts_query = build_fts5_match_query(query)
        if not fts_query:
            return []
        where_extra, params = self._build_filter_clause(flt, alias="m")
        sql = f"""
            SELECT o.record_id, o.media_id, o.image_url, o.raw_ocr
            FROM ocr_fts o
            JOIN records_meta m ON m.record_id = o.record_id
            WHERE ocr_fts MATCH ? {where_extra}
            ORDER BY bm25(ocr_fts) ASC, m.capture_time DESC
            LIMIT ?
        """
        with self._lock:
            try:
                rows = self._conn.execute(sql, [fts_query, *params, int(limit) * 3]).fetchall()
            except sqlite3.OperationalError:
                return []
        grouped: dict[int, list[dict[str, Any]]] = {}
        order: list[int] = []
        for r in rows:
            rid = int(r["record_id"])
            if rid not in grouped:
                if len(order) >= limit:
                    continue
                grouped[rid] = []
                order.append(rid)
            grouped[rid].append(
                {
                    "media_id": int(r["media_id"]),
                    "image_url": str(r["image_url"]),
                    "ocr_text": str(r["raw_ocr"]),
                }
            )
        return [{"record_id": rid, "matched_images": grouped[rid]} for rid in order]

    def get_matching_record_ids(self, flt: FtsFilter | None) -> set[int] | None:
        if flt is None:
            return None
        where_extra, params = self._build_filter_clause(flt, alias="m")
        if not where_extra:
            return None
        sql = f"SELECT m.record_id FROM records_meta m WHERE 1=1 {where_extra}"
        with self._lock:
            rows = self._conn.execute(sql, params).fetchall()
            return {int(r["record_id"]) for r in rows}

    def get_chunks_for_record(self, record_id: int) -> list[dict[str, Any]]:
        with self._lock:
            rows = self._conn.execute(
                """
                SELECT chunk_id, record_id, chunk_index, char_start, char_end, text_preview,
                       CASE WHEN full_text != '' THEN full_text ELSE text_preview END AS full_text
                FROM text_chunks WHERE record_id = ? ORDER BY chunk_index ASC
                """,
                (int(record_id),),
            ).fetchall()
            return [dict(r) for r in rows]

    def get_chunk_info_map(self, chunk_ids: list[int]) -> dict[int, dict[str, Any]]:
        if not chunk_ids:
            return {}
        out: dict[int, dict[str, Any]] = {}
        with self._lock:
            for start in range(0, len(chunk_ids), 500):
                batch = chunk_ids[start : start + 500]
                placeholders = ",".join("?" for _ in batch)
                rows = self._conn.execute(
                    f"SELECT chunk_id, record_id, chunk_index, char_start, char_end, text_preview FROM text_chunks WHERE chunk_id IN ({placeholders})",
                    batch,
                ).fetchall()
                for r in rows:
                    out[int(r["chunk_id"])] = dict(r)
        return out

    def get_chunks_for_records(self, record_ids: list[int]) -> dict[int, dict[str, Any]]:
        """Batch fetch chunk metadata for a filtered subset of record_ids (indexed on record_id)."""
        if not record_ids:
            return {}
        out: dict[int, dict[str, Any]] = {}
        with self._lock:
            for start in range(0, len(record_ids), 500):
                batch = record_ids[start : start + 500]
                placeholders = ",".join("?" for _ in batch)
                rows = self._conn.execute(
                    f"SELECT chunk_id, record_id, chunk_index, char_start, char_end, text_preview FROM text_chunks WHERE record_id IN ({placeholders})",
                    batch,
                ).fetchall()
                for r in rows:
                    out[int(r["chunk_id"])] = dict(r)
        return out

    def rebuild_from_archive(self, archive_db: Any, *, chunk_size: int = 500, chunk_overlap: int = 80, fresh: bool = False) -> dict[str, int]:
        """Rebuild derived FTS5 rows cleanly in streamed batches with deterministic chunk IDs and no search blackout."""
        total_records = 0
        # Only rows already indexed before the scan can be orphans. A sync or
        # OCR worker may commit a new hit after the last archive page was read.
        with self._index_write() as cur:
            stale_ids = {r[0] for r in cur.execute("SELECT record_id FROM records_meta")}
            stale_media_ids = {
                r[0] for r in cur.execute("SELECT DISTINCT owner FROM temp.fts_links WHERE kind='ocr'")
            }

        def _fetch_records_batch(last_id: int, batch_size: int = 200):
            return archive_db.read(
                lambda conn: [
                    dict(r)
                    for r in conn.execute(
                        """
                        SELECT id, platform, record_type, title, content, content_format,
                               author_name, author_id, plain_text, capture_time, publish_time,
                               is_primary, is_starred, image_count, tags_json
                        FROM records WHERE id > ? ORDER BY id ASC LIMIT ?
                        """,
                        (last_id, batch_size),
                    ).fetchall()
                ]
            )

        last_id = 0
        while True:
            batch = _fetch_records_batch(last_id)
            if not batch:
                break
            self.upsert_records(batch, chunk_size=chunk_size, chunk_overlap=chunk_overlap, fresh=fresh)
            for row in batch:
                stale_ids.discard(int(row["id"]))
            total_records += len(batch)
            last_id = int(batch[-1]["id"])

        if stale_ids:
            with self._index_write() as cur:
                for rid in stale_ids:
                    cur.execute("DELETE FROM records_meta WHERE record_id = ?", (rid,))
                    self._remove_text(cur, rid)
                    cur.execute("DELETE FROM text_chunks WHERE record_id = ?", (rid,))

        # Re-read owners under the index lock per page. A shared image may have
        # gained a second reference after the catalog scan.
        active_media = archive_db.read(
            lambda conn: [
                r[0] for r in conn.execute(
                    """SELECT m.id FROM media_map m
                       WHERE m.ocr_status='DONE' AND m.ocr_text!=''
                         AND EXISTS (SELECT 1 FROM record_media rm WHERE rm.media_id=m.id)"""
                )
            ]
        )
        total_ocr = len(active_media)
        self.refresh_ocr_links(archive_db, sorted(stale_media_ids.union(active_media)))

        return {"records_indexed": total_records, "ocr_indexed": total_ocr}
