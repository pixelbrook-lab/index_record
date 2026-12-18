from __future__ import annotations

import hashlib
from pathlib import Path

import pytest

from app.config import DataPaths, EmbeddingSettings, VisionSettings
from app.db.archive_db import ArchiveDB
from app.db.fts_db import SearchFtsDB
from app.search.embedder import EmbeddingClient


class DeterministicFakeEmbedder(EmbeddingClient):
    """Deterministic local embedder for testing arbitrary dimensions & shadow index swaps without network."""

    def __init__(self, dim: int = 16):
        super().__init__()
        self.dim = dim
        self.calls = 0

    def _vec(self, text: str, dim: int) -> list[float]:
        # Produce deterministic semantic-like vector based on character n-grams so shared words get high cosine sim
        vec = [0.0] * dim
        cleaned = (text or "").lower().strip()
        if not cleaned:
            vec[0] = 1.0
            return vec
        tokens = set()
        for i in range(len(cleaned)):
            tokens.add(cleaned[i : i + 2])
        for tok in tokens:
            h = int(hashlib.md5(tok.encode("utf-8")).hexdigest()[:8], 16)
            idx = h % dim
            sign = 1.0 if ((h >> 8) & 1) == 0 else -1.0
            vec[idx] += sign
        norm = sum(v * v for v in vec) ** 0.5
        if norm > 1e-12:
            vec = [v / norm for v in vec]
        else:
            vec[0] = 1.0
        return vec

    async def embed_texts(self, texts: list[str], cfg: EmbeddingSettings) -> list[list[float]]:
        if cfg.provider == "disabled":
            return []
        self.calls += len(texts)
        eff_dim = cfg.dimensions if cfg.dimensions > 0 else self.dim
        return [self._vec(t, eff_dim) for t in texts]

    async def embed_image(self, image_bytes: bytes, cfg: VisionSettings) -> list[float] | None:
        if cfg.provider == "disabled":
            return None
        eff_dim = cfg.dimensions if cfg.dimensions > 0 else self.dim
        return self._vec("image_cat_sunset", eff_dim)

    async def embed_visual_query(self, query: str, cfg: VisionSettings) -> list[float] | None:
        if cfg.provider == "disabled":
            return None
        eff_dim = cfg.dimensions if cfg.dimensions > 0 else self.dim
        return self._vec(query, eff_dim)


@pytest.fixture
def tmp_paths(tmp_path: Path) -> DataPaths:
    paths = DataPaths(tmp_path / "nas_data")
    paths.ensure_dirs()
    return paths


@pytest.fixture
def archive_and_fts(tmp_paths: DataPaths):
    db = ArchiveDB(tmp_paths.archive_db)
    fts = SearchFtsDB(tmp_paths.fts_db)
    yield db, fts
    fts.close()
    db.close()
