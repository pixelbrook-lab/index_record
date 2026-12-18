"""Portable copies of one item. No scripts, tracking pixels, API paths or NAS credentials."""

from __future__ import annotations

import base64
import hashlib
import html
import re
from datetime import datetime
from pathlib import Path
from urllib.parse import parse_qsl, urlencode, urlsplit, urlunsplit

from app.security import safe_media_path, sanitize_external_url
from app.services.content_render import (
    html_to_plain_text,
    render_safe_html,
    url_match_candidates,
)
from app.services.library_index import BAD_PARAM

SAFE_TYPES = {"jpg": "jpeg", "jpeg": "jpeg", "png": "png", "webp": "webp", "gif": "gif", "avif": "avif"}
MAX_PAGE = 96 * 1024 * 1024
STYLE = """
*{box-sizing:border-box}body{margin:0 auto;padding:6vw 6vw 10vw;color:#232d3b;background:#fbfaf7;
max-width:900px;font:17px/1.9 system-ui,sans-serif;overflow-wrap:anywhere}
article{padding:1.5em 0;border-bottom:1px solid #d5dce2}h1,h2,h3{line-height:1.45}
h1{font:700 1.8em/1.5 Georgia,'Songti SC',serif;margin:.4em 0}h2{font-size:1.2em}
a{color:#315f9c}img{display:block;max-width:100%;height:auto;margin:1em auto;border-radius:6px}
small,header{color:#657184;font-size:14px}blockquote{border-left:3px solid #ac8540;margin:1em 0;padding:0 1em}
pre,code{white-space:pre-wrap;background:#eef1f4}pre{padding:1em}table{border-collapse:collapse}
td,th{border:1px solid #ccc;padding:4px}em.missing{color:#966823;font-size:.9em}
@media print{body{background:white;padding:0}img,blockquote{break-inside:avoid}}
"""


def clean_link(raw: str) -> str:
    if not sanitize_external_url(raw):
        return ""
    try:
        u = urlsplit(raw)
        if not u.hostname or u.username is not None or "\\" in raw or "/api/v1/" in u.path:
            return ""
        query = urlencode(
            [
                (k, v)
                for k, v in parse_qsl(u.query)
                if not BAD_PARAM.search(k)
                and k.lower() in {"id", "aid", "bvid", "p", "tid", "pid", "page", "v", "mid", "status_id"}
            ]
        )
        return urlunsplit((u.scheme, u.netloc, u.path, query, ""))
    except ValueError:
        return ""


def permalink(record):
    if record["platform"] == "zhihu":
        key = record["platform_id"]
        if re.fullmatch(r"zhihu_answer_\d+", key):
            answer = key.split("_")[-1]
            parent = record["parent_id"]
            if re.fullmatch(r"zhihu_question_\d+", parent):
                return "https://www.zhihu.com/question/" + parent.split("_")[-1] + "/answer/" + answer
            return "https://www.zhihu.com/answer/" + answer
        if re.fullmatch(r"zhihu_article_\d+", key):
            return "https://zhuanlan.zhihu.com/p/" + key.split("_")[-1]
    return clean_link(record["source_url"])


def _render(c, paths, r, include_images, allowance):
    media = list(
        c.execute(
            """SELECT m.url,m.sha256,m.ext,m.status FROM src.record_media rm
                   JOIN src.media_map m ON m.id=rm.media_id WHERE rm.record_id=? ORDER BY rm.position""",
            (r["id"],),
        )
    )
    by_url = {s: m for m in media for s in url_match_candidates(m["url"])}
    by_hash = {m["sha256"]: m for m in media if m["sha256"]}
    seen = set()

    def image_tag(m):
        if not include_images:
            return ""
        if not m or m["status"] != "DONE" or m["ext"] not in SAFE_TYPES:
            return '<em class="missing">[配图尚未归档]</em>'
        sha = m["sha256"]
        seen.add(sha)
        path = safe_media_path(paths.media_orig_dir, sha, m["ext"])
        if not path.is_file():
            return '<em class="missing">[本地配图缺失]</em>'
        if 4 * ((path.stat().st_size + 2) // 3) > allowance[0]:
            raise ValueError("单文件超过 96 MiB，请关闭配图或取消附带评论后重试")
        raw = path.read_bytes()
        if hashlib.sha256(raw).hexdigest() != sha:
            return '<em class="missing">[配图校验未通过]</em>'
        if not raw.startswith((b"\x89PNG", b"\xff\xd8\xff", b"GIF8", b"RIFF")) and raw[4:8] != b"ftyp":
            return '<em class="missing">[配图格式不受支持]</em>'
        data = base64.b64encode(raw).decode("ascii")
        allowance[0] -= len(data)
        return f'<img alt="归档配图" src="data:image/{SAFE_TYPES[m["ext"]]};base64,{data}">'

    def image_src(url):
        item = by_url.get(url)
        if item and item["sha256"]:
            return "/api/v1/media/" + item["sha256"]
        return "/api/v1/media/absent"

    body = render_safe_html(r["content"], r["content_format"], image_url_rewriter=image_src)

    def replace_img(match):
        found = re.search(r'\bsrc="/api/v1/media/([a-f0-9]{64})"', match[0])
        return image_tag(by_hash.get(found[1]) if found else None)

    def replace_link(match):
        clean = clean_link(html.unescape(match[1]))
        return ' href="' + html.escape(clean, quote=True) + '"' if clean else ""

    body = re.sub(r'\s+href="([^"]*)"', replace_link, body)
    body = re.sub(r"<img\b[^>]*>", replace_img, body)
    if include_images:
        for m in media:
            if m["sha256"] and m["sha256"] not in seen:
                body += image_tag(m)
    return body


def write_page(c, paths, ids, target: Path, *, images: bool, markdown: bool) -> str:
    title = ""
    budget = [MAX_PAGE]
    with target.open("w", encoding="utf8", newline="\n") as f:
        for i, rid in enumerate(ids):
            row = c.execute("SELECT * FROM src.records WHERE id=?", (rid,)).fetchone()
            if not row:
                raise ValueError("记录不存在")
            r = dict(row)
            name = (r["title"] or r["author_name"] or "小茵摘录").strip()
            if not i:
                title = name[:90]
                if not markdown:
                    f.write(
                        '<!doctype html><html lang="zh-CN"><meta charset="utf-8">'
                        '<meta name="viewport" content="width=device-width,initial-scale=1">'
                        "<meta http-equiv=\"Content-Security-Policy\" content=\"default-src 'none'; img-src data:; style-src 'unsafe-inline'; base-uri 'none'\">"
                        '<meta name="referrer" content="no-referrer"><title>' + html.escape(title) + "</title>"
                        "<style>" + STYLE + "</style><body><header>小茵摘录 · 离线阅读</header>"
                    )
            url = permalink(r)
            stamp = ""
            if r["publish_time"] and 0 < r["publish_time"] < 253402214400000:
                stamp = datetime.fromtimestamp(r["publish_time"] / 1000).strftime("%Y-%m-%d")
            meta = " · ".join(filter(None, [r["platform"], r["author_name"], stamp]))
            if markdown:
                content = r["content"]
                if r["content_format"] == "html":
                    content = html_to_plain_text(content)
                content = re.sub(r'https?://[^\s<>")]+', lambda m: clean_link(m[0]), content)
                content = re.sub(
                    r"(?is)<(?:script|iframe|object|style)\b.*?</(?:script|iframe|object|style)>", "", content
                )
                f.write(("# " if i == 0 else "## ") + name.replace("\n", " ") + "\n\n" + meta + "\n\n")
                if url:
                    f.write("[原文](<" + url + ">)\n\n")
                f.write(content.strip() + "\n\n---\n\n")
            else:
                h = "h1" if not i else "h2"
                f.write(f"<article><{h}>" + html.escape(name) + f"</{h}><small>" + html.escape(meta))
                if url:
                    f.write(' · <a rel="noreferrer noopener" href="' + html.escape(url) + '">原文</a>')
                f.write("</small>" + _render(c, paths, r, images, budget) + "</article>")
            if f.tell() > MAX_PAGE:
                raise ValueError("文件超过 96 MiB，请减少导出内容")
        if not markdown:
            f.write("</body></html>")
    return re.sub(r'[\x00-\x1f\\/:*?"<>|]+', "_", title).strip(". ")[:60] or "小茵摘录"
