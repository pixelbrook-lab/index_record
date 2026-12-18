from __future__ import annotations

import threading
import time
from typing import Any

from fastapi import APIRouter, Depends, HTTPException, Request, Response, status
from pydantic import BaseModel, Field

from app.api.deps import (
    SESSION_COOKIE_NAME,
    AppContainer,
    AuthPrincipal,
    _authenticate_request,
    get_client_ip,
    get_container,
    is_https_request,
    require_admin_session,
)
from app.security import (
    generate_bearer_token,
    generate_session_token,
    hash_password,
    hash_token,
    verify_password,
)

router = APIRouter(prefix="/api/v1/auth", tags=["auth"])
_setup_lock = threading.Lock()


class PasswordPayload(BaseModel):
    password: str = Field(min_length=8, max_length=128)


class LoginPayload(BaseModel):
    password: str = Field(min_length=1, max_length=128)


class ChangePasswordPayload(BaseModel):
    current_password: str = Field(min_length=1, max_length=128)
    new_password: str = Field(min_length=8, max_length=128)


class CreateTokenPayload(BaseModel):
    name: str = Field(min_length=1, max_length=64)


def _issue_session_cookie(
    request: Request,
    response: Response,
    container: AppContainer,
) -> None:
    settings = container.settings_manager.get()
    raw_session = generate_session_token()
    shash = hash_token(raw_session)
    now = int(time.time() * 1000)
    ttl_seconds = settings.auth.session_ttl_hours * 3600
    expires_at = now + ttl_seconds * 1000
    ip = get_client_ip(request, settings.auth.trust_proxy_headers)
    ua = request.headers.get("user-agent", "")[:240]

    container.archive_db.write(
        lambda conn: (
            conn.execute("DELETE FROM sessions WHERE expires_at < ?", (now,)),
            conn.execute(
                "INSERT INTO sessions (token_hash, created_at, expires_at, last_seen_at, user_agent, ip) VALUES (?, ?, ?, ?, ?, ?)",
                (shash, now, expires_at, now, ua, ip),
            ),
        )
    )
    secure = is_https_request(request, settings.auth.trust_proxy_headers)
    response.set_cookie(
        key=SESSION_COOKIE_NAME,
        value=raw_session,
        max_age=ttl_seconds,
        httponly=True,
        secure=secure,
        samesite="strict",
        path="/",
    )


@router.get("/status")
def auth_status(request: Request, container: AppContainer = Depends(get_container)) -> dict[str, Any]:
    settings = container.settings_manager.get()
    initialized = bool(settings.auth.admin_password_hash)
    principal = _authenticate_request(request, container) if initialized else None
    return {
        "initialized": initialized,
        "authenticated": principal is not None,
        "principal": {"kind": principal.kind, "subject": principal.subject} if principal else None,
    }


@router.post("/setup")
def auth_setup(
    body: PasswordPayload,
    request: Request,
    response: Response,
    container: AppContainer = Depends(get_container),
) -> dict[str, Any]:
    with _setup_lock:
        settings = container.settings_manager.get()
        if settings.auth.admin_password_hash:
            raise HTTPException(status_code=status.HTTP_409_CONFLICT, detail="管理员口令已初始化")
        settings.auth.admin_password_hash = hash_password(body.password)
        container.settings_manager.update(settings)
    _issue_session_cookie(request, response, container)
    container.worker_manager.add_alert("info", "auth", "已完成管理员口令首次初始化")
    return {"ok": True, "initialized": True}


@router.post("/login")
def auth_login(
    body: LoginPayload,
    request: Request,
    response: Response,
    container: AppContainer = Depends(get_container),
) -> dict[str, Any]:
    settings = container.settings_manager.get()
    if not settings.auth.admin_password_hash:
        raise HTTPException(status_code=status.HTTP_400_BAD_REQUEST, detail="系统尚未初始化管理员口令")

    client_ip = get_client_ip(request, settings.auth.trust_proxy_headers)
    locked_for = container.rate_limiter.check_locked(client_ip)
    if locked_for > 0:
        raise HTTPException(
            status_code=status.HTTP_429_TOO_MANY_REQUESTS,
            detail=f"失败次数过多，已暂时锁定，请 {locked_for} 秒后重试",
            headers={"Retry-After": str(locked_for)},
        )

    if not verify_password(settings.auth.admin_password_hash, body.password):
        retry_after = container.rate_limiter.record_failure(client_ip)
        if retry_after > 0:
            container.worker_manager.add_alert("warn", "auth", f"来源 {client_ip} 连续登录失败，已锁定 {retry_after}s")
            raise HTTPException(
                status_code=status.HTTP_429_TOO_MANY_REQUESTS,
                detail=f"口令错误，连续失败次数过多，已锁定 {retry_after} 秒",
                headers={"Retry-After": str(retry_after)},
            )
        raise HTTPException(status_code=status.HTTP_401_UNAUTHORIZED, detail="管理员口令错误")

    container.rate_limiter.record_success(client_ip)
    _issue_session_cookie(request, response, container)
    return {"ok": True}


@router.post("/logout")
def auth_logout(
    request: Request,
    response: Response,
    container: AppContainer = Depends(get_container),
) -> dict[str, Any]:
    token = request.cookies.get(SESSION_COOKIE_NAME, "").strip()
    if token:
        shash = hash_token(token)
        container.archive_db.write(lambda conn: conn.execute("DELETE FROM sessions WHERE token_hash = ?", (shash,)))
    response.delete_cookie(SESSION_COOKIE_NAME, path="/")
    response.headers["Clear-Site-Data"] = '"cookies", "storage", "cache"'
    return {"ok": True}


@router.post("/change-password")
def change_password(
    body: ChangePasswordPayload,
    request: Request,
    response: Response,
    _: AuthPrincipal = Depends(require_admin_session),
    container: AppContainer = Depends(get_container),
) -> dict[str, Any]:
    settings = container.settings_manager.get()
    if not verify_password(settings.auth.admin_password_hash, body.current_password):
        raise HTTPException(status_code=status.HTTP_401_UNAUTHORIZED, detail="当前口令错误")
    settings.auth.admin_password_hash = hash_password(body.new_password)
    container.settings_manager.update(settings)
    # Invalidate all existing sessions and issue a fresh one
    container.archive_db.write(lambda conn: conn.execute("DELETE FROM sessions"))
    _issue_session_cookie(request, response, container)
    container.worker_manager.add_alert("info", "auth", "管理员口令已修改，旧会话全部吊销")
    return {"ok": True}


@router.get("/tokens")
def list_tokens(
    _: AuthPrincipal = Depends(require_admin_session),
    container: AppContainer = Depends(get_container),
) -> dict[str, Any]:
    rows = container.archive_db.read(
        lambda conn: [
            dict(r)
            for r in conn.execute(
                "SELECT id, name, token_prefix, created_at, last_used_at, revoked_at FROM api_tokens ORDER BY id DESC"
            ).fetchall()
        ]
    )
    return {"tokens": rows}


@router.post("/tokens")
def create_token(
    body: CreateTokenPayload,
    _: AuthPrincipal = Depends(require_admin_session),
    container: AppContainer = Depends(get_container),
) -> dict[str, Any]:
    plaintext = generate_bearer_token()
    thash = hash_token(plaintext)
    prefix = plaintext[:14] + "…"
    now = int(time.time() * 1000)

    def _insert(conn):
        cur = conn.execute(
            "INSERT INTO api_tokens (name, token_prefix, token_hash, created_at) VALUES (?, ?, ?, ?)",
            (body.name.strip(), prefix, thash, now),
        )
        return int(cur.lastrowid)

    token_id = container.archive_db.write(_insert)
    container.worker_manager.add_alert("info", "auth", f"创建了新的手机同步令牌: {body.name.strip()}")
    return {
        "id": token_id,
        "name": body.name.strip(),
        "token_prefix": prefix,
        "token": plaintext,  # Shown strictly once!
        "created_at": now,
    }


@router.delete("/tokens/{token_id}")
def revoke_token(
    token_id: int,
    _: AuthPrincipal = Depends(require_admin_session),
    container: AppContainer = Depends(get_container),
) -> dict[str, Any]:
    now = int(time.time() * 1000)

    def _revoke(conn):
        cur = conn.execute(
            "UPDATE api_tokens SET revoked_at = ? WHERE id = ? AND revoked_at = 0",
            (now, int(token_id)),
        )
        return cur.rowcount

    affected = container.archive_db.write(_revoke)
    if affected == 0:
        raise HTTPException(status_code=status.HTTP_404_NOT_FOUND, detail="令牌不存在或已吊销")
    container.worker_manager.add_alert("warn", "auth", f"已吊销同步令牌 #{token_id}")
    return {"ok": True, "revoked_id": token_id}
