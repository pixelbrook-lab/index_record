from __future__ import annotations

import json
import logging
import os
import threading
import time
from dataclasses import dataclass
from pathlib import Path
from typing import Any

import numpy as np

from app.config import atomic_write_text

logger = logging.getLogger("index_record_nas.vector_store")

try:
    from usearch.index import Index as UsearchIndex

    HAS_USEARCH = True
except Exception:
    UsearchIndex = None
    HAS_USEARCH = False


@dataclass(frozen=True)
class VectorHit:
    key: int
    similarity: float


class _VectorSpace:
    """Single fingerprint-bound vector index backed by USearch (preferred) with safe NumPy fallback."""

    def __init__(self, path: Path, fingerprint: str, dimensions: int):
        self.path = path
        self.fingerprint = fingerprint
        self.dimensions = int(dimensions)
        self._lock = threading.RLock()
        self._keys: list[int] = []
        self._key_to_row: dict[int, int] = {}
        self._matrix: np.ndarray | None = None
        self._usearch: Any = None
        self._dirty: bool = False
        self._dirty_ops: int = 0
        self._last_saved_at: float = time.monotonic()

        if HAS_USEARCH and self.dimensions > 0:
            self._usearch = UsearchIndex(ndim=self.dimensions, metric="cos", dtype="f32")
            if self.path.is_file():
                try:
                    self._usearch.load(str(self.path))
                except Exception as exc:
                    logger.warning("Failed to load USearch index %s, starting fresh: %s", self.path, exc)
                    self._usearch = UsearchIndex(ndim=self.dimensions, metric="cos", dtype="f32")
        else:
            self._load_npz()

    def _npz_path(self) -> Path:
        return self.path.with_suffix(".npz")

    def _load_npz(self) -> None:
        npz_path = self._npz_path()
        if not npz_path.is_file():
            return
        try:
            data = np.load(str(npz_path))
            keys = [int(k) for k in data["keys"].tolist()]
            matrix = np.asarray(data["vectors"], dtype=np.float32)
            if matrix.ndim == 2 and matrix.shape[0] == len(keys) and matrix.shape[1] == self.dimensions:
                self._keys = keys
                self._key_to_row = {k: idx for idx, k in enumerate(keys)}
                self._matrix = matrix
        except Exception as exc:
            logger.warning("Failed to load NPZ fallback vector index %s: %s", npz_path, exc)

    def size(self) -> int:
        with self._lock:
            if self._usearch is not None:
                return int(len(self._usearch))
            return len(self._keys)

    def add_batch(self, keys: list[int], vectors: list[list[float]]) -> None:
        if not keys or not vectors:
            return
        if len(keys) != len(vectors):
            raise ValueError("keys 与 vectors 数量不一致")
        mat = np.asarray(vectors, dtype=np.float32)
        if mat.ndim != 2 or mat.shape[1] != self.dimensions:
            raise ValueError(f"向量维度不匹配：期望 {self.dimensions}，实际 {mat.shape[-1] if mat.ndim else 0}")

        # Ensure unit length for cosine similarity
        norms = np.linalg.norm(mat, axis=1, keepdims=True)
        norms = np.where(norms > 1e-12, norms, 1.0)
        mat = mat / norms

        with self._lock:
            if self._usearch is not None:
                for idx, k in enumerate(keys):
                    ik = int(k)
                    if ik in self._usearch:
                        try:
                            self._usearch.remove(ik)
                        except Exception:
                            pass
                    self._usearch.add(ik, mat[idx])
            else:
                for idx, k in enumerate(keys):
                    ik = int(k)
                    vec = mat[idx : idx + 1]
                    if ik in self._key_to_row and self._matrix is not None:
                        self._matrix[self._key_to_row[ik]] = vec[0]
                    else:
                        row_idx = len(self._keys)
                        self._keys.append(ik)
                        self._key_to_row[ik] = row_idx
                        if self._matrix is None:
                            self._matrix = vec.copy()
                        else:
                            self._matrix = np.vstack([self._matrix, vec])
            self._dirty = True
            self._dirty_ops += len(keys)

    def remove_keys(self, keys: list[int]) -> None:
        if not keys:
            return
        with self._lock:
            if self._usearch is not None:
                for k in keys:
                    ik = int(k)
                    if ik in self._usearch:
                        try:
                            self._usearch.remove(ik)
                        except Exception:
                            pass
            elif self._matrix is not None:
                drop = {int(k) for k in keys}
                keep_rows = [i for i, k in enumerate(self._keys) if k not in drop]
                self._keys = [self._keys[i] for i in keep_rows]
                self._key_to_row = {k: idx for idx, k in enumerate(self._keys)}
                self._matrix = self._matrix[keep_rows] if keep_rows else None
            self._dirty = True
            self._dirty_ops += len(keys)

    def save_if_due(self, min_ops: int = 256, max_age_seconds: float = 30.0) -> bool:
        with self._lock:
            if not self._dirty:
                return False
            elapsed = time.monotonic() - self._last_saved_at
            if self._dirty_ops < min_ops and elapsed < max_age_seconds:
                return False
        self.save()
        return True

    def flush(self) -> bool:
        with self._lock:
            if not self._dirty:
                return False
        self.save()
        return True

    def save(self) -> None:
        """Atomic persistence: .tmp -> fsync -> os.replace."""
        with self._lock:
            self.path.parent.mkdir(parents=True, exist_ok=True)
            if self._usearch is not None:
                tmp = self.path.with_name(f"{self.path.name}.tmp.{os.getpid()}")
                self._usearch.save(str(tmp))
                try:
                    fd = os.open(str(tmp), os.O_RDONLY)
                    try:
                        os.fsync(fd)
                    finally:
                        os.close(fd)
                except OSError:
                    pass
                os.replace(tmp, self.path)
            else:
                npz_target = self._npz_path()
                tmp = npz_target.with_name(f"{npz_target.name}.tmp.{os.getpid()}.npz")
                keys_arr = np.asarray(self._keys, dtype=np.int64)
                vec_arr = (
                    self._matrix
                    if self._matrix is not None
                    else np.zeros((0, self.dimensions), dtype=np.float32)
                )
                with open(tmp, "wb") as fh:
                    np.savez(fh, keys=keys_arr, vectors=vec_arr)
                    fh.flush()
                    os.fsync(fh.fileno())
                os.replace(tmp, npz_target)
            self._dirty = False
            self._dirty_ops = 0
            self._last_saved_at = time.monotonic()

    def search(self, query_vec: list[float], top_k: int = 40, min_similarity: float = 0.0) -> list[VectorHit]:
        q = np.asarray(query_vec, dtype=np.float32)
        if q.ndim != 1 or q.shape[0] != self.dimensions:
            return []
        norm = float(np.linalg.norm(q))
        if norm <= 1e-12:
            return []
        q = q / norm

        with self._lock:
            if self._usearch is not None:
                n = len(self._usearch)
                if n == 0:
                    return []
                k = min(max(1, top_k), n)
                matches = self._usearch.search(q, k)
                hits: list[VectorHit] = []
                for m in matches:
                    sim = float(1.0 - float(m.distance))
                    if sim >= min_similarity:
                        hits.append(VectorHit(key=int(m.key), similarity=sim))
                hits.sort(key=lambda h: h.similarity, reverse=True)
                return hits

            if self._matrix is None or len(self._keys) == 0:
                return []
            sims = self._matrix @ q
            k = min(max(1, top_k), len(self._keys))
            top_indices = np.argpartition(-sims, k - 1)[:k]
            top_indices = top_indices[np.argsort(-sims[top_indices])]
            hits = []
            for idx in top_indices:
                sim = float(sims[idx])
                if sim >= min_similarity:
                    hits.append(VectorHit(key=int(self._keys[idx]), similarity=sim))
            return hits

    def search_subset(
        self,
        query_vec: list[float],
        candidate_keys: list[int],
        *,
        top_k: int = 40,
        min_similarity: float = 0.0,
    ) -> list[VectorHit]:
        """Exact cosine scoring over an explicit candidate key subset (100% recall for filtered minority platforms)."""
        if not candidate_keys:
            return []
        q = np.asarray(query_vec, dtype=np.float32)
        if q.ndim != 1 or q.shape[0] != self.dimensions:
            return []
        norm = float(np.linalg.norm(q))
        if norm <= 1e-12:
            return []
        q = q / norm

        unique_keys = list(dict.fromkeys(int(k) for k in candidate_keys))
        with self._lock:
            if self._usearch is not None:
                if len(self._usearch) == 0:
                    return []
                keys_arr = np.asarray(unique_keys, dtype=np.uint64)
                raw_vecs = self._usearch.get(keys_arr)
                found_keys: list[int] = []
                found_vecs: list[np.ndarray] = []
                if isinstance(raw_vecs, np.ndarray) and raw_vecs.ndim == 2:
                    for k, v in zip(unique_keys, raw_vecs):
                        found_keys.append(k)
                        found_vecs.append(v)
                elif isinstance(raw_vecs, np.ndarray) and raw_vecs.ndim == 1 and len(unique_keys) == 1:
                    found_keys.append(unique_keys[0])
                    found_vecs.append(raw_vecs)
                elif raw_vecs is not None:
                    for k, v in zip(unique_keys, raw_vecs):
                        if v is not None:
                            found_keys.append(k)
                            found_vecs.append(np.asarray(v, dtype=np.float32))
                if not found_vecs:
                    return []
                mat = np.asarray(found_vecs, dtype=np.float32)
            else:
                if self._matrix is None or len(self._keys) == 0:
                    return []
                row_indices: list[int] = []
                found_keys = []
                for k in unique_keys:
                    ridx = self._key_to_row.get(k)
                    if ridx is not None:
                        found_keys.append(k)
                        row_indices.append(ridx)
                if not row_indices:
                    return []
                mat = self._matrix[row_indices]

        norms = np.linalg.norm(mat, axis=1)
        valid_mask = norms > 1e-12
        if not np.any(valid_mask):
            return []
        sims = (mat @ q) / np.where(valid_mask, norms, 1.0)
        hits: list[VectorHit] = []
        for idx, sim_val in enumerate(sims.tolist()):
            if valid_mask[idx] and sim_val >= min_similarity:
                hits.append(VectorHit(key=found_keys[idx], similarity=float(sim_val)))
        hits.sort(key=lambda h: h.similarity, reverse=True)
        return hits[: max(1, top_k)]


class VectorStoreManager:
    """
    Fingerprint-isolated vector manager with Shadow Index swap:
    - Active text/vision indexes are keyed by immutable sha256(provider|model|dim|chunk_size)
    - When switching models or dimensions, a shadow index builds in the background while the
      old index keeps serving search queries uninterrupted; upon 100% completion, the active
      pointer switches atomically.
    """

    def __init__(self, vectors_dir: Path):
        self.vectors_dir = vectors_dir.resolve()
        self.vectors_dir.mkdir(parents=True, exist_ok=True)
        self.pointer_file = self.vectors_dir / "active_pointers.json"
        self._lock = threading.RLock()
        self._pointers: dict[str, Any] = self._load_pointers()
        self._text_space: _VectorSpace | None = None
        self._vision_space: _VectorSpace | None = None
        self._shadow_progress: dict[str, Any] = {
            "active": False,
            "kind": "",
            "target_fingerprint": "",
            "processed": 0,
            "total": 0,
            "last_error": "",
        }
        self._load_active_spaces()

    def _load_pointers(self) -> dict[str, Any]:
        if self.pointer_file.is_file():
            try:
                return json.loads(self.pointer_file.read_text(encoding="utf-8"))
            except Exception as exc:
                logger.warning("Failed to read active_pointers.json: %s", exc)
        return {
            "text": {"fingerprint": "", "dimensions": 0},
            "vision": {"fingerprint": "", "dimensions": 0},
        }

    def _save_pointers(self) -> None:
        atomic_write_text(self.pointer_file, json.dumps(self._pointers, ensure_ascii=False, indent=2))

    def _space_path(self, kind: str, fingerprint: str) -> Path:
        return self.vectors_dir / f"{kind}_{fingerprint}.usearch"

    def _load_active_spaces(self) -> None:
        text_ptr = self._pointers.get("text") or {}
        if text_ptr.get("fingerprint") and int(text_ptr.get("dimensions") or 0) > 0:
            fp = str(text_ptr["fingerprint"])
            dim = int(text_ptr["dimensions"])
            self._text_space = _VectorSpace(self._space_path("text", fp), fp, dim)

        vis_ptr = self._pointers.get("vision") or {}
        if vis_ptr.get("fingerprint") and int(vis_ptr.get("dimensions") or 0) > 0:
            fp = str(vis_ptr["fingerprint"])
            dim = int(vis_ptr["dimensions"])
            self._vision_space = _VectorSpace(self._space_path("vision", fp), fp, dim)

    def active_info(self) -> dict[str, Any]:
        with self._lock:
            return {
                "engine": "usearch" if HAS_USEARCH else "numpy_fallback",
                "text": {
                    "fingerprint": self._text_space.fingerprint if self._text_space else "",
                    "dimensions": self._text_space.dimensions if self._text_space else 0,
                    "count": self._text_space.size() if self._text_space else 0,
                },
                "vision": {
                    "fingerprint": self._vision_space.fingerprint if self._vision_space else "",
                    "dimensions": self._vision_space.dimensions if self._vision_space else 0,
                    "count": self._vision_space.size() if self._vision_space else 0,
                },
                "shadow_rebuild": dict(self._shadow_progress),
            }

    def ensure_active_space(self, kind: str, fingerprint: str, dimensions: int) -> _VectorSpace:
        with self._lock:
            current = self._text_space if kind == "text" else self._vision_space
            if current is not None and current.fingerprint == fingerprint and current.dimensions == dimensions:
                return current
            space = _VectorSpace(self._space_path(kind, fingerprint), fingerprint, dimensions)
            if kind == "text":
                self._text_space = space
            else:
                self._vision_space = space
            self._pointers[kind] = {"fingerprint": fingerprint, "dimensions": int(dimensions)}
            self._save_pointers()
            return space

    def create_shadow_space(self, kind: str, fingerprint: str, dimensions: int) -> _VectorSpace:
        shadow_path = self.vectors_dir / f"{kind}_{fingerprint}.shadow.usearch"
        for stale in (shadow_path, shadow_path.with_suffix(".npz")):
            if stale.exists():
                try:
                    stale.unlink()
                except OSError:
                    pass
        return _VectorSpace(shadow_path, fingerprint, dimensions)

    def promote_shadow_space(self, kind: str, shadow: _VectorSpace) -> None:
        """Atomically persist shadow index to its canonical fingerprint file and flip the live pointer."""
        shadow.save()
        final_path = self._space_path(kind, shadow.fingerprint)
        with self._lock:
            if shadow._usearch is not None:
                os.replace(shadow.path, final_path)
                shadow.path = final_path
            else:
                os.replace(shadow._npz_path(), final_path.with_suffix(".npz"))
                shadow.path = final_path
            if kind == "text":
                self._text_space = shadow
            else:
                self._vision_space = shadow
            self._pointers[kind] = {"fingerprint": shadow.fingerprint, "dimensions": int(shadow.dimensions)}
            self._save_pointers()

    def set_shadow_progress(
        self,
        *,
        active: bool,
        kind: str = "",
        target_fingerprint: str = "",
        processed: int = 0,
        total: int = 0,
        last_error: str = "",
    ) -> None:
        with self._lock:
            self._shadow_progress = {
                "active": active,
                "kind": kind,
                "target_fingerprint": target_fingerprint,
                "processed": processed,
                "total": total,
                "last_error": last_error,
            }

    def add_text_vectors(
        self,
        fingerprint: str,
        dimensions: int,
        keys: list[int],
        vectors: list[list[float]],
        *,
        flush: bool = True,
    ) -> None:
        space = self.ensure_active_space("text", fingerprint, dimensions)
        space.add_batch(keys, vectors)
        if flush:
            space.save()
        else:
            space.save_if_due()

    def remove_text_keys(self, keys: list[int], *, flush: bool = True) -> None:
        if not keys:
            return
        with self._lock:
            space = self._text_space
        if space is not None:
            space.remove_keys(keys)
            if flush:
                space.save()
            else:
                space.save_if_due()

    def add_vision_vectors(
        self,
        fingerprint: str,
        dimensions: int,
        keys: list[int],
        vectors: list[list[float]],
        *,
        flush: bool = True,
    ) -> None:
        space = self.ensure_active_space("vision", fingerprint, dimensions)
        space.add_batch(keys, vectors)
        if flush:
            space.save()
        else:
            space.save_if_due()

    def flush_all(self) -> None:
        with self._lock:
            spaces = [s for s in (self._text_space, self._vision_space) if s is not None]
        for s in spaces:
            s.flush()

    def search_text(self, query_vec: list[float], top_k: int = 160, min_similarity: float = 0.20) -> list[VectorHit]:
        with self._lock:
            space = self._text_space
        if space is None or space.dimensions != len(query_vec):
            return []
        return space.search(query_vec, top_k=top_k, min_similarity=min_similarity)

    def search_text_subset(
        self,
        query_vec: list[float],
        candidate_keys: list[int],
        *,
        top_k: int = 160,
        min_similarity: float = 0.20,
    ) -> list[VectorHit]:
        with self._lock:
            space = self._text_space
        if space is None or space.dimensions != len(query_vec):
            return []
        return space.search_subset(query_vec, candidate_keys, top_k=top_k, min_similarity=min_similarity)

    def search_vision(self, query_vec: list[float], top_k: int = 60, min_similarity: float = 0.18) -> list[VectorHit]:
        with self._lock:
            space = self._vision_space
        if space is None or space.dimensions != len(query_vec):
            return []
        return space.search(query_vec, top_k=top_k, min_similarity=min_similarity)

    def search_vision_subset(
        self,
        query_vec: list[float],
        candidate_keys: list[int],
        *,
        top_k: int = 60,
        min_similarity: float = 0.18,
    ) -> list[VectorHit]:
        with self._lock:
            space = self._vision_space
        if space is None or space.dimensions != len(query_vec):
            return []
        return space.search_subset(query_vec, candidate_keys, top_k=top_k, min_similarity=min_similarity)
