from __future__ import annotations

import asyncio
from typing import Any, Literal

from fastapi import APIRouter, Depends, HTTPException
from pydantic import BaseModel, ValidationError

from app.api.deps import (
    AppContainer,
    AuthPrincipal,
    get_container,
    require_admin_session,
)
from app.config import EmbeddingSettings, VisionSettings
from app.security import SecurityError, validate_model_endpoint_url, validate_proxy_url

router = APIRouter(prefix="/api/v1/admin", tags=["admin"])


class ModelTestPayload(BaseModel):
    target: Literal["embedding", "vision"] = "embedding"
    provider: Literal["disabled", "ollama", "openai_compatible", "local_onnx"] | None = None
    base_url: str | None = None
    api_key: str | None = None
    model: str | None = None
    dimensions: int | None = None
    timeout_seconds: float | None = None


class RebuildIndexPayload(BaseModel):
    scope: Literal["fts", "vector_shadow", "all"] = "all"


class QueueActionPayload(BaseModel):
    queue: Literal["all", "media", "ocr", "vector"] = "all"


@router.get("/settings")
def get_admin_settings(
    _: AuthPrincipal = Depends(require_admin_session),
    container: AppContainer = Depends(get_container),
) -> dict[str, Any]:
    settings = container.settings_manager.get()
    return {
        "settings": settings.to_public_dict(),
        "vector_index": container.vector_store.active_info(),
        "ocr_engine": container.worker_manager.ocr_worker.status_info(),
    }


@router.put("/settings")
async def update_admin_settings(
    patch: dict[str, Any],
    _: AuthPrincipal = Depends(require_admin_session),
    container: AppContainer = Depends(get_container),
) -> dict[str, Any]:
    prev = container.settings_manager.get()
    # Validate outbound URLs before persisting to prevent malformed schemes or cloud IMDS targets
    try:
        emb_patch = patch.get("embedding")
        if isinstance(emb_patch, dict):
            eff_emb_provider = emb_patch.get("provider", prev.embedding.provider)
            eff_emb_url = emb_patch.get("base_url", prev.embedding.base_url)
            if eff_emb_provider in ("ollama", "openai_compatible") and eff_emb_url:
                validate_model_endpoint_url(str(eff_emb_url))
        vis_patch = patch.get("vision")
        if isinstance(vis_patch, dict):
            eff_vis_provider = vis_patch.get("provider", prev.vision.provider)
            eff_vis_url = vis_patch.get("base_url", prev.vision.base_url)
            if eff_vis_provider in ("ollama", "openai_compatible") and eff_vis_url:
                validate_model_endpoint_url(str(eff_vis_url))
        proxy_patch = patch.get("proxy")
        if isinstance(proxy_patch, dict) and proxy_patch.get("http_proxy"):
            validate_proxy_url(str(proxy_patch["http_proxy"]))
        updated = container.settings_manager.patch(patch)
    except (SecurityError, Exception) as exc:
        raise HTTPException(status_code=422, detail=f"配置参数无效: {exc}")

    embedding_changed = (
        prev.embedding.provider != updated.embedding.provider
        or prev.embedding.model != updated.embedding.model
        or prev.embedding.chunk_size != updated.embedding.chunk_size
        or prev.embedding.dimensions != updated.embedding.dimensions
    )
    vision_changed = (
        prev.vision.provider != updated.vision.provider
        or prev.vision.model != updated.vision.model
    )
    shadow_triggered = False
    if embedding_changed and updated.embedding.provider != "disabled":
        res = container.worker_manager.trigger_shadow_vector_rebuild()
        shadow_triggered = bool(res.get("started"))

    vision_requeued = 0
    if vision_changed and updated.vision.provider != "disabled":
        import time as _time

        now_ms = int(_time.time() * 1000)
        vision_requeued = container.archive_db.write(
            lambda conn: conn.execute(
                """
                UPDATE media_map
                SET vision_status = 'PENDING', updated_at = ?
                WHERE status = 'DONE'
                  AND sha256 != ''
                  AND vision_status != 'SKIPPED'
                """,
                (now_ms,),
            ).rowcount
        )
        container.worker_manager.add_alert(
            "info",
            "vector",
            f"视觉模型已切换至 {updated.vision.model}，已自动重排 {vision_requeued} 张归档图重建视觉向量",
        )

    container.worker_manager.add_alert("info", "config", "管理员已更新系统配置")
    return {
        "ok": True,
        "settings": updated.to_public_dict(),
        "embeddingChanged": embedding_changed,
        "visionChanged": vision_changed,
        "visionRequeued": vision_requeued,
        "shadowRebuildStarted": shadow_triggered,
    }


@router.post("/models/test")
async def test_model_connection(
    body: ModelTestPayload,
    _: AuthPrincipal = Depends(require_admin_session),
    container: AppContainer = Depends(get_container),
) -> dict[str, Any]:
    current = container.settings_manager.get()
    if body.target == "vision":
        base = current.vision.model_dump()
        for field in ("provider", "base_url", "model", "dimensions", "timeout_seconds"):
            val = getattr(body, field)
            if val is not None:
                base[field] = val
        if body.api_key is not None and body.api_key != "":
            base["api_key"] = body.api_key
        try:
            v_cfg = VisionSettings.model_validate(base)
            if v_cfg.provider in ("ollama", "openai_compatible") and v_cfg.base_url:
                validate_model_endpoint_url(v_cfg.base_url)
        except (ValidationError, SecurityError, ValueError) as exc:
            raise HTTPException(status_code=422, detail=f"视觉模型参数无效: {exc}")
        return await container.embedder.test_vision(v_cfg)

    base = current.embedding.model_dump()
    for field in ("provider", "base_url", "model", "dimensions", "timeout_seconds"):
        val = getattr(body, field)
        if val is not None:
            base[field] = val
    if body.api_key is not None and body.api_key != "":
        base["api_key"] = body.api_key
    try:
        e_cfg = EmbeddingSettings.model_validate(base)
        if e_cfg.provider in ("ollama", "openai_compatible") and e_cfg.base_url:
            validate_model_endpoint_url(e_cfg.base_url)
    except (ValidationError, SecurityError, ValueError) as exc:
        raise HTTPException(status_code=422, detail=f"文本向量模型参数无效: {exc}")
    return await container.embedder.test_embedding(e_cfg)


@router.post("/index/rebuild")
async def rebuild_indexes(
    body: RebuildIndexPayload,
    _: AuthPrincipal = Depends(require_admin_session),
    container: AppContainer = Depends(get_container),
) -> dict[str, Any]:
    settings = container.settings_manager.get()
    result: dict[str, Any] = {"ok": True}
    if body.scope in ("fts", "all"):
        fts_res = await asyncio.to_thread(
            container.fts_db.rebuild_from_archive,
            container.archive_db,
            chunk_size=settings.embedding.chunk_size,
            chunk_overlap=settings.embedding.chunk_overlap,
        )
        result["fts"] = fts_res
        container.worker_manager.add_alert(
            "info",
            "fts",
            f"FTS5 派生索引重建完成：{fts_res['records_indexed']} 条记录，{fts_res['ocr_indexed']} 条 OCR",
        )
    if body.scope in ("vector_shadow", "all"):
        result["vector_shadow"] = container.worker_manager.trigger_shadow_vector_rebuild()
    return result


@router.get("/health")
async def admin_health(
    _: AuthPrincipal = Depends(require_admin_session),
    container: AppContainer = Depends(get_container),
) -> dict[str, Any]:
    return await asyncio.to_thread(container.worker_manager.build_health_report)


@router.post("/queues/{action}")
def queue_control(
    action: Literal["pause", "resume", "retry-failed"],
    body: QueueActionPayload,
    _: AuthPrincipal = Depends(require_admin_session),
    container: AppContainer = Depends(get_container),
) -> dict[str, Any]:
    if action == "pause":
        return {"ok": True, "paused": container.worker_manager.pause(body.queue)}
    if action == "resume":
        return {"ok": True, "paused": container.worker_manager.resume(body.queue)}
    counts = container.worker_manager.retry_failed(body.queue)
    return {"ok": True, "retried": counts}


@router.post("/backup/now")
async def backup_now(
    _: AuthPrincipal = Depends(require_admin_session),
    container: AppContainer = Depends(get_container),
) -> dict[str, Any]:
    settings = container.settings_manager.get()
    path = await asyncio.to_thread(
        container.archive_db.backup_online,
        container.paths.backup_dir,
        settings.backup.retain_count,
    )
    container.worker_manager.add_alert("info", "backup", f"手工在线热备完成: {path.name}")
    return {"ok": True, "filename": path.name, "size": path.stat().st_size}
