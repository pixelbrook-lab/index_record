from __future__ import annotations

import asyncio
import base64
import ctypes
import gc
import io
import logging
import os
import threading
import time
from typing import Any
from urllib.parse import urlsplit

import httpx
import numpy as np
from PIL import Image

from app.config import EmbeddingSettings, VisionSettings
from app.security import validate_model_endpoint_url

logger = logging.getLogger("index_record_nas.embedder")

SIGLIP2_INT8_MODEL = "google/siglip2-base-patch16-224-int8"

# Paired dual-encoder local ONNX models (image_model_id, text_model_id)
LOCAL_VISION_MODEL_PAIRS: dict[str, tuple[str, str]] = {
    SIGLIP2_INT8_MODEL: (SIGLIP2_INT8_MODEL, SIGLIP2_INT8_MODEL),
    "google/siglip2-base-patch16-224": ("google/siglip2-base-patch16-224", "google/siglip2-base-patch16-224"),
    "Qdrant/clip-ViT-B-32": ("Qdrant/clip-ViT-B-32-vision", "Qdrant/clip-ViT-B-32-text"),
    "Qdrant/clip-ViT-B-32-vision": ("Qdrant/clip-ViT-B-32-vision", "Qdrant/clip-ViT-B-32-text"),
    "jinaai/jina-clip-v1": ("jinaai/jina-clip-v1", "jinaai/jina-clip-v1"),
}

_CUSTOM_VISION_REGISTERED = False
_CUSTOM_VISION_LOCK = threading.Lock()


def trim_process_memory() -> None:
    """Reclaim Python objects and ask Linux glibc to return freed arena pages to the OS."""
    gc.collect()
    try:
        libc = ctypes.CDLL("libc.so.6")
        libc.malloc_trim(0)
    except Exception:
        pass


def _ensure_custom_siglip2_int8_registered() -> None:
    """Idempotently register official onnx-community INT8 SigLIP2 towers (90MB + 270MB vs 1.5GB FP32)."""
    global _CUSTOM_VISION_REGISTERED
    if _CUSTOM_VISION_REGISTERED:
        return
    with _CUSTOM_VISION_LOCK:
        if _CUSTOM_VISION_REGISTERED:
            return
        try:
            from fastembed.common.model_description import (
                CoreMLModel,
                DenseModelDescription,
                ModelSource,
            )
            from fastembed.image import siglip_embedding as img_siglip
            from fastembed.text import siglip_embedding as txt_siglip

            if not any(m.model == SIGLIP2_INT8_MODEL for m in img_siglip.supported_siglip_models):
                img_siglip.supported_siglip_models.append(
                    DenseModelDescription(
                        model=SIGLIP2_INT8_MODEL,
                        dim=768,
                        description="SigLIP2 INT8 quantized image tower (90MB, multilingual 768d)",
                        license="apache-2.0",
                        size_in_GB=0.09,
                        sources=ModelSource(hf="onnx-community/siglip2-base-patch16-224-ONNX"),
                        model_file="onnx/vision_model_int8.onnx",
                    )
                )
            if not any(m.model == SIGLIP2_INT8_MODEL for m in txt_siglip.supported_siglip_models):
                txt_siglip.supported_siglip_models.append(
                    DenseModelDescription(
                        model=SIGLIP2_INT8_MODEL,
                        dim=768,
                        description="SigLIP2 INT8 quantized multilingual text tower (270MB, 768d)",
                        license="apache-2.0",
                        size_in_GB=0.27,
                        sources=ModelSource(hf="onnx-community/siglip2-base-patch16-224-ONNX"),
                        model_file="onnx/text_model_int8.onnx",
                        coreml=CoreMLModel(),
                    )
                )
            _CUSTOM_VISION_REGISTERED = True
        except Exception as exc:
            logger.warning("Failed to register custom SigLIP2 INT8 model: %s", exc)


def _sniff_image_mime(raw: bytes) -> str:
    if raw.startswith(b"\x89PNG\r\n\x1a\n"):
        return "image/png"
    if raw.startswith(b"RIFF") and raw[8:12] == b"WEBP":
        return "image/webp"
    if raw.startswith((b"GIF87a", b"GIF89a")):
        return "image/gif"
    return "image/jpeg"


def _l2_normalize(vectors: list[list[float]]) -> list[list[float]]:
    out: list[list[float]] = []
    for vec in vectors:
        arr = np.asarray(vec, dtype=np.float32)
        norm = float(np.linalg.norm(arr))
        if norm > 1e-12:
            arr = arr / norm
        out.append(arr.tolist())
    return out


class EmbeddingClient:
    """Unified async client supporting Ollama, OpenAI-compatible HTTP APIs, and optional local ONNX (FastEmbed)."""

    def __init__(self) -> None:
        self._model_lock = threading.RLock()
        self._vision_infer_lock = threading.Lock()
        self._onnx_models: dict[str, Any] = {}
        self._onnx_vision_img_models: dict[str, Any] = {}
        self._onnx_vision_txt_models: dict[str, Any] = {}
        self._model_last_used: dict[str, float] = {}
        self._warm_tasks: dict[str, asyncio.Task] = {}
        self._warm_until: dict[str, tuple[str, float]] = {}

    def schedule_warmup(self, settings, active: dict, sources: list[str]) -> list[str]:
        """One short hint per active tower, never user text or arbitrary model downloads."""
        started = []
        for key, name, cfg in (
            ("text", "TEXT_SEMANTIC", settings.embedding),
            ("vision", "IMAGE_VISUAL", settings.vision),
        ):
            meta = active.get(key, {})
            if name not in sources or not meta.get("count") or not cfg.model.strip():
                continue
            if cfg.provider == "ollama":
                try:
                    endpoint = urlsplit(cfg.base_url)
                    if endpoint.hostname not in (
                        "localhost", "127.0.0.1", "::1", "index-record-ollama", "host.docker.internal"
                    ) or endpoint.username or endpoint.password:
                        continue
                except ValueError:
                    continue
            elif cfg.provider != "local_onnx":
                continue
            fp = cfg.fingerprint(effective_dim=meta["dimensions"])
            if fp != meta.get("fingerprint"):
                continue
            prev, deadline = self._warm_until.get(key, ("", 0.0))
            task = self._warm_tasks.get(key)
            if (task and not task.done()) or (prev == fp and time.monotonic() < deadline):
                continue
            self._warm_until[key] = (fp, time.monotonic() + 60)
            self._warm_tasks[key] = asyncio.create_task(self._warm_query(key, cfg))
            started.append(name)
        return started

    async def _warm_query(self, key, cfg):
        try:
            if cfg.provider == "local_onnx":
                # FastEmbed supports an offline-only session. Loading the requested query
                # tower is sufficient; do not run a dummy inference or fetch a new model.
                if key == "text":
                    await asyncio.to_thread(self._get_local_onnx_model, cfg.model, offline=True)
                else:
                    await asyncio.to_thread(self._warm_vision, cfg.model)
            else:
                # Only the configured local Ollama companion receives a constant probe.
                method = self.embed_query if key == "text" else self.embed_visual_query
                await method("检索", cfg)
        except Exception:
            logger.info("Skipped optional %s model warm-up", key)

    def _warm_vision(self, model_name):
        # Do not evict an image tower currently doing image indexing or reverse search.
        if not self._vision_infer_lock.acquire(blocking=False):
            return
        try:
            if not self._onnx_vision_img_models:
                self._get_local_vision_text_model(model_name, offline=True)
        finally:
            self._vision_infer_lock.release()

    def _prepare_onnx_cache_dir(self) -> str:
        cache_dir = os.environ.get("FASTEMBED_CACHE_PATH") or os.path.join(
            os.environ.get("INDEX_RECORD_DATA_DIR", "/data"), "models"
        )
        os.makedirs(cache_dir, exist_ok=True)
        # Empty HF_ENDPOINT="" from docker-compose defaults breaks huggingface_hub URL construction
        if "HF_ENDPOINT" in os.environ and not os.environ["HF_ENDPOINT"].strip():
            os.environ.pop("HF_ENDPOINT", None)
        try:
            import huggingface_hub.constants as hf_const

            if not (getattr(hf_const, "ENDPOINT", "") or "").strip():
                hf_const.ENDPOINT = "https://huggingface.co"
        except Exception:
            pass
        return cache_dir

    def _onnx_threads(self) -> int:
        try:
            return max(1, min(4, int(os.environ.get("OCR_INTRA_THREADS", "2"))))
        except ValueError:
            return 2

    def _get_local_onnx_model(self, model_name: str, *, offline: bool = False):
        key = model_name or "BAAI/bge-small-zh-v1.5"
        with self._model_lock:
            self._model_last_used[f"txt:{key}"] = time.monotonic()
            if key in self._onnx_models:
                return self._onnx_models[key]
            cache_dir = self._prepare_onnx_cache_dir()
            try:
                from fastembed import TextEmbedding
            except ImportError as exc:
                raise RuntimeError(
                    "容器未安装内置 ONNX 引擎 (fastembed)，请在设置中切换 Ollama/OpenAI 兼容接口或使用含 ONNX 扩展的镜像构建"
                ) from exc
            model = TextEmbedding(
                model_name=key,
                cache_dir=cache_dir,
                threads=self._onnx_threads(),
                extra_session_options={"enable_cpu_mem_arena": False},
                **({"local_files_only": True} if offline else {}),
            )
            self._onnx_models[key] = model
            return model

    def _resolve_local_vision_pair(self, model_name: str) -> tuple[str, str]:
        cleaned = (model_name or "").strip() or SIGLIP2_INT8_MODEL
        return LOCAL_VISION_MODEL_PAIRS.get(cleaned, (cleaned, cleaned))

    def _get_local_vision_image_model(self, model_name: str):
        img_id, _ = self._resolve_local_vision_pair(model_name)
        with self._model_lock:
            now = time.monotonic()
            self._model_last_used[f"vimg:{img_id}"] = now
            if img_id in self._onnx_vision_img_models:
                return self._onnx_vision_img_models[img_id]
            # Both directions run under _vision_infer_lock. Do not keep two towers
            # resident when a query and a background image job follow one another.
            if self._onnx_vision_txt_models:
                self._onnx_vision_txt_models.clear()
                for k in [k for k in self._model_last_used if k.startswith("vtxt:")]:
                    self._model_last_used.pop(k, None)
                trim_process_memory()
            cache_dir = self._prepare_onnx_cache_dir()
            _ensure_custom_siglip2_int8_registered()
            try:
                from fastembed import ImageEmbedding
            except ImportError as exc:
                raise RuntimeError("容器未安装内置 ONNX 视觉引擎 (fastembed ImageEmbedding)") from exc
            model = ImageEmbedding(
                model_name=img_id,
                cache_dir=cache_dir,
                threads=self._onnx_threads(),
                extra_session_options={"enable_cpu_mem_arena": False},
            )
            self._onnx_vision_img_models[img_id] = model
            return model

    def _get_local_vision_text_model(self, model_name: str, *, offline: bool = False):
        _, txt_id = self._resolve_local_vision_pair(model_name)
        with self._model_lock:
            now = time.monotonic()
            self._model_last_used[f"vtxt:{txt_id}"] = now
            if txt_id in self._onnx_vision_txt_models:
                return self._onnx_vision_txt_models[txt_id]
            # Prioritize foreground visual search: release cached image tower first so both towers never stack RAM
            if self._onnx_vision_img_models:
                self._onnx_vision_img_models.clear()
                for k in [k for k in self._model_last_used if k.startswith("vimg:")]:
                    self._model_last_used.pop(k, None)
                trim_process_memory()
            cache_dir = self._prepare_onnx_cache_dir()
            _ensure_custom_siglip2_int8_registered()
            try:
                from fastembed import TextEmbedding
            except ImportError as exc:
                raise RuntimeError("容器未安装内置 ONNX 视觉文本塔 (fastembed TextEmbedding)") from exc
            model = TextEmbedding(
                model_name=txt_id,
                cache_dir=cache_dir,
                threads=self._onnx_threads(),
                extra_session_options={"enable_cpu_mem_arena": False},
                **({"local_files_only": True} if offline else {}),
            )
            self._onnx_vision_txt_models[txt_id] = model
            return model

    def evict_idle_models(self, idle_seconds: float = 180.0) -> int:
        """Unload idle local ONNX vision/text sessions and return freed heap pages to the OS."""
        now = time.monotonic()
        evicted = 0
        vision_locked = self._vision_infer_lock.acquire(blocking=False)
        try:
            with self._model_lock:
                stores: list[tuple[dict[str, Any], str]] = [(self._onnx_models, "txt:")]
                if vision_locked:
                    stores.extend(
                        [
                            (self._onnx_vision_img_models, "vimg:"),
                            (self._onnx_vision_txt_models, "vtxt:"),
                        ]
                    )
                for store, prefix in stores:
                    for key in list(store.keys()):
                        last = self._model_last_used.get(f"{prefix}{key}", 0.0)
                        if last > 0.0 and (now - last) >= idle_seconds:
                            store.pop(key, None)
                            self._model_last_used.pop(f"{prefix}{key}", None)
                            evicted += 1
        finally:
            if vision_locked:
                self._vision_infer_lock.release()
        if evicted > 0:
            trim_process_memory()
            logger.info("Evicted %d idle ONNX model session(s) and trimmed heap", evicted)
        return evicted

    async def embed_texts(self, texts: list[str], cfg: EmbeddingSettings) -> list[list[float]]:
        if not texts or cfg.provider == "disabled":
            return []

        if cfg.provider == "local_onnx":
            def _run_local() -> list[list[float]]:
                model = self._get_local_onnx_model(cfg.model)
                return [v.tolist() for v in model.embed(texts)]

            vecs = await asyncio.to_thread(_run_local)
            return _l2_normalize(vecs)

        base_url = validate_model_endpoint_url(cfg.base_url)
        headers: dict[str, str] = {"Content-Type": "application/json"}
        if cfg.api_key:
            headers["Authorization"] = f"Bearer {cfg.api_key}"

        async with httpx.AsyncClient(timeout=httpx.Timeout(cfg.timeout_seconds)) as client:
            if cfg.provider == "ollama":
                # Ollama >= 0.1.44 supports /api/embed with batch input; fallback to /api/embeddings
                resp = await client.post(
                    f"{base_url}/api/embed",
                    headers=headers,
                    json={"model": cfg.model, "input": texts},
                )
                if resp.status_code == 404:
                    results: list[list[float]] = []
                    for text in texts:
                        r2 = await client.post(
                            f"{base_url}/api/embeddings",
                            headers=headers,
                            json={"model": cfg.model, "prompt": text},
                        )
                        r2.raise_for_status()
                        data2 = r2.json()
                        emb = data2.get("embedding")
                        if not isinstance(emb, list) or not emb:
                            raise RuntimeError("Ollama /api/embeddings 返回空向量")
                        results.append([float(x) for x in emb])
                    return _l2_normalize(results)
                resp.raise_for_status()
                data = resp.json()
                embs = data.get("embeddings")
                if not isinstance(embs, list) or len(embs) != len(texts):
                    raise RuntimeError("Ollama /api/embed 返回向量数量不匹配")
                return _l2_normalize([[float(x) for x in vec] for vec in embs])

            if cfg.provider == "openai_compatible":
                endpoint = base_url if base_url.endswith("/embeddings") else f"{base_url}/v1/embeddings"
                if "/v1/v1/" in endpoint:
                    endpoint = endpoint.replace("/v1/v1/", "/v1/")
                payload: dict[str, Any] = {"model": cfg.model, "input": texts}
                if cfg.dimensions > 0:
                    payload["dimensions"] = cfg.dimensions
                resp = await client.post(endpoint, headers=headers, json=payload)
                resp.raise_for_status()
                data = resp.json()
                items = data.get("data")
                if not isinstance(items, list) or len(items) != len(texts):
                    raise RuntimeError("OpenAI 兼容接口返回向量数量不匹配")
                items_sorted = sorted(items, key=lambda x: int(x.get("index", 0)))
                return _l2_normalize([[float(x) for x in item["embedding"]] for item in items_sorted])

        raise RuntimeError(f"不支持的向量模型类型: {cfg.provider}")

    async def embed_query(self, query: str, cfg: EmbeddingSettings) -> list[float] | None:
        vecs = await self.embed_texts([query], cfg)
        return vecs[0] if vecs else None

    async def embed_image(self, image_bytes: bytes, cfg: VisionSettings) -> list[float] | None:
        if not image_bytes or cfg.provider == "disabled" or not cfg.model.strip():
            return None
        if cfg.provider == "local_onnx":
            def _run_local_img() -> list[float] | None:
                with self._vision_infer_lock:
                    model = self._get_local_vision_image_model(cfg.model)
                    with Image.open(io.BytesIO(image_bytes)) as img:
                        rgb = img.convert("RGB")
                        vecs = [v.tolist() for v in model.embed([rgb])]
                if not vecs:
                    return None
                return _l2_normalize(vecs)[0]

            return await asyncio.to_thread(_run_local_img)

        b64 = base64.b64encode(image_bytes).decode("ascii")
        base_url = validate_model_endpoint_url(cfg.base_url)
        headers: dict[str, str] = {"Content-Type": "application/json"}
        if cfg.api_key:
            headers["Authorization"] = f"Bearer {cfg.api_key}"

        async with httpx.AsyncClient(timeout=httpx.Timeout(cfg.timeout_seconds)) as client:
            if cfg.provider == "ollama":
                resp = await client.post(
                    f"{base_url}/api/embed",
                    headers=headers,
                    json={"model": cfg.model, "input": "", "images": [b64]},
                )
                resp.raise_for_status()
                data = resp.json()
                embs = data.get("embeddings")
                if isinstance(embs, list) and embs:
                    return _l2_normalize([[float(x) for x in embs[0]]])[0]
                return None

            if cfg.provider == "openai_compatible":
                endpoint = base_url if base_url.endswith("/embeddings") else f"{base_url}/v1/embeddings"
                if "/v1/v1/" in endpoint:
                    endpoint = endpoint.replace("/v1/v1/", "/v1/")
                mime = _sniff_image_mime(image_bytes)
                data_uri = f"data:{mime};base64,{b64}"
                resp = await client.post(
                    endpoint,
                    headers=headers,
                    json={"model": cfg.model, "input": [{"type": "image_url", "image_url": {"url": data_uri}}]},
                )
                resp.raise_for_status()
                data = resp.json()
                items = data.get("data")
                if isinstance(items, list) and items:
                    return _l2_normalize([[float(x) for x in items[0]["embedding"]]])[0]
                return None
        return None

    async def embed_visual_query(self, query: str, cfg: VisionSettings) -> list[float] | None:
        if not query.strip() or cfg.provider == "disabled" or not cfg.model.strip():
            return None
        if cfg.provider == "local_onnx":
            def _run_local_vtxt() -> list[float] | None:
                with self._vision_infer_lock:
                    model = self._get_local_vision_text_model(cfg.model)
                    vecs = [v.tolist() for v in model.embed([query.strip()])]
                if not vecs:
                    return None
                return _l2_normalize(vecs)[0]

            return await asyncio.to_thread(_run_local_vtxt)

        fake_emb_cfg = EmbeddingSettings(
            provider=cfg.provider,
            base_url=cfg.base_url,
            api_key=cfg.api_key,
            model=cfg.model,
            dimensions=cfg.dimensions,
            timeout_seconds=cfg.timeout_seconds,
        )
        return await self.embed_query(query, fake_emb_cfg)

    async def test_vision(self, cfg: VisionSettings) -> dict[str, Any]:
        started = time.perf_counter()
        if cfg.provider == "disabled":
            return {
                "ok": True,
                "provider": "disabled",
                "model": "",
                "dimensions": 0,
                "latency_ms": 0,
                "message": "多模态视觉模型已禁用",
            }
        try:
            vec = await self.embed_visual_query("a cute cat wearing a hat 一只戴帽子的小猫", cfg)
            elapsed_ms = int((time.perf_counter() - started) * 1000)
            if not vec:
                raise RuntimeError("视觉模型返回了空向量")
            dim = len(vec)
            return {
                "ok": True,
                "provider": cfg.provider,
                "model": cfg.model,
                "dimensions": dim,
                "latency_ms": elapsed_ms,
                "fingerprint": cfg.fingerprint(effective_dim=dim),
                "message": f"视觉双塔连通正常 · 实测维度 {dim} · 耗时 {elapsed_ms} ms",
            }
        except Exception as exc:
            elapsed_ms = int((time.perf_counter() - started) * 1000)
            return {
                "ok": False,
                "provider": cfg.provider,
                "model": cfg.model,
                "dimensions": 0,
                "latency_ms": elapsed_ms,
                "error": str(exc),
                "message": f"视觉测试失败：{exc}",
            }

    async def test_embedding(self, cfg: EmbeddingSettings) -> dict[str, Any]:
        started = time.perf_counter()
        if cfg.provider == "disabled":
            return {
                "ok": True,
                "provider": "disabled",
                "model": "",
                "dimensions": 0,
                "latency_ms": 0,
                "message": "向量模型已禁用（仅使用 FTS5 精确与 OCR 检索）",
            }
        try:
            vecs = await self.embed_texts(["小茵记录连通性探测 Index Record probe"], cfg)
            elapsed_ms = int((time.perf_counter() - started) * 1000)
            if not vecs or not vecs[0]:
                raise RuntimeError("返回了空向量")
            dim = len(vecs[0])
            return {
                "ok": True,
                "provider": cfg.provider,
                "model": cfg.model,
                "dimensions": dim,
                "latency_ms": elapsed_ms,
                "fingerprint": cfg.fingerprint(effective_dim=dim),
                "message": f"连接正常 · 实测维度 {dim} · 耗时 {elapsed_ms} ms",
            }
        except Exception as exc:
            elapsed_ms = int((time.perf_counter() - started) * 1000)
            return {
                "ok": False,
                "provider": cfg.provider,
                "model": cfg.model,
                "dimensions": 0,
                "latency_ms": elapsed_ms,
                "error": str(exc),
                "message": f"测试失败：{exc}",
            }
