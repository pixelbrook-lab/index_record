"""Private, resumable receipts for ZIP deliveries. Never expose archive read APIs to senders."""
from __future__ import annotations

import hashlib
import json
import os
import re
import secrets
import sqlite3
import threading
import time
import zipfile
from contextlib import closing
from pathlib import Path

from app.security import hash_token, validate_zip_member
from app.services.importer import import_backup_zip

REQUIRED = {"records.jsonl": "recordsCount", "snapshots.jsonl": "snapshotsCount", "raw_data.jsonl": "rawDataCount"}
SHA = re.compile("[a-f0-9]{64}")
MAX_UPLOAD = 512 * 1024 * 1024


def inspect_zip(path: Path) -> dict:
    """Check the entire input before mutating the archive. Capture queues stay in the original ZIP."""
    with zipfile.ZipFile(path) as z:
        size = 0
        found = set()
        for item in z.infolist():
            name = validate_zip_member(item, accumulated_bytes=size)
            if name != item.filename or name in found or (name not in REQUIRED and name != "manifest.json"):
                raise ValueError("unexpected archive member")
            found.add(name)
            size += item.file_size
        if "manifest.json" not in found or not ("records.jsonl" in found or "snapshots.jsonl" in found):
            raise ValueError("missing archive member")
        if z.getinfo("manifest.json").file_size > 2 * 1024 * 1024:
            raise ValueError("oversized manifest")
        doc = json.loads(z.read("manifest.json"))
        if not isinstance(doc, dict) or doc.get("version") != 1 or doc.get("format") != "index_record_backup":
            raise ValueError("not a v1 database backup")
        if doc.get("mode","full") not in ("full","incremental"):
            raise ValueError("invalid mode")
        for key in ("archiveId", "previousArchiveId"):
            if key in doc and not re.fullmatch(r"[0-9a-fA-F-]{36}", str(doc[key])):
                raise ValueError("invalid archive ID")
        if doc.get("previousArchiveId") and (doc.get("mode") != "incremental" or doc.get("previousArchiveId") == doc.get("archiveId")):
            raise ValueError("invalid predecessor")
        for name, key in REQUIRED.items():
            count = 0
            if name in found:
                with z.open(name) as source:
                    while line := source.readline(16 * 1024 * 1024 + 1):
                        if len(line) > 16 * 1024 * 1024:
                            raise ValueError("oversized record")
                        if not line.strip():
                            continue
                        obj = json.loads(line)
                        if not isinstance(obj, dict):
                            raise ValueError("invalid entry")
                        count += 1
            if count != doc.get(key, 0):
                raise ValueError("incomplete archive")
        return doc


class Inbox:
    def __init__(self, container):
        self.container = container
        self.root = container.paths.root / "backup-inbox"
        self.root.mkdir(exist_ok=True, mode=0o700)
        self.lock = threading.Lock()
        self.stop = threading.Event()
        self.wake = threading.Event()
        self.worker = None
        with closing(self._connect()) as c, c:
            c.executescript("""
            CREATE TABLE IF NOT EXISTS senders (
                id INTEGER PRIMARY KEY, name TEXT NOT NULL, digest TEXT UNIQUE NOT NULL,
                created INTEGER NOT NULL, revoked INTEGER);
            CREATE TABLE IF NOT EXISTS receipts (
                id INTEGER PRIMARY KEY, sender INTEGER NOT NULL, sha TEXT NOT NULL, size INTEGER NOT NULL,
                created INTEGER NOT NULL, mode TEXT NOT NULL, archive_id TEXT, previous_id TEXT,
                state TEXT NOT NULL, detail TEXT NOT NULL DEFAULT '',
                UNIQUE(sender, sha), UNIQUE(sender, archive_id));
            CREATE INDEX IF NOT EXISTS receipt_jobs ON receipts(state, id);
            """)
            c.execute("UPDATE receipts SET state='queued' WHERE state='processing'")

    def _connect(self):
        conn = sqlite3.connect(self.root / "inbox.sqlite", timeout=10)
        conn.row_factory = sqlite3.Row
        return conn

    def issue(self, name: str):
        token = "ird_" + secrets.token_urlsafe(32)
        with closing(self._connect()) as c, c:
            cur = c.execute("INSERT INTO senders(name,digest,created) VALUES(?,?,?)",
                            (name, hash_token(token), int(time.time()*1000)))
            return {"id": cur.lastrowid, "name": name, "token": token}

    def owner(self, token: str):
        if not token.startswith("ird_"):
            return None
        with closing(self._connect()) as c:
            sender = c.execute("SELECT id FROM senders WHERE digest=? AND revoked IS NULL", (hash_token(token),)).fetchone()
            return sender[0] if sender else None

    def revoke(self, sender: int):
        with closing(self._connect()) as c, c:
            c.execute("UPDATE senders SET revoked=? WHERE id=? AND revoked IS NULL", (int(time.time()*1000),sender))

    def dashboard(self):
        with closing(self._connect()) as c:
            return {
                "senders": [dict(r) for r in c.execute("SELECT id,name,created,revoked FROM senders ORDER BY id DESC")],
                "receipts": [dict(r) for r in c.execute("""SELECT r.id,s.name,r.sha,r.size,r.created,r.mode,r.state,r.detail
                    FROM receipts r JOIN senders s ON r.sender=s.id ORDER BY r.id DESC LIMIT 100""")],
                "totalBytes": c.execute("SELECT coalesce(sum(size),0) FROM receipts").fetchone()[0],
            }

    def receipt(self, sender: int, sha: str):
        with closing(self._connect()) as c:
            row = c.execute("SELECT sha, state, size, detail FROM receipts WHERE sender=? AND sha=?", (sender,sha)).fetchone()
            return dict(row) if row else None

    def original(self, rid: int):
        with closing(self._connect()) as c:
            row = c.execute("SELECT sender,sha FROM receipts WHERE id=?", (rid,)).fetchone()
            return self.path(*row) if row else None

    def path(self, sender: int, sha: str):
        if not SHA.fullmatch(sha):
            raise ValueError("invalid digest")
        return self.root / f"{sender}-{sha}.zip"

    def accept(self, sender: int, sha: str, file: Path):
        info = inspect_zip(file)
        target = self.path(sender,sha)
        with self.lock, closing(self._connect()) as c, c:
            if not c.execute("SELECT 1 FROM senders WHERE id=? AND revoked IS NULL",(sender,)).fetchone():
                raise PermissionError("revoked")
            existing = self.receipt(sender,sha)
            if existing and target.is_file():
                return existing
            if not existing:
                c.execute("""INSERT INTO receipts(sender,sha,size,created,mode,archive_id,previous_id,state)
                    VALUES(?,?,?,?,?,?,?,'queued')""", (sender,sha,file.stat().st_size,int(time.time()*1000),
                    info.get("mode","full"),info.get("archiveId"),info.get("previousArchiveId")))
            else:
                c.execute("UPDATE receipts SET state='queued' WHERE sender=? AND sha=?", (sender,sha))
            os.replace(file,target)
        self.wake.set()
        return self.receipt(sender,sha)

    def retry(self, rid: int):
        with closing(self._connect()) as c, c:
            c.execute("UPDATE receipts SET state='queued',detail='' WHERE id=? AND state IN ('failed','waiting')", (rid,))
        self.wake.set()

    def process_one(self):
        with closing(self._connect()) as c, c:
            job = c.execute("SELECT * FROM receipts WHERE state='queued' ORDER BY id LIMIT 1").fetchone()
            if not job:
                return False
            rid = job["id"]
            if job["previous_id"] and not c.execute(
                "SELECT 1 FROM receipts WHERE sender=? AND archive_id=? AND state='imported'",
                (job["sender"],job["previous_id"])
            ).fetchone():
                c.execute("UPDATE receipts SET state='waiting',detail='缺少前序包，补齐后自动继续' WHERE id=?", (rid,))
                return True
            c.execute("UPDATE receipts SET state='processing' WHERE id=?", (rid,))
        try:
            p = self.path(job["sender"],job["sha"])
            with p.open("rb") as stream:
                if hashlib.file_digest(stream,"sha256").hexdigest() != job["sha"]:
                    raise ValueError("inbox file changed")
            box = self.container
            cfg = box.settings_manager.get().embedding
            result = import_backup_zip(p, box.archive_db, box.fts_db, vector_store=box.vector_store,
                                       chunk_size=cfg.chunk_size, chunk_overlap=cfg.chunk_overlap)
            if result["records_rejected"] or result["snapshots_rejected"]:
                state = "failed"
                message = "有记录或快照被拒收，请检查原包"
            else:
                state = "imported"
                message = "记录和快照已处理"
                if job["mode"]=="incremental" and not job["previous_id"]:
                    message += "，旧版增量包无法核对连续性"
                if result["manifest"].get("rawDataCount"):
                    message += "，原始采集队列仅保留在 ZIP"
        except Exception as error:
            state, message = "failed", "处理失败（" + type(error).__name__ + "）"
        with closing(self._connect()) as c, c:
            c.execute("UPDATE receipts SET state=?,detail=? WHERE id=?", (state,message,rid))
            if state=="imported" and job["archive_id"]:
                c.execute("""UPDATE receipts SET state='queued',detail='' WHERE state='waiting'
                             AND sender=? AND previous_id=?""", (job["sender"],job["archive_id"]))
        return True

    def start(self):
        def drain():
            while not self.stop.is_set():
                self.wake.clear()
                try:
                    if self.process_one():
                        continue
                except sqlite3.Error:
                    self.wake.wait(5)
                    continue
                self.wake.wait()
        self.worker = threading.Thread(target=drain, name="backup-inbox", daemon=True)
        self.worker.start()

    def close(self):
        self.stop.set()
        self.wake.set()
        if self.worker:
            self.worker.join()
