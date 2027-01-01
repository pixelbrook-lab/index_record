from __future__ import annotations

from contextlib import asynccontextmanager
from pathlib import Path
from urllib.parse import urlsplit

from fastapi import FastAPI, Request, Response
from fastapi.responses import FileResponse, JSONResponse
from starlette.datastructures import Headers
from starlette.middleware.base import BaseHTTPMiddleware
from starlette.middleware.gzip import GZipMiddleware
from starlette.routing import Route
from starlette.types import ASGIApp, Receive, Scope, Send

from app import __version__
from app.api import (
    branch_routes,
    collections_routes,
    drop_routes,
    library_routes,
    passage_routes,
    preservation_routes,
    reading_routes,
)
from app.api.activity_routes import router as activity_router
from app.api.admin_routes import router as admin_router
from app.api.auth_routes import router as auth_router
from app.api.deps import AppContainer
from app.api.history_routes import router as history_router
from app.api.mcp_reader import ReaderEndpoint
from app.api.media_routes import router as media_router
from app.api.records_routes import router as records_router
from app.api.search_routes import router as search_router
from app.api.sync_routes import router as sync_router
from app.config import DataPaths, SettingsManager, configure_logging, resolve_data_dir
from app.db.archive_db import ArchiveDB
from app.db.archive_identity import ArchiveMismatch
from app.db.fts_db import SearchFtsDB
from app.mcp_access import ReaderKeys
from app.mcp_access import router as reader_admin
from app.search.embedder import EmbeddingClient
from app.search.hybrid_search import HybridSearchService
from app.search.vector_store import VectorStoreManager
from app.security import LoginRateLimiter
from app.services.backup_inbox import Inbox
from app.services.reading_activity import install_activity
from app.services.research_library import install_research
from app.workers.manager import WorkerManager

STRICT_CSP = (
    "default-src 'self'; "
    "img-src 'self' data: blob:; "
    "script-src 'self'; "
    "style-src 'self' 'unsafe-inline'; "
    "font-src 'self' data:; "
    "connect-src 'self'; "
    "object-src 'none'; "
    "base-uri 'none'; "
    "frame-ancestors 'none'; "
    "form-action 'self'"
)


class MobileReadCompression:
    """Compress large JSON reads from the mobile client, never binary or admin routes."""

    routes = frozenset({
        ("POST", "/api/v1/search"),
        ("GET", "/api/v1/records/by-identity"),
        ("GET", "/api/v1/library/topic"),
        ("GET", "/api/v1/library/collection/list"),
        ("GET", "/api/v1/library/focus/list"),
        ("GET", "/api/v1/library/changes"),
        ("GET", "/api/v1/library/history"),
        ("GET", "/api/v1/library/branches/view"),
        ("GET", "/api/v1/library/annual"),
        ("GET", "/api/v1/library/projects"),
        ("GET", "/api/v1/library/assets"),
        ("GET", "/api/v1/library/passages"),
        ("POST", "/api/v1/search/history"),
        ("POST", "/api/v1/search/history/read"),
    })

    def __init__(self, app: ASGIApp):
        self.app = app
        self.compressed = GZipMiddleware(app, minimum_size=4096, compresslevel=1)

    async def __call__(self, scope: Scope, receive: Receive, send: Send) -> None:
        if scope["type"] == "http" and (scope["method"], scope["path"]) in self.routes:
            headers = Headers(scope=scope)
            # OkHttp offers gzip explicitly. Leave weighted negotiation (including
            # gzip;q=0), ranges and existing browser sessions to the normal handler.
            encodings = ",".join(headers.getlist("accept-encoding"))
            if (
                headers.get("authorization", "").lower().startswith("bearer ")
                and "range" not in headers
                and ";" not in encodings
                and "gzip" in (part.strip() for part in encodings.split(","))
                and "no-transform" not in headers.get("cache-control", "").lower()
            ):
                await self.compressed(scope, receive, send)
                return
        await self.app(scope, receive, send)


class SecurityHardeningMiddleware(BaseHTTPMiddleware):
    """Enforces Fetch Metadata CSRF isolation and strict security response headers."""

    async def dispatch(self, request: Request, call_next):
        # Fetch Metadata + Origin CSRF protection on browser state-changing API calls without Bearer token
        if request.method not in ("GET", "HEAD", "OPTIONS"):
            has_bearer = request.headers.get("authorization", "").lower().startswith("bearer ")
            if not has_bearer:
                sec_site = request.headers.get("sec-fetch-site", "").strip().lower()
                if sec_site and sec_site not in ("same-origin", "none"):
                    return JSONResponse(
                        status_code=403,
                        content={"detail": "拒绝跨站写请求 (Fetch Metadata CSRF 拦截)"},
                        headers={"Vary": "Sec-Fetch-Dest, Sec-Fetch-Mode, Sec-Fetch-Site, Origin"},
                    )
                origin = request.headers.get("origin", "").strip()
                if origin and origin.lower() != "null":
                    host = request.headers.get("host", "").strip().lower()
                    origin_netloc = urlsplit(origin).netloc.lower()
                    if host and origin_netloc and origin_netloc != host:
                        return JSONResponse(
                            status_code=403,
                            content={"detail": "拒绝跨源写请求 (Origin CSRF 拦截)"},
                            headers={"Vary": "Sec-Fetch-Dest, Sec-Fetch-Mode, Sec-Fetch-Site, Origin"},
                        )

        response: Response = await call_next(request)
        response.headers.setdefault("Content-Security-Policy", STRICT_CSP)
        response.headers.setdefault("X-Content-Type-Options", "nosniff")
        response.headers.setdefault("X-Frame-Options", "DENY")
        response.headers.setdefault("Referrer-Policy", "no-referrer")
        response.headers.setdefault("Permissions-Policy", "camera=(), geolocation=(), microphone=()")
        response.headers.setdefault("Cross-Origin-Opener-Policy", "same-origin-allow-popups")
        response.headers.setdefault("Cross-Origin-Resource-Policy", "same-origin")
        fetch_vary = "Sec-Fetch-Dest, Sec-Fetch-Mode, Sec-Fetch-Site"
        if (request.method, request.scope["path"]) in MobileReadCompression.routes:
            # Identity and gzip variants share a URL, including on a reverse proxy.
            vary = [h.strip() for h in response.headers.get("Vary", "").split(",") if h.strip()]
            for name in ("Accept-Encoding", "Authorization", *fetch_vary.split(", ")):
                if name.lower() not in {item.lower() for item in vary}:
                    vary.append(name)
            response.headers["Vary"] = ", ".join(vary)
        else:
            response.headers.setdefault("Vary", fetch_vary)
        return response


def create_app(
    *,
    data_dir: Path | None = None,
    start_workers: bool = True,
    static_dir: Path | None = None,
    embedder: EmbeddingClient | None = None,
) -> FastAPI:
    paths = DataPaths(data_dir or resolve_data_dir())
    paths.ensure_dirs()
    configure_logging(paths)
    settings_manager = SettingsManager(paths)
    archive_db = ArchiveDB(paths.archive_db)
    archive_db.write(install_activity)
    archive_db.write(install_research)
    archive_db.write(passage_routes.install_passages)
    fts_db = SearchFtsDB(paths.fts_db)
    fts_db.repair_filter_metadata(paths.archive_db)
    fts_db.repair_ocr_links(archive_db)
    vector_store = VectorStoreManager(paths.vectors_dir)
    emb_client = embedder or EmbeddingClient()
    search_service = HybridSearchService(archive_db, fts_db, vector_store, emb_client)
    worker_manager = WorkerManager(paths, settings_manager, archive_db, fts_db, vector_store, emb_client)
    init_settings = settings_manager.get()
    rate_limiter = LoginRateLimiter(
        max_failures=init_settings.auth.max_login_failures,
        base_lockout_seconds=init_settings.auth.base_lockout_seconds,
    )
    container = AppContainer(
        paths=paths,
        settings_manager=settings_manager,
        archive_db=archive_db,
        fts_db=fts_db,
        vector_store=vector_store,
        embedder=emb_client,
        search_service=search_service,
        worker_manager=worker_manager,
        rate_limiter=rate_limiter,
    )

    @asynccontextmanager
    async def lifespan(app: FastAPI):
        if start_workers:
            await container.worker_manager.start()
            container.library.start()
            app.state.inbox.start()
        try:
            async with reader.run():
                yield
        finally:
            app.state.inbox.close()
            container.vault.close()
            container.library.close()
            await container.worker_manager.stop()
            container.fts_db.close()
            container.archive_db.close()

    app = FastAPI(
        title="Index Record NAS Companion",
        version=__version__,
        docs_url=None,
        redoc_url=None,
        openapi_url=None,
        lifespan=lifespan,
    )
    app.state.container = container
    container.reader_keys = ReaderKeys(paths.config_dir)
    reader = ReaderEndpoint(container)
    app.router.routes.append(Route("/mcp", reader, methods=["POST", "GET", "DELETE"], name="reader-mcp"))
    app.state.inbox = Inbox(container)
    app.add_middleware(MobileReadCompression)
    app.add_middleware(SecurityHardeningMiddleware)

    @app.exception_handler(ArchiveMismatch)
    async def archive_changed(_request: Request, _exc: ArchiveMismatch):
        return JSONResponse(
            status_code=409,
            content={"detail": "NAS 归档库已切换或回退，请重新核对同步状态", "code": "archive_mismatch"},
            headers={"Cache-Control": "no-store"},
        )

    @app.get("/healthz")
    def healthz():
        return {"ok": True, "version": __version__}

    app.include_router(auth_router)
    app.include_router(sync_router)
    app.include_router(drop_routes.router)
    app.include_router(drop_routes.admin)
    app.include_router(records_router)
    app.include_router(search_router)
    app.include_router(media_router)
    app.include_router(admin_router)
    app.include_router(reader_admin)
    app.include_router(library_routes.router)
    app.include_router(reading_routes.router)
    app.include_router(activity_router)
    app.include_router(passage_routes.router)
    app.include_router(branch_routes.router)
    app.include_router(collections_routes.router)
    app.include_router(history_router)
    app.include_router(library_routes.admin)
    app.include_router(preservation_routes.router)

    resolved_static = (static_dir or (Path(__file__).resolve().parent / "static")).resolve()

    @app.get("/{full_path:path}", include_in_schema=False)
    def serve_spa(full_path: str):
        if full_path.startswith("api/"):
            return JSONResponse(status_code=404, content={"detail": "Not Found"})
        if not resolved_static.is_dir():
            return JSONResponse(
                status_code=200,
                content={"service": "index-record-nas", "version": __version__, "frontend": "not_built"},
            )
        clean = full_path.lstrip("/")
        if clean:
            candidate = (resolved_static / clean).resolve()
            if candidate.is_relative_to(resolved_static) and candidate.is_file():
                return FileResponse(str(candidate))
        index_html = resolved_static / "index.html"
        if index_html.is_file():
            return FileResponse(str(index_html), media_type="text/html; charset=utf-8")
        return JSONResponse(status_code=404, content={"detail": "Frontend bundle missing"})

    return app


def app_factory() -> FastAPI:
    """ASGI factory entrypoint for `uvicorn app.main:app_factory --factory`."""
    return create_app()

