from __future__ import annotations

import hashlib
import json
import logging
import os
import shutil
import threading
import time
from logging.handlers import RotatingFileHandler
from pathlib import Path
from typing import Literal

from pydantic import BaseModel, Field, field_validator

DEFAULT_PROXY_DOMAINS = [
    "x.com",
    "twitter.com",
    "twimg.com",
    "pbs.twimg.com",
    "reddit.com",
    "redd.it",
    "redditmedia.com",
    "redditstatic.com",
    "threads.net",
    "cdninstagram.com",
    "fbcdn.net",
    "bsky.app",
    "bsky.social",
    "bsky.network",
]


class AuthSettings(BaseModel):
    admin_password_hash: str = ""
    session_ttl_hours: int = Field(default=168, ge=1, le=24 * 90)
    trust_proxy_headers: bool = False
    max_login_failures: int = Field(default=5, ge=3, le=20)
    base_lockout_seconds: int = Field(default=30, ge=5, le=600)


class EmbeddingSettings(BaseModel):
    provider: Literal["disabled", "ollama", "openai_compatible", "local_onnx"] = "disabled"
    base_url: str = "http://host.docker.internal:11434"
    api_key: str = ""
    model: str = "bge-m3"
    dimensions: int = Field(default=0, ge=0, le=8192)
    chunk_size: int = Field(default=500, ge=100, le=4000)
    chunk_overlap: int = Field(default=80, ge=0, le=500)
    timeout_seconds: float = Field(default=20.0, ge=2.0, le=120.0)

    def fingerprint(self, effective_dim: int | None = None) -> str:
        dim = effective_dim if effective_dim is not None else self.dimensions
        raw = f"{self.provider}|{self.model.strip()}|{dim}|{self.chunk_size}"
        return hashlib.sha256(raw.encode("utf-8")).hexdigest()[:24]


class VisionSettings(BaseModel):
    provider: Literal["disabled", "ollama", "openai_compatible", "local_onnx"] = "disabled"
    base_url: str = "http://host.docker.internal:11434"
    api_key: str = ""
    model: str = ""
    dimensions: int = Field(default=0, ge=0, le=8192)
    timeout_seconds: float = Field(default=25.0, ge=2.0, le=120.0)

    def fingerprint(self, effective_dim: int | None = None) -> str:
        dim = effective_dim if effective_dim is not None else self.dimensions
        raw = f"vision|{self.provider}|{self.model.strip()}|{dim}"
        return hashlib.sha256(raw.encode("utf-8")).hexdigest()[:24]


class WorkerSettings(BaseModel):
    media_concurrency: int = Field(default=4, ge=1, le=16)
    ocr_concurrency: int = Field(default=1, ge=1, le=8)
    vector_concurrency: int = Field(default=2, ge=1, le=8)
    ocr_enabled: bool = True
    media_archive_enabled: bool = True
    night_boost_enabled: bool = False
    night_start_hour: int = Field(default=1, ge=0, le=23)
    night_end_hour: int = Field(default=6, ge=0, le=23)
    night_concurrency_multiplier: int = Field(default=2, ge=1, le=4)
    max_image_bytes: int = Field(default=20 * 1024 * 1024, ge=1024 * 1024, le=50 * 1024 * 1024)
    max_image_pixels: int = Field(default=40_000_000, ge=1_000_000, le=120_000_000)


class ProxySettings(BaseModel):
    http_proxy: str = ""
    domains: list[str] = Field(default_factory=lambda: list(DEFAULT_PROXY_DOMAINS))

    @field_validator("domains")
    @classmethod
    def normalize_domains(cls, v: list[str]) -> list[str]:
        cleaned: list[str] = []
        seen: set[str] = set()
        for item in v:
            host = item.strip().lower().lstrip(".")
            if host and host not in seen:
                seen.add(host)
                cleaned.append(host)
        return cleaned


class BackupSettings(BaseModel):
    daily_backup_enabled: bool = True
    retain_count: int = Field(default=7, ge=1, le=60)


class AppSettings(BaseModel):
    auth: AuthSettings = Field(default_factory=AuthSettings)
    embedding: EmbeddingSettings = Field(default_factory=EmbeddingSettings)
    vision: VisionSettings = Field(default_factory=VisionSettings)
    workers: WorkerSettings = Field(default_factory=WorkerSettings)
    proxy: ProxySettings = Field(default_factory=ProxySettings)
    backup: BackupSettings = Field(default_factory=BackupSettings)

    def to_public_dict(self) -> dict:
        data = self.model_dump()
        data["auth"].pop("admin_password_hash", None)
        data["auth"]["initialized"] = bool(self.auth.admin_password_hash)
        emb_key = data["embedding"].pop("api_key", "")
        data["embedding"]["api_key_configured"] = bool(emb_key)
        vis_key = data["vision"].pop("api_key", "")
        data["vision"]["api_key_configured"] = bool(vis_key)
        return data


class DataPaths:
    """Single-volume data layout strictly separating authoritative DB from derived indexes."""

    def __init__(self, root: Path):
        self.root = root.resolve()
        self.config_dir = self.root / "config"
        self.settings_file = self.config_dir / "settings.json"
        self.db_dir = self.root / "db"
        self.archive_db = self.db_dir / "archive.sqlite"
        self.backup_dir = self.db_dir / "archive_backups"
        self.fts_db = self.db_dir / "search_fts.sqlite"
        self.vectors_dir = self.root / "vectors"
        self.media_dir = self.root / "media"
        self.media_orig_dir = self.media_dir / "orig"
        self.media_thumb_dir = self.media_dir / "thumb"
        self.logs_dir = self.root / "logs"
        self.log_file = self.logs_dir / "server.log"

    def ensure_dirs(self) -> None:
        for directory in (
            self.root,
            self.config_dir,
            self.db_dir,
            self.backup_dir,
            self.vectors_dir,
            self.media_orig_dir,
            self.media_thumb_dir,
            self.logs_dir,
        ):
            directory.mkdir(parents=True, exist_ok=True)


def atomic_write_bytes(path: Path, payload: bytes) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp_path = path.with_name(f"{path.name}.tmp.{os.getpid()}.{threading.get_ident()}")
    with open(tmp_path, "wb") as fh:
        fh.write(payload)
        fh.flush()
        os.fsync(fh.fileno())
    os.replace(tmp_path, path)


def atomic_write_text(path: Path, text: str) -> None:
    atomic_write_bytes(path, text.encode("utf-8"))


class SettingsManager:
    def __init__(self, paths: DataPaths):
        self.paths = paths
        self._lock = threading.RLock()
        self._settings = self._load()

    def _backup_file(self) -> Path:
        return self.paths.settings_file.with_name(f"{self.paths.settings_file.name}.bak")

    def _load(self) -> AppSettings:
        self.paths.ensure_dirs()
        cfg_logger = logging.getLogger("index_record_nas.config")
        if self.paths.settings_file.is_file():
            try:
                raw = json.loads(self.paths.settings_file.read_text(encoding="utf-8"))
                return AppSettings.model_validate(raw)
            except Exception as exc:
                # Never silently wipe an existing settings.json (could clear admin password hash and reopen /setup!)
                stamp = int(time.time())
                corrupt_copy = self.paths.settings_file.with_name(f"settings.json.corrupt.{stamp}")
                try:
                    shutil.copy2(self.paths.settings_file, corrupt_copy)
                except OSError:
                    pass
                bak = self._backup_file()
                if bak.is_file():
                    try:
                        bak_raw = json.loads(bak.read_text(encoding="utf-8"))
                        recovered = AppSettings.model_validate(bak_raw)
                        cfg_logger.error(
                            "Failed to parse settings.json (%s); backed up to %s and recovered from settings.json.bak",
                            exc,
                            corrupt_copy.name,
                        )
                        self._persist(recovered)
                        return recovered
                    except Exception as bak_exc:
                        cfg_logger.error("Fallback settings.json.bak is also invalid: %s", bak_exc)
                cfg_logger.critical(
                    "Refusing to overwrite corrupted settings.json (%s); preserved at %s",
                    exc,
                    corrupt_copy.name,
                )
                raise RuntimeError(
                    f"配置文件 settings.json 解析失败，已保留现场副本 {corrupt_copy.name} 并中止默认覆写: {exc}"
                ) from exc
        settings = AppSettings()
        self._persist(settings)
        return settings

    def _persist(self, settings: AppSettings) -> None:
        payload = json.dumps(settings.model_dump(), ensure_ascii=False, indent=2)
        if self.paths.settings_file.is_file():
            try:
                shutil.copy2(self.paths.settings_file, self._backup_file())
            except OSError:
                pass
        atomic_write_text(self.paths.settings_file, payload)

    def get(self) -> AppSettings:
        with self._lock:
            return self._settings.model_copy(deep=True)

    def update(self, settings: AppSettings) -> AppSettings:
        with self._lock:
            self._persist(settings)
            self._settings = settings.model_copy(deep=True)
            return self.get()

    def patch(self, patch_data: dict) -> AppSettings:
        with self._lock:
            current = self._settings.model_dump()
            for section in ("auth", "embedding", "vision", "workers", "proxy", "backup"):
                if section not in patch_data or not isinstance(patch_data[section], dict):
                    continue
                sec_patch = dict(patch_data[section])
                # Never overwrite password hash via generic settings patch
                if section == "auth":
                    sec_patch.pop("admin_password_hash", None)
                    sec_patch.pop("initialized", None)
                # Preserve existing api_key if omitted or explicitly null
                if section in ("embedding", "vision"):
                    sec_patch.pop("api_key_configured", None)
                    if "api_key" in sec_patch and sec_patch["api_key"] is None:
                        sec_patch.pop("api_key")
                current[section].update(sec_patch)
            validated = AppSettings.model_validate(current)
            self._persist(validated)
            self._settings = validated
            return self.get()


def configure_logging(paths: DataPaths, level: str = "INFO") -> logging.Logger:
    paths.ensure_dirs()
    logger = logging.getLogger("index_record_nas")
    logger.setLevel(getattr(logging, level.upper(), logging.INFO))
    if not any(isinstance(h, RotatingFileHandler) and Path(h.baseFilename) == paths.log_file for h in logger.handlers):
        formatter = logging.Formatter(
            "%(asctime)s [%(levelname)s] %(name)s: %(message)s",
            datefmt="%Y-%m-%d %H:%M:%S",
        )
        file_handler = RotatingFileHandler(
            paths.log_file,
            maxBytes=10 * 1024 * 1024,
            backupCount=5,
            encoding="utf-8",
        )
        file_handler.setFormatter(formatter)
        logger.addHandler(file_handler)
    return logger


def resolve_data_dir() -> Path:
    env_dir = os.environ.get("INDEX_RECORD_DATA_DIR", "").strip()
    if env_dir:
        return Path(env_dir)
    return Path("/data")
