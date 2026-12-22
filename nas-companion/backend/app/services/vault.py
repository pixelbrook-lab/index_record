"""Private local backup sets. User input never selects a host path or replaces a running data volume."""

from __future__ import annotations

import hashlib
import json
import os
import re
import shutil
import sqlite3
import threading
import time
import uuid
from contextlib import closing
from datetime import datetime, timezone
from pathlib import Path

from app.config import AppSettings, DataPaths, atomic_write_text
from app.db.archive_db import ArchiveDB
from app.db.fts_db import SearchFtsDB
from app.security import safe_media_path

ID_RE = re.compile(r"[0-9]{8}T[0-9]{6}Z-[0-9a-f]{10}")
HASH_RE = re.compile(r"[0-9a-f]{64}")


def new_id():
    return datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%SZ-") + uuid.uuid4().hex[:10]


def _valid(value: str):
    if not ID_RE.fullmatch(value):
        raise ValueError("备份编号无效")
    return value


def sha_file(path: Path):
    with path.open("rb") as source:
        digest = hashlib.sha256()
        for block in iter(lambda: source.read(512 * 1024), b""):
            digest.update(block)
        return digest.hexdigest()


def _copy(source: Path, target: Path, expected: str):
    target.parent.mkdir(parents=True, exist_ok=True, mode=0o700)
    with source.open("rb") as src, target.open("xb") as dst:
        digest = hashlib.sha256()
        for block in iter(lambda: src.read(512 * 1024), b""):
            digest.update(block)
            dst.write(block)
        dst.flush()
        os.fsync(dst.fileno())
    if digest.hexdigest() != expected:
        raise ValueError("文件校验不一致，未完成复制")


def _open_ro(path: Path):
    return sqlite3.connect(path.resolve().as_uri() + "?mode=ro&immutable=1", uri=True)


def _originals(conn: sqlite3.Connection):
    """Include content-addressed originals even when a URL now points elsewhere."""
    source = "SELECT sha256,ext,thumb_ready FROM media_map WHERE status='DONE'"
    # Sets created before 1.6 have no version pins. Keep them restorable.
    if conn.execute("SELECT 1 FROM sqlite_master WHERE type='table' AND name='history_images'").fetchone():
        source += " UNION ALL SELECT sha256,ext,0 FROM history_images WHERE sha256!=''"
    return conn.execute(
        "SELECT sha256,ext,max(thumb_ready) FROM (" + source + ") GROUP BY sha256,ext ORDER BY sha256,ext"
    ).fetchall()


def _check_db(c):
    if c.execute("PRAGMA quick_check").fetchone()[0] != "ok" or c.execute("PRAGMA foreign_key_check").fetchone():
        raise ValueError("数据库完整性检查未通过")
    return {
        k: c.execute(f"SELECT count(*) FROM {k}").fetchone()[0] for k in ("records", "snapshots", "smart_folders")
    }


class Vault:
    def __init__(self, app):
        self.app = app
        self.root = Path(os.environ.get("INDEX_RECORD_BACKUP_DIR") or app.paths.root / "library-backups").resolve()
        self.sets = self.root / "sets"
        self.blobs = self.root / "objects"
        self.restores = self.root / "restored"
        self.last_scan = app.paths.db_dir / "integrity-report.json"
        self.lock = threading.Lock()
        self.stop = threading.Event()
        self.thread = None
        self.job = None

    def _object(self, sha):
        if not HASH_RE.fullmatch(sha):
            raise ValueError("备份内容标识无效")
        f = self.blobs / sha[:2] / sha
        if not f.resolve().is_relative_to(self.root) or f.is_symlink():
            raise ValueError("备份内容路径不可用")
        return f

    def preview(self, name):
        folder = self.sets / _valid(name)
        if folder.is_symlink() or not folder.resolve().is_relative_to(self.root):
            raise ValueError("备份目录不正确")
        try:
            summary = json.loads((folder / "summary.json").read_text(encoding="utf8"))
            if summary["id"] != name or summary["format"] != 1:
                raise ValueError("备份格式不兼容")
            return summary
        except (OSError, KeyError, TypeError, json.JSONDecodeError) as exc:
            raise ValueError("无法读取备份清单") from exc

    def overview(self):
        result = []
        if self.sets.is_dir():
            for p in sorted(self.sets.iterdir(), reverse=True):
                if not ID_RE.fullmatch(p.name):
                    continue
                try:
                    result.append(self.preview(p.name))
                except ValueError:
                    result.append({"id": p.name, "error": True})
        with self.lock:
            job = dict(self.job) if self.job else None
        report = None
        if self.last_scan.is_file():
            try:
                report = json.loads(self.last_scan.read_text(encoding="utf8"))
            except (OSError, ValueError):
                pass
        return {
            "sets": result,
            "job": job,
            "scan": report,
            "directory": str(self.root),
            "restored": sorted([p.name for p in self.restores.iterdir() if ID_RE.fullmatch(p.name)], reverse=True)
            if self.restores.is_dir()
            else [],
        }

    def _store_file(self, src: Path, sha: str):
        target = self._object(sha)
        if target.exists():
            if not target.is_file() or target.stat().st_size != src.stat().st_size:
                raise ValueError("备份中的已有对象尺寸不符，请先核查存储")
            return 0
        tmp = target.with_suffix("." + uuid.uuid4().hex + ".tmp")
        try:
            _copy(src, tmp, sha)
            os.replace(tmp, target)
            return target.stat().st_size
        finally:
            tmp.unlink(missing_ok=True)

    def backup(self, progress):
        paths = self.app.paths
        name = new_id()
        self.root.mkdir(parents=True, exist_ok=True, mode=0o700)
        self.sets.mkdir(mode=0o700, exist_ok=True)
        if self.sets.is_symlink() or self.blobs.is_symlink():
            raise ValueError("备份路径不能为符号链接")
        folder = self.sets / ("." + name + ".tmp")
        folder.mkdir(mode=0o700)
        try:
            path = folder / "archive.sqlite"
            progress(0, 0, "创建一致的数据库快照")
            with (
                closing(sqlite3.connect(paths.archive_db.as_uri() + "?mode=ro", uri=True)) as origin,
                closing(sqlite3.connect(path)) as dst,
            ):

                def copied(status, remaining, total):
                    progress(total - remaining, total, "复制数据库")

                origin.backup(dst, pages=512, sleep=0.05, progress=copied)
                dst.execute("PRAGMA journal_mode=DELETE")
                dst.execute("DELETE FROM sessions")
                dst.commit()
                counts = _check_db(dst)
                items = _originals(dst)
            config = folder / "settings.json"
            atomic_write_text(config, self.app.settings_manager.get().model_dump_json())
            manifest = folder / "files.jsonl"
            total = written = 0
            with manifest.open("w", encoding="utf8", newline="\n") as f:
                for index, (sha, ext, ready) in enumerate(items):
                    progress(index, len(items), "备份原图与缩略图")
                    src = safe_media_path(paths.media_orig_dir, sha, ext)
                    if not src.is_file():
                        raise ValueError("已归档的原图缺失，请先运行一致性检查")
                    written += self._store_file(src, sha)
                    total += src.stat().st_size
                    thumb_sha = None
                    if ready:
                        thumb = safe_media_path(paths.media_thumb_dir, sha, "webp")
                        if not thumb.is_file():
                            raise ValueError("缩略图缺失，请先运行一致性检查")
                        thumb_sha = sha_file(thumb)
                        written += self._store_file(thumb, thumb_sha)
                        total += thumb.stat().st_size
                    f.write(json.dumps([sha, ext, thumb_sha]) + "\n")
                f.flush()
                os.fsync(f.fileno())
            hashes = {f.name: sha_file(f) for f in [path, config, manifest]}
            fixed = sum(f.stat().st_size for f in [path, config, manifest])
            summary = {
                "format": 1,
                "id": name,
                **counts,
                "images": len(items),
                "time": int(time.time() * 1000),
                "bytes": total + fixed,
                "written": written + fixed,
                "hashes": hashes,
            }
            atomic_write_text(folder / "summary.json", json.dumps(summary))
            folder.rename(self.sets / name)
            return summary
        except BaseException:
            shutil.rmtree(folder, ignore_errors=True)
            raise

    def _checked(self, name):
        summary = self.preview(name)
        folder = self.sets / name
        for f in ("archive.sqlite", "settings.json", "files.jsonl"):
            src = folder / f
            if src.is_symlink() or sha_file(src) != summary["hashes"][f]:
                raise ValueError("备份元数据校验失败")
        with closing(_open_ro(folder / "archive.sqlite")) as c:
            if any(summary[k] != v for k, v in _check_db(c).items()):
                raise ValueError("数据库与备份清单不一致")
            expected = {(sha, ext): bool(thumb) for sha, ext, thumb in _originals(c)}
        settings = AppSettings.model_validate_json((folder / "settings.json").read_text(encoding="utf8"))
        files = []
        with (folder / "files.jsonl").open(encoding="utf8") as f:
            for line in f:
                sha, ext, thumb = json.loads(line)
                if expected.pop((sha, ext), None) != bool(thumb):
                    raise ValueError("图片清单与数据库不一致")
                safe_media_path(self.app.paths.media_orig_dir, sha, ext)
                files.append((sha, ext, thumb))
        if expected or len(files) != summary["images"]:
            raise ValueError("备份缺少图片清单")
        return folder, summary, settings, files

    def verify(self, progress, name):
        progress(0, 0, "核验数据库与配置")
        folder, summary, _, files = self._checked(name)
        for i, (sha, _, thumb) in enumerate(files):
            progress(i, len(files), "逐个核对文件哈希")
            for key in (sha, thumb):
                if key and sha_file(self._object(key)) != key:
                    raise ValueError("备份文件校验失败，原件未改动")
        return {"id": name, "checked": summary["images"]}

    def recover(self, progress, name):
        progress(0, 0, "核对恢复来源")
        folder, summary, settings, files = self._checked(name)
        self.restores.mkdir(exist_ok=True, mode=0o700)
        if self.restores.is_symlink():
            raise ValueError("不允许重定向恢复目录")
        run = new_id()
        tmp = self.restores / ("." + run + ".tmp")
        free = shutil.disk_usage(self.restores).free
        if free < summary["bytes"] + 2 * (folder / "archive.sqlite").stat().st_size:
            raise ValueError("独立恢复目录空间不足")
        tmp.mkdir(mode=0o700)
        try:
            paths = DataPaths(tmp)
            paths.ensure_dirs()
            for file, dest in (("archive.sqlite", paths.archive_db), ("settings.json", paths.settings_file)):
                _copy(folder / file, dest, summary["hashes"][file])
            for i, (sha, ext, thumb) in enumerate(files):
                progress(i, len(files), "在新目录恢复媒体")
                _copy(self._object(sha), safe_media_path(paths.media_orig_dir, sha, ext), sha)
                if thumb:
                    _copy(self._object(thumb), safe_media_path(paths.media_thumb_dir, sha, "webp"), thumb)
            progress(0, 0, "重建独立目录的全文与 OCR 索引")
            with closing(ArchiveDB(paths.archive_db)) as archive, closing(SearchFtsDB(paths.fts_db)) as fts:

                def reset(c):
                    # An independent restore may diverge from the live archive.
                    # Never reuse device acknowledgements from its parent lineage.
                    c.execute("UPDATE archive_identity SET uid=randomblob(16),generation=1")
                    c.execute("DELETE FROM sessions")
                    c.execute("INSERT OR IGNORE INTO vector_status(record_id) SELECT id FROM records")
                    c.execute("UPDATE vector_status SET status='PENDING',chunk_count=0,last_error=''")
                    c.execute(
                        "UPDATE media_map SET vision_status='PENDING' WHERE status='DONE' AND vision_status='DONE'"
                    )

                archive.write(reset)
                res = fts.rebuild_from_archive(
                    archive,
                    chunk_size=settings.embedding.chunk_size,
                    chunk_overlap=settings.embedding.chunk_overlap,
                    fresh=True,
                )
                if res["records_indexed"] != summary["records"]:
                    raise ValueError("恢复的全文索引行数不符")
                archive.read(_check_db)
                if fts._conn.execute("PRAGMA quick_check").fetchone()[0] != "ok":
                    raise ValueError("重建索引校验失败")
            final = self.restores / run
            tmp.rename(final)
            return {
                "id": name,
                "directory": str(final),
                "records": summary["records"],
                "snapshots": summary["snapshots"],
            }
        except BaseException:
            shutil.rmtree(tmp, ignore_errors=True)
            raise

    def inspect(self, progress):
        result = {
            "time": int(time.time() * 1000),
            "missing": 0,
            "corrupt": 0,
            "thumbnailMissing": 0,
            "examples": [],
        }
        progress(0, 0, "检查归档与索引数据库")
        with closing(sqlite3.connect(self.app.paths.archive_db.as_uri() + "?mode=ro", uri=True)) as c:
            c.execute("ATTACH DATABASE ? AS f", (self.app.paths.fts_db.as_uri() + "?mode=ro",))
            result["archiveOK"] = c.execute("PRAGMA main.quick_check").fetchone()[0] == "ok"
            result["searchOK"] = c.execute("PRAGMA f.quick_check").fetchone()[0] == "ok"
            result["indexMismatch"] = (
                c.execute("""SELECT count(*) FROM records r LEFT JOIN f.records_meta m ON m.record_id=r.id
                WHERE m.record_id IS NULL OR m.image_count!=r.image_count OR m.capture_time!=r.capture_time""").fetchone()[
                    0
                ]
            )
            result["extraIndex"] = (
                c.execute("""SELECT count(*) FROM f.records_meta m LEFT JOIN records r ON m.record_id=r.id
                WHERE r.id IS NULL""").fetchone()[0]
            )
            rows = c.execute(
                """SELECT id,sha256,ext,thumb_ready FROM media_map WHERE status='DONE'
                   UNION ALL
                   SELECT min(p.media_id),p.sha256,p.ext,0 FROM history_images p
                   WHERE p.sha256!='' AND NOT EXISTS (
                        SELECT 1 FROM media_map m WHERE m.sha256=p.sha256 AND m.ext=p.ext AND m.status='DONE'
                   ) GROUP BY p.sha256,p.ext"""
            ).fetchall()
        for i, (mid, sha, ext, thumb) in enumerate(rows):
            progress(i, len(rows), "核对磁盘原图与缩略图")
            try:
                src = safe_media_path(self.app.paths.media_orig_dir, sha, ext)
                icon = safe_media_path(self.app.paths.media_thumb_dir, sha, "webp")
                reason = (
                    "missing"
                    if not src.is_file()
                    else "corrupt"
                    if sha_file(src) != sha
                    else "thumbnailMissing"
                    if thumb and not icon.is_file()
                    else None
                )
            except (ValueError, OSError):
                reason = "missing"
            if reason:
                result[reason] += 1
                if len(result["examples"]) < 100:
                    result["examples"].append({"id": mid, "reason": reason})
        atomic_write_text(self.last_scan, json.dumps(result))
        return result

    def run(self, action, name=None):
        if action in ("verify", "recover"):
            self.preview(name or "")
        with self.lock:
            if self.thread and self.thread.is_alive():
                raise RuntimeError("已有维护任务运行中")
            self.job = {
                "action": action,
                "result": None,
                "state": "running",
                "phase": "准备中",
                "done": 0,
                "total": 0,
                "start": int(time.time() * 1000),
            }
            self.stop.clear()

            def progress(done, total, phase):
                if self.stop.is_set():
                    raise InterruptedError("已取消")
                with self.lock:
                    self.job.update(done=done, total=total, phase=phase)

            def worker():
                try:
                    if action == "fingerprints":
                        from app.services.picture_search import index_hashes

                        result = index_hashes(self.app, progress)
                    elif action == "backup":
                        result = self.backup(progress)
                    elif action == "inspect":
                        result = self.inspect(progress)
                    elif action == "verify":
                        result = self.verify(progress, name)
                    elif action == "recover":
                        result = self.recover(progress, name)
                    else:
                        raise ValueError("不支持的维护任务")
                    with self.lock:
                        self.job.update(state="done", phase="已完成", result=result)
                except InterruptedError:
                    with self.lock:
                        self.job.update(state="cancelled", phase="已取消")
                except Exception as exc:
                    # Never echo raw configuration or filesystem exceptions to the client.
                    reason = (
                        str(exc)
                        if type(exc) is ValueError and len(str(exc)) < 140
                        else "操作失败，请检查备份完整性、卷权限及可用空间"
                    )
                    with self.lock:
                        self.job.update(state="failed", phase=reason)

            self.thread = threading.Thread(target=worker, name="library-maintenance", daemon=True)
            self.thread.start()
            return dict(self.job)

    def close(self):
        self.stop.set()
        if self.thread:
            self.thread.join(timeout=20)
