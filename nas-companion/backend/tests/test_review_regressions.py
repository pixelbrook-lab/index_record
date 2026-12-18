from __future__ import annotations

import io
import json
import os
import shutil
import subprocess
import zipfile
from pathlib import Path

import httpx
import pytest
from fastapi.testclient import TestClient

from app.config import AppSettings, DataPaths
from app.db.archive_db import ArchiveDB
from app.db.fts_db import SearchFtsDB
from app.main import create_app
from app.search.embedder import EmbeddingClient
from app.search.hybrid_search import HybridSearchService, SearchRequestParams
from app.search.vector_store import VectorStoreManager
from app.security import (
    SecurityError,
    safe_stream_get,
    sanitize_external_url,
    sanitize_html,
)
from app.services.content_render import render_safe_html
from app.services.importer import import_backup_zip
from app.services.relations import fetch_record_with_relations
from app.workers.media_worker import MediaWorker
from app.workers.vector_worker import VectorWorker


def test_html_sanitizer_void_drop_tags_do_not_swallow_article_body():
    """Regression: <meta>/<input>/<link>/<base>/<embed> have no closing tag and must NOT trap _drop_depth."""
    html_meta = '<meta charset="utf-8"><link rel="stylesheet" href="x"><base href="/"><p>正文必须完整保留</p>'
    cleaned1 = sanitize_html(html_meta)
    assert "正文必须完整保留" in cleaned1
    assert "<meta" not in cleaned1 and "<link" not in cleaned1 and "<base" not in cleaned1

    html_input = '<p>前段</p><input type="hidden" name="csrf" value="1"><embed src="evil.swf"><p>后段同样保留</p>'
    cleaned2 = sanitize_html(html_input)
    assert "前段" in cleaned2
    assert "后段同样保留" in cleaned2
    assert "<input" not in cleaned2 and "<embed" not in cleaned2

    html_self_closing_iframe = '<p>A</p><iframe src="https://evil.example" /><p>B</p>'
    cleaned3 = sanitize_html(html_self_closing_iframe)
    assert "A" in cleaned3 and "B" in cleaned3
    assert "iframe" not in cleaned3


def test_markdown_math_preserves_dollar_variables_inside_code_blocks():
    """Regression: $HOME / $PATH inside fenced or inline code must NOT be rewritten as LaTeX math."""
    md = "行内公式 $a^2 + b^2 = c^2$，代码 `echo $HOME`：\n\n```bash\necho $HOME and $PATH\n```\n"
    rendered = render_safe_html(md, "markdown_math")
    assert 'class="language-math"' in rendered
    assert "a^2 + b^2 = c^2" in rendered
    assert "echo $HOME and $PATH" in rendered
    assert "echo $HOME" in rendered
    assert '<span class="math-inline"><code class="language-math">HOME' not in rendered


def test_single_cjk_char_search_hits_long_sentences(tmp_path: Path):
    """Regression: 1-char CJK queries must match characters embedded in >4-char CJK sentences."""
    adb = ArchiveDB(tmp_path / "archive.sqlite")
    fdb = SearchFtsDB(tmp_path / "fts.sqlite")
    try:
        res = adb.upsert_batch(
            [{"platform": "zhihu", "platformId": "long_cjk", "title": "指南", "content": "飞牛私有云容器安全归档实践"}],
            [],
        )
        fdb.upsert_records(res["touched_records"])
        hits_cloud = fdb.search_text_exact("云")
        hits_end = fdb.search_text_exact("践")
        assert len(hits_cloud) == 1
        assert len(hits_end) == 1
    finally:
        fdb.close()
        adb.close()


@pytest.mark.asyncio
async def test_proxied_ssrf_blocks_obfuscated_ips_credentials_and_allowlist_escape():
    """Regression: proxied fetch must block decimal/hex/shorthand IPs, credentials, and 302 redirect leaving allowlist."""

    def handler(req: httpx.Request) -> httpx.Response:
        if req.url.host == "pbs.twimg.com":
            return httpx.Response(302, headers={"Location": "http://rebind-lan.example/secret"})
        return httpx.Response(200, content=b"SHOULD_NOT_REACH")

    async with httpx.AsyncClient(transport=httpx.MockTransport(handler)) as client:
        for bad in (
            "http://2130706433:5666/admin",  # decimal 127.0.0.1
            "http://0x7f000001/admin",  # hex 127.0.0.1
            "http://0177.0.0.1/admin",  # octal 127.0.0.1
            "http://127.1/admin",  # shorthand 127.0.0.1
            "http://user:pass@pbs.twimg.com/a.jpg",
            "http://fnos/admin",  # single-label internal hostname
        ):
            with pytest.raises(SecurityError):
                await safe_stream_get(
                    client,
                    bad,
                    skip_ssrf_dns_for_proxy=True,
                    proxy_host_allowlist=["twimg.com"],
                )

        # Redirect from allowed proxy domain to non-allowlisted domain that resolves to RFC1918 LAN IP
        with pytest.raises(SecurityError):
            await safe_stream_get(
                client,
                "https://pbs.twimg.com/media/1.jpg",
                skip_ssrf_dns_for_proxy=True,
                proxy_host_allowlist=["twimg.com"],
                resolver=lambda host, port: ["192.168.1.1"],
            )


@pytest.mark.asyncio
async def test_circuit_open_defers_next_retry_at_preventing_busy_loop(tmp_path: Path):
    """Regression: CIRCUIT_OPEN must postpone media_map.next_retry_at so _media_loop does not busy-spin at 100% CPU."""
    paths = DataPaths(tmp_path)
    paths.ensure_dirs()
    adb = ArchiveDB(paths.archive_db)
    try:
        adb.upsert_batch(
            [
                {
                    "platform": "weibo",
                    "platformId": "wb_cb",
                    "content": "![a](https://wx1.sinaimg.cn/1.jpg) ![b](https://wx1.sinaimg.cn/2.jpg)",
                    "contentFormat": "markdown",
                }
            ],
            [],
        )
        rows = adb.read(lambda conn: [dict(r) for r in conn.execute("SELECT id, url FROM media_map ORDER BY id").fetchall()])
        assert len(rows) == 2

        transport = httpx.MockTransport(lambda req: httpx.Response(403))
        worker = MediaWorker(paths, adb, resolver=lambda h, p: ["93.184.216.34"], http_transport=transport)
        settings = AppSettings()

        # Trip circuit breaker (5 consecutive 403s on wx1.sinaimg.cn)
        for _ in range(5):
            await worker.fetch_and_archive_url(rows[0]["url"], settings, media_id=rows[0]["id"])

        # Second pending image hits CIRCUIT_OPEN and must have next_retry_at deferred in DB
        res = await worker.fetch_and_archive_url(rows[1]["url"], settings, media_id=rows[1]["id"])
        assert res["status"] == "CIRCUIT_OPEN"
        pending_now = worker.pick_pending_batch(limit=10)
        assert all(p["id"] != rows[1]["id"] for p in pending_now)
    finally:
        adb.close()


class _SwitchableDimEmbedder(EmbeddingClient):
    def __init__(self, dim: int, fail_after: int | None = None):
        super().__init__()
        self.dim = dim
        self.fail_after = fail_after
        self.calls = 0

    async def embed_texts(self, texts: list[str], cfg) -> list[list[float]]:
        self.calls += 1
        if self.fail_after is not None and self.calls > self.fail_after:
            raise RuntimeError("simulated mid-shadow failure")
        out = []
        for t in texts:
            vec = [0.0] * self.dim
            for idx, ch in enumerate(t):
                vec[ord(ch) % self.dim] += 1.0 + (idx % 3) * 0.1
            out.append(vec)
        return out


@pytest.mark.asyncio
async def test_fts_rebuild_and_failed_shadow_preserve_live_vector_search(tmp_path: Path):
    """Regression: deterministic chunk_ids survive FTS rebuilds, and a failed shadow rebuild never disrupts live search."""
    paths = DataPaths(tmp_path)
    paths.ensure_dirs()
    adb = ArchiveDB(paths.archive_db)
    fdb = SearchFtsDB(paths.fts_db)
    vs = VectorStoreManager(paths.vectors_dir)
    emb = _SwitchableDimEmbedder(dim=16)
    vw = VectorWorker(paths, adb, fdb, vs, emb)
    search_svc = HybridSearchService(adb, fdb, vs, emb)
    try:
        res = adb.upsert_batch(
            [
                {"platform": "zhihu", "platformId": "v1", "title": "量子计算笔记", "content": "超导量子比特纠错编码"},
                {"platform": "zhihu", "platformId": "v2", "title": "咖啡烘焙日志", "content": "浅烘埃塞俄比亚手冲风味"},
            ],
            [],
        )
        fdb.upsert_records(res["touched_records"])
        settings = AppSettings()
        settings.embedding.provider = "ollama"
        settings.embedding.model = "m-16"

        for rec in vw.pick_pending_records(limit=10):
            assert await vw.process_text_record(rec, settings)

        # 1. Rebuild FTS5: deterministic chunk_ids must keep vector semantic search fully operational!
        fdb.rebuild_from_archive(adb)
        s1 = await search_svc.search(SearchRequestParams(query="量子比特纠错", sources=["TEXT_SEMANTIC"]), settings)
        assert s1["used_vector_search"] is True
        assert s1["results"][0]["record"]["platformId"] == "v1"

        # 2. Failed shadow rebuild (different model + chunk_size) must NOT wipe live FTS or live old vector index
        failing_emb = _SwitchableDimEmbedder(dim=32, fail_after=1)
        vw_fail = VectorWorker(paths, adb, fdb, vs, failing_emb)
        settings_new = settings.model_copy(deep=True)
        settings_new.embedding.model = "m-32-fail"
        settings_new.embedding.chunk_size = 200
        with pytest.raises(RuntimeError, match="simulated mid-shadow failure"):
            await vw_fail.rebuild_text_shadow(settings_new)

        # Live FTS + old 16-dim vector index must both still serve accurately!
        assert len(fdb.search_text_exact("咖啡")) == 1
        s2 = await search_svc.search(SearchRequestParams(query="量子比特纠错", sources=["TEXT_SEMANTIC"]), settings)
        assert s2["results"][0]["record"]["platformId"] == "v1"
    finally:
        fdb.close()
        adb.close()


def test_comment_tree_handles_external_cycle_without_recursion_error(tmp_path: Path):
    """Regression: cycle A -> B -> C -> B must not cause RecursionError when building/serializing comment trees."""
    adb = ArchiveDB(tmp_path / "archive.sqlite")
    try:
        adb.upsert_batch(
            [
                {"platform": "tieba", "platformId": "post_1", "recordType": "lou", "title": "主帖", "content": "主帖"},
                {"platform": "tieba", "platformId": "c_a", "recordType": "comment", "parentId": "c_b", "content": "A"},
                {"platform": "tieba", "platformId": "c_b", "recordType": "comment", "parentId": "c_c", "content": "B"},
                {"platform": "tieba", "platformId": "c_c", "recordType": "comment", "parentId": "c_b", "content": "C"},
                {"platform": "tieba", "platformId": "c_root", "recordType": "comment", "parentId": "post_1", "content": "R"},
            ],
            [],
        )
        # Also test direct mutual cycle attached to root
        adb.upsert_batch(
            [
                {"platform": "tieba", "platformId": "c_x", "recordType": "comment", "parentId": "post_1", "content": "X"},
                {"platform": "tieba", "platformId": "c_y", "recordType": "comment", "parentId": "c_x", "content": "Y"},
            ],
            [],
        )
        # Mutate DB directly to craft cycle c_x -> c_y -> c_x with c_z -> c_x
        adb.write(
            lambda conn: (
                conn.execute("UPDATE records SET parent_id = 'c_y' WHERE platform_id = 'c_x'"),
                conn.execute("UPDATE records SET parent_id = 'c_x' WHERE platform_id = 'c_y'"),
                conn.execute(
                    """
                    INSERT INTO records (platform, platform_id, record_type, title, content, parent_id, created_at, updated_at)
                    VALUES ('tieba', 'c_z', 'comment', '', 'Z', 'c_x', 1, 1)
                    """
                ),
            )
        )
        # Force c_x into tree discovery by referencing post_1 on c_x's sibling check or query c_y
        rec_x = adb.read(lambda conn: dict(conn.execute("SELECT * FROM records WHERE platform_id = 'c_x'").fetchone()))
        rel = fetch_record_with_relations(adb._get_read_conn(), rec_x)
        # Traverse tree recursively to ensure zero cycle / RecursionError
        visited = set()

        def _walk(nodes):
            for n in nodes:
                assert n["platform_id"] not in visited
                visited.add(n["platform_id"])
                _walk(n["children"])

        _walk(rel["comment_tree"])
    finally:
        adb.close()


def test_zip_import_enforces_real_stream_byte_limit(tmp_path: Path):
    """Regression: zip stream reader must enforce actual decompressed byte limit even when ZipInfo header is small."""
    adb = ArchiveDB(tmp_path / "archive.sqlite")
    fdb = SearchFtsDB(tmp_path / "fts.sqlite")
    try:
        buf = io.BytesIO()
        with zipfile.ZipFile(buf, "w", compression=zipfile.ZIP_DEFLATED) as zf:
            payload = ("\n".join(
                json.dumps({"platform": "zhihu", "platformId": f"id_{i}", "content": "X" * 500})
                for i in range(40)
            )).encode("utf-8")
            zf.writestr("records.jsonl", payload)
        with pytest.raises(SecurityError):
            import_backup_zip(buf.getvalue(), adb, fdb, max_total_bytes=4096)
    finally:
        fdb.close()
        adb.close()


def test_api_security_regressions_xff_tags_diff_origin_and_source_url(tmp_path: Path):
    """
    Regression bundle:
    - Spoofed X-Forwarded-For does NOT bypass 5-failure login lockout by default
    - Tag filters with SQL wildcards (_, %) or '|' do exact tag matching
    - Snapshot diff rejects snapshots belonging to a different record on the same platform
    - Cross-origin Origin header is rejected even without Sec-Fetch-Site
    - javascript: sourceUrl is stripped on API serialization
    - Shutdown cleanly releases SQLite file handles (no WinError 32 on Windows temp cleanup)
    """
    app = create_app(data_dir=tmp_path, start_workers=False)
    with TestClient(app) as client:
        assert client.post("/api/v1/auth/setup", json={"password": "StrongAdminPass!2026"}).status_code == 200
        assert client.post("/api/v1/auth/logout").status_code == 200

        # 1. Spoofing X-Forwarded-For must NOT evade lockout
        statuses = []
        for i in range(5):
            r = client.post(
                "/api/v1/auth/login",
                json={"password": "wrong-password"},
                headers={"X-Forwarded-For": f"198.51.100.{i + 1}"},
            )
            statuses.append(r.status_code)
        assert statuses[-1] == 429

        # Reset limiter to log in cleanly for subsequent checks
        app.state.container.rate_limiter.record_success("testclient")
        assert client.post("/api/v1/auth/login", json={"password": "StrongAdminPass!2026"}).status_code == 200

        # 2. Cross-origin Origin header without Sec-Fetch-Site must be blocked
        r_csrf = client.post(
            "/api/v1/auth/tokens",
            json={"name": "evil"},
            headers={"Origin": "https://attacker.example"},
        )
        assert r_csrf.status_code == 403

        # 3. Push records with javascript: sourceUrl and snapshots across two records
        r_tok = client.post("/api/v1/auth/tokens", json={"name": "phone"}).json()
        bearer = {"Authorization": f"Bearer {r_tok['token']}"}
        r_push = client.post(
            "/api/v1/sync/push",
            headers=bearer,
            json={
                "records": [
                    {
                        "platform": "zhihu",
                        "platformId": "r1",
                        "title": "记录一",
                        "content": "测试内容甲",
                        "sourceUrl": "javascript:alert(1)",
                    },
                    {
                        "platform": "zhihu",
                        "platformId": "r2",
                        "title": "记录二",
                        "content": "测试内容乙",
                        "sourceUrl": "https://www.zhihu.com/question/123",
                    },
                ],
                "snapshots": [
                    {"key": "snap_r1", "platform": "zhihu", "identityId": "r1", "captureTime": 1, "recordJson": '{"title":"一","content":"旧"}'},
                    {"key": "snap_r2", "platform": "zhihu", "identityId": "r2", "captureTime": 2, "recordJson": '{"title":"二","content":"他人的快照"}'},
                ],
            },
        )
        assert r_push.status_code == 200

        # javascript: sourceUrl must be sanitized to empty string, while https URL stays intact
        d1 = client.get("/api/v1/records/1").json()
        d2 = client.get("/api/v1/records/2").json()
        assert d1["record"]["sourceUrl"] == ""
        assert d2["record"]["sourceUrl"] == "https://www.zhihu.com/question/123"
        assert sanitize_external_url("data:text/html,<script>alert(1)</script>") == ""

        # 4. Exact tag filtering with SQL wildcard '_' and '|' delimiter
        assert client.put("/api/v1/records/1/tags", json={"tags": ["foo_bar", "a|b"]}).status_code == 200
        assert client.put("/api/v1/records/2/tags", json={"tags": ["fooXbar", "a"]}).status_code == 200
        res_tag1 = client.get("/api/v1/records", params={"tag": "foo_bar"}).json()
        assert res_tag1["total"] == 1 and res_tag1["items"][0]["platformId"] == "r1"
        res_tag_pipe = client.post("/api/v1/search", json={"query": "测试内容", "tag": "a"}).json()
        assert res_tag_pipe["total"] == 1 and res_tag_pipe["results"][0]["record"]["platformId"] == "r2"

        # 5. Cross-record snapshot diff on the same platform MUST be rejected (404)
        r_cross_diff = client.get("/api/v1/records/1/diff", params={"from_snapshot": 1, "to_snapshot": 2})
        assert r_cross_diff.status_code == 404

        # 6. Admin settings rejects cloud IMDS model URL and bad proxy scheme
        r_bad_model = client.put(
            "/api/v1/admin/settings",
            json={"embedding": {"provider": "ollama", "base_url": "http://169.254.169.254/latest"}},
        )
        assert r_bad_model.status_code == 422
        r_bad_proxy = client.put(
            "/api/v1/admin/settings",
            json={"proxy": {"http_proxy": "file:///etc/passwd"}},
        )
        assert r_bad_proxy.status_code == 422

        # 7. Streaming FileResponse export succeeds and returns valid zip
        r_exp = client.get("/api/v1/export/archive")
        assert r_exp.status_code == 200
        with zipfile.ZipFile(io.BytesIO(r_exp.content), "r") as zf:
            assert "manifest.json" in zf.namelist()
            assert "records.jsonl" in zf.namelist()


def test_docker_entrypoint_and_container_permission_contract():
    """Regression: container entrypoint must stay pure LF and handle fnOS root-owned bind mounts via gosu + PUID/PGID."""
    repo_root = Path(__file__).resolve().parents[2]
    entrypoint = repo_root / "docker-entrypoint.sh"
    dockerfile = repo_root / "Dockerfile"
    compose = repo_root / "docker-compose.yml"
    env_example = repo_root / ".env.example"

    raw = entrypoint.read_bytes()
    assert not raw.startswith(b"\xef\xbb\xbf"), "docker-entrypoint.sh must not have UTF-8 BOM"
    assert b"\r" not in raw, "docker-entrypoint.sh must use pure LF line endings"
    ep_text = raw.decode("utf-8")
    assert ep_text.startswith("#!/bin/sh\n")
    assert 'gosu "${PUID}:${PGID}"' in ep_text
    assert 'if [ "$(id -u)" -eq 0 ]' in ep_text

    df_text = dockerfile.read_text(encoding="utf-8")
    assert "gosu" in df_text
    assert 'ENTRYPOINT ["/usr/local/bin/docker-entrypoint.sh"]' in df_text
    assert "\nUSER appuser" not in df_text

    compose_text = compose.read_text(encoding="utf-8")
    assert "PUID:" in compose_text
    assert "PGID:" in compose_text
    assert "no-new-privileges:true" in compose_text

    env_text = env_example.read_text(encoding="utf-8")
    assert "PUID=1000" in env_text
    assert "PGID=1000" in env_text


def _find_posix_sh() -> str | None:
    candidates = [
        shutil.which("sh"),
        r"C:\Program Files\Git\bin\sh.exe",
        r"C:\Program Files\Git\usr\bin\sh.exe",
    ]
    for cand in candidates:
        if cand and Path(cand).is_file():
            return cand
    return None


def _to_posix_path(path: Path) -> str:
    raw = str(path.resolve())
    if len(raw) >= 2 and raw[1] == ":":
        drive = raw[0].lower()
        rest = raw[2:].replace("\\", "/")
        return f"/{drive}{rest}"
    return raw.replace("\\", "/")


def test_docker_entrypoint_shell_execution_branches(tmp_path: Path):
    """Execute docker-entrypoint.sh under a real POSIX sh with mocked system binaries to verify all privilege & error branches."""
    sh_bin = _find_posix_sh()
    if not sh_bin:
        pytest.skip("POSIX sh binary unavailable on this host")

    repo_root = Path(__file__).resolve().parents[2]
    entrypoint = repo_root / "docker-entrypoint.sh"
    ep_posix = _to_posix_path(entrypoint)

    # Syntax check first
    syntax = subprocess.run([sh_bin, "-n", ep_posix], capture_output=True, text=True, check=False)
    assert syntax.returncode == 0, f"sh -n failed: {syntax.stderr}"

    mock_bin = tmp_path / "mock_bin"
    mock_bin.mkdir()
    log_file = tmp_path / "calls.log"
    state_dir = tmp_path / "state"
    state_dir.mkdir()

    def write_mock(name: str, body: str) -> None:
        script = mock_bin / name
        script.write_bytes(f"#!/bin/sh\n{body}\n".encode())
        script.chmod(0o755)

    write_mock(
        "id",
        """
if [ "${1:-}" = "-u" ] && [ "${2:-}" = "appuser" ]; then
    echo "${MOCK_APPUSER_UID:-1000}"
    exit 0
fi
if [ "${1:-}" = "-g" ] && [ "${2:-}" = "appuser" ]; then
    echo "${MOCK_APPUSER_GID:-1000}"
    exit 0
fi
if [ "${1:-}" = "-u" ]; then
    echo "${MOCK_UID:-0}"
    exit 0
fi
if [ "${1:-}" = "-g" ]; then
    echo "${MOCK_GID:-0}"
    exit 0
fi
exit 1
""",
    )
    write_mock("groupmod", 'echo "groupmod $*" >> "$MOCK_LOG"')
    write_mock("usermod", 'echo "usermod $*" >> "$MOCK_LOG"')
    write_mock("chown", 'echo "chown $*" >> "$MOCK_LOG"')
    write_mock(
        "chmod",
        """
echo "chmod $*" >> "$MOCK_LOG"
if [ "${MOCK_CHMOD_HEALS:-0}" = "1" ]; then
    touch "$MOCK_STATE/healed"
fi
""",
    )
    write_mock("find", 'echo "find $*" >> "$MOCK_LOG"')
    write_mock(
        "gosu",
        """
target="$1"
shift
echo "gosu $target -- $*" >> "$MOCK_LOG"
if [ "${1:-}" = "test" ] && [ "${2:-}" = "-w" ]; then
    if [ "${MOCK_WRITABLE:-1}" = "1" ] || [ -f "$MOCK_STATE/healed" ]; then
        exit 0
    fi
    exit 1
fi
echo "EXEC_HOME=$HOME" >> "$MOCK_LOG"
exit 0
""",
    )

    def run_ep(extra_env: dict[str, str], cmd: list[str] | None = None) -> tuple[subprocess.CompletedProcess[str], str]:
        if log_file.exists():
            log_file.unlink()
        healed = state_dir / "healed"
        if healed.exists():
            healed.unlink()
        data_dir = tmp_path / "data"
        fake_home = tmp_path / "fake_home"
        env = dict(os.environ)
        env["MOCK_BIN_POSIX"] = _to_posix_path(mock_bin)
        env["MOCK_LOG"] = _to_posix_path(log_file)
        env["MOCK_STATE"] = _to_posix_path(state_dir)
        env["INDEX_RECORD_DATA_DIR"] = _to_posix_path(data_dir)
        env["APPUSER_HOME"] = _to_posix_path(fake_home)
        env.update(extra_env)
        proc = subprocess.run(
            [
                sh_bin,
                "-c",
                'PATH="$MOCK_BIN_POSIX:$PATH" exec "$0" "$@"',
                ep_posix,
                *(cmd or ["uvicorn", "app.main:app_factory"]),
            ],
            capture_output=True,
            text=True,
            env=env,
            check=False,
        )
        logged = log_file.read_text(encoding="utf-8") if log_file.exists() else ""
        return proc, logged

    # 1. Default root start -> drops to 1000:1000 via gosu and uses find -H
    p1, log1 = run_ep({"MOCK_UID": "0", "PUID": "1000", "PGID": "1000"})
    assert p1.returncode == 0, p1.stderr
    assert "find -H " in log1
    assert "gosu 1000:1000 -- uvicorn app.main:app_factory" in log1
    assert f"EXEC_HOME={_to_posix_path(tmp_path / 'fake_home')}" in log1

    # 2. Custom PUID=1001, PGID=100 (fnOS/Synology users group) -> updates BOTH groupmod and usermod -u/-g
    p2, log2 = run_ep({"MOCK_UID": "0", "PUID": "1001", "PGID": "100"})
    assert p2.returncode == 0, p2.stderr
    assert "groupmod -o -g 100 appuser" in log2
    assert "usermod -o -u 1001 -g 100 appuser" in log2
    assert "gosu 1001:100 -- uvicorn app.main:app_factory" in log2

    # 3. Leading-zero / non-numeric / overflowing PUID/PGID rejected cleanly
    for bad_uid, bad_gid in [("01000", "1000"), ("1000", "0100"), ("abc", "1000"), ("9999999999", "1000")]:
        p_bad, _ = run_ep({"MOCK_UID": "0", "PUID": bad_uid, "PGID": bad_gid})
        assert p_bad.returncode == 1
        assert "ERROR:" in p_bad.stderr

    # 4. PUID=0, PGID=0 runs command directly without gosu; PUID=0, PGID=100 drops group via gosu 0:100
    p_root0, log_root0 = run_ep({"MOCK_UID": "0", "PUID": "0", "PGID": "0"}, cmd=["true"])
    assert p_root0.returncode == 0
    assert "gosu " not in log_root0

    p_root_g, log_root_g = run_ep({"MOCK_UID": "0", "PUID": "0", "PGID": "100"})
    assert p_root_g.returncode == 0
    assert "gosu 0:100 -- uvicorn app.main:app_factory" in log_root_g

    # 5. Non-writable dir healed by chmod u+rwx succeeds; permanently non-writable fails loudly
    p_heal, log_heal = run_ep({"MOCK_UID": "0", "MOCK_WRITABLE": "0", "MOCK_CHMOD_HEALS": "1"})
    assert p_heal.returncode == 0
    assert "chmod u+rwx " in log_heal

    p_fail, _ = run_ep({"MOCK_UID": "0", "MOCK_WRITABLE": "0", "MOCK_CHMOD_HEALS": "0"})
    assert p_fail.returncode == 1
    assert "not writable" in p_fail.stderr

    # 6. Explicit non-root start skips chown/gosu and executes directly (with fallback HOME if unwritable)
    p_nonroot, log_nonroot = run_ep(
        {"MOCK_UID": "1000", "MOCK_GID": "1000", "HOME": "/nonexistent-home-path"},
        cmd=["sh", "-c", 'echo "DIRECT_HOME=$HOME"'],
    )
    assert p_nonroot.returncode == 0
    assert "gosu " not in log_nonroot
    assert "chown " not in log_nonroot
    assert "DIRECT_HOME=/tmp" in p_nonroot.stdout
