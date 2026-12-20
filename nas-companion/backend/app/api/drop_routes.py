"""Authenticated, write-only backup inbox. No session cookies or mobile sync tokens on device routes."""
import asyncio
import hashlib
import os
import sqlite3
import tempfile
import zipfile
import zlib
from pathlib import Path

from fastapi import APIRouter, Depends, HTTPException, Request, Response
from pydantic import BaseModel, Field
from starlette.responses import FileResponse

from app.api.deps import require_admin_session
from app.services.backup_inbox import Inbox, MAX_UPLOAD, SHA

router = APIRouter(prefix="/api/v1/drop", tags=["drop"])
admin = APIRouter(prefix="/api/v1/admin/drops", dependencies=[Depends(require_admin_session)])


def inbox(request: Request) -> Inbox:
    return request.app.state.inbox


def device(request: Request, box: Inbox = Depends(inbox)) -> int:
    scheme, _, token = request.headers.get("Authorization", "").partition(" ")
    sender = box.owner(token) if scheme.lower() == "bearer" else None
    if not sender:
        raise HTTPException(401, "无效或已吊销的备份投递凭据")
    return sender


@router.get("/self")
def check_device(sender: int = Depends(device)):
    return {"service": "index-record-drop", "protocol": 1, "device": sender, "maxBytes": MAX_UPLOAD}


@router.get("/receipts/{digest}")
def check_receipt(digest: str, sender: int = Depends(device), box: Inbox = Depends(inbox)):
    result = box.receipt(sender, digest) if SHA.fullmatch(digest) else None
    if not result:
        raise HTTPException(404, "未收到此文件")
    return result


@router.post("/zip", status_code=202)
async def receive_zip(request: Request, sender: int = Depends(device), box: Inbox = Depends(inbox)):
    digest = request.headers.get("x-archive-sha256", "")
    if not SHA.fullmatch(digest):
        raise HTTPException(400, "请提供 ZIP 的 SHA-256")
    size = request.headers.get("content-length", "")
    if not (size.isdecimal() and 0 < int(size) <= MAX_UPLOAD):
        raise HTTPException(413, "需要非空 ZIP，最大 512 MiB")
    if request.headers.get("content-type", "").split(";")[0] != "application/zip":
        raise HTTPException(415, "仅接受 ZIP 备份")
    tmp = None
    try:
        with tempfile.NamedTemporaryFile(dir=box.root, prefix="receive-", suffix=".part", delete=False) as f:
            tmp = Path(f.name)
            count = 0
            sha = hashlib.sha256()
            async for chunk in request.stream():
                count += len(chunk)
                if count > MAX_UPLOAD:
                    raise HTTPException(413, "备份超过 512 MiB")
                sha.update(chunk)
                await asyncio.to_thread(f.write, chunk)
            if count != int(size) or sha.hexdigest() != digest:
                raise HTTPException(400, "备份长度或摘要不匹配")
            f.flush()
            await asyncio.to_thread(os.fsync, f.fileno())
        return await asyncio.to_thread(box.accept, sender, digest, tmp)
    except sqlite3.IntegrityError:
        raise HTTPException(409, "归档编号和已接收的 ZIP 冲突")
    except PermissionError:
        raise HTTPException(403, "无法写入，请检查授权与存储目录")
    except (ValueError, RuntimeError, zipfile.BadZipFile, zlib.error, EOFError):
        raise HTTPException(422, "无法验证备份，请检查 v1 清单、行数和压缩包完整性")
    finally:
        if tmp:
            tmp.unlink(missing_ok=True)


class SenderName(BaseModel):
    name: str = Field(min_length=1, max_length=64)


@admin.get("")
def dashboard(box: Inbox = Depends(inbox)):
    return box.dashboard()


@admin.post("/tokens")
def issue(payload: SenderName, response: Response, box: Inbox = Depends(inbox)):
    if not payload.name.strip():
        raise HTTPException(400, "请填写设备名称")
    response.headers["Cache-Control"] = "no-store"
    return box.issue(payload.name.strip())


@admin.delete("/tokens/{sender}")
def revoke(sender: int, box: Inbox = Depends(inbox)):
    box.revoke(sender)
    return {"ok": True}


@admin.post("/{rid}/retry")
def retry(rid: int, box: Inbox = Depends(inbox)):
    box.retry(rid)
    return {"ok": True}


@admin.get("/{rid}/file")
def download(rid: int, box: Inbox = Depends(inbox)):
    path = box.original(rid)
    if not path or not path.is_file():
        raise HTTPException(404, "未找到原包")
    return FileResponse(path, filename=f"index-record-{rid}.zip", media_type="application/zip",
                        headers={"Cache-Control": "private, no-store"})
