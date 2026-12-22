"""Bounded views of a personal archive. No HTTP requests, rendering, or visit writes."""

from __future__ import annotations

import hashlib
import ipaddress
import json
import re
from datetime import datetime
from urllib.parse import parse_qsl, urlencode, urlsplit, urlunsplit

from app.api.discussion import topic_detail
from app.reader_models import ZONE
from app.security import safe_media_path, sanitize_external_url
from app.services.archive_history import read_history, visibility
from app.services.relations import record_for_identity


class ReaderError(Exception):
    """Safe, user-facing tool error."""


# Expose neither signed media links nor HTML in tool output. Preserve plain source links.
_URI = re.compile(
    r"data:[a-z0-9.+_-]+/[a-z0-9.+_-]+[^\s<>]*|https?://[^\s<>\"'，。！？]{1,}",
    re.IGNORECASE,
)
_IMAGE = re.compile(
    r"\.(?:webp|avif|png|jpe?g|gif|svg|heif|heic|bmp|ico)$", re.IGNORECASE
)
_SECRET = re.compile(r"(?i)\b(?:irread_|irnas_|ird_|github_pat_|ghp_)[a-z0-9_-]{15,}")
_BIDI = re.compile(r"[\x00-\x08\x0b-\x1f\x7f\u202a-\u202e\u2066-\u2069]")


def source(value):
    if not value or len(value) > 2048 or not sanitize_external_url(value):
        return None
    try:
        u = urlsplit(value)
        host = (u.hostname or "").lower()
        if (
            not host
            or u.username is not None
            or u.password is not None
            or u.scheme not in ("https", "http")
        ):
            return None
        if (
            _IMAGE.search(u.path)
            or _SECRET.search(u.path)
            or "\\" in value
            or host.endswith((".local", ".lan"))
        ):
            return None
        try:
            if not ipaddress.ip_address(host).is_global:
                return None
        except ValueError:
            if "." not in host:
                return None
        params = [
            (k, v)
            for k, v in parse_qsl(u.query)
            if k
            in (
                "id",
                "p",
                "pid",
                "tid",
                "ptid",
                "page",
                "mid",
                "bvid",
                "aid",
                "v",
                "mod",
                "goto",
                "status_id",
                "kz",
            )
            and re.fullmatch(r"[\w-]{1,64}", v)
            and not _SECRET.search(v)
        ]
        return urlunsplit((u.scheme, u.netloc, u.path, urlencode(params), ""))
    except (ValueError, UnicodeError):
        return None


def clean(s, n=220):
    raw = str(s or "")

    def rewrite(m):
        url = m[0]
        if url.lower().startswith("data:"):
            return "[内嵌数据已省略]"
        return source(url) or "[链接已省略]"

    clipped = _SECRET.sub("[凭证已省略]", _URI.sub(rewrite, _BIDI.sub("", raw)))
    return clipped if len(clipped) <= n else clipped[:n] + "…"


def section(s, arg):
    # Offsets refer to the stable text after link sanitization, including newlines.
    text = clean(s, len(s or "") + 4096)
    start = arg.offset
    if start > len(text):
        raise ReaderError("起点超过正文长度。请从 offset=0 开始。")
    end = min(len(text), start + arg.length)
    if end < len(text):
        split = text.rfind("\n", start + arg.length // 2, end)
        if split >= 0:
            end = split + 1
    return {
        "text": text[start:end],
        "offset": start,
        "next_offset": end if end < len(text) else None,
        "characters": len(text),
    }


def stamp(value):
    if not value:
        return None
    try:
        return datetime.fromtimestamp(value / 1000, ZONE).isoformat(timespec="seconds")
    except (TypeError, ValueError, OSError, OverflowError):
        return None


def page(items, total, arg):
    return {
        "items": items,
        "total": total,
        "page": arg.page,
        "size": arg.size,
        "next_page": arg.page + 1 if (arg.page + 1) * arg.size < total else None,
    }


def ref(platform, platform_id, *, topic=None, origin=""):
    info = {"platform": platform, "platform_id": platform_id}
    if topic:
        info["topic_id"] = topic
    if origin and platform in (
        "stage1st",
        "nga",
        "tieba",
        "zhihu",
        "bilibili",
        "twitter",
    ):
        info["archive_link"] = (
            origin
            + "/#discussion?"
            + urlencode({"platform": platform, "platformId": platform_id})
        )
    return info


def record(c, arg):
    row = record_for_identity(c, arg.platform, arg.platform_id)
    if not row:
        raise ReaderError(
            "未找到这条归档。请使用 search 给出的 platform 和 platform_id，或用 search_history 查旧版。"
        )
    return row


def read(c, arg, origin):
    row = record(c, arg)
    state = visibility(row["platform"], row["content"], row["extra_metadata"])
    body = row["plain_text"] or ""
    out = dict(
        **ref(row["platform"], row["platform_id"], origin=origin),
        title=clean(row["title"], 320),
        author=clean(row["author_name"], 96),
        record_type=row["record_type"],
        source_url=source(row["source_url"]),
        collected_at=stamp(row["capture_time"]),
        published_at=stamp(row["publish_time"]),
        parent_id=row["parent_id"] or None,
        image_count=row["image_count"],
        visibility=state,
        **section(body, arg),
    )
    if state != "visible":
        out["notice"] = (
            "原站标记不可见。此处是已归档内容，不代表当前原站状态。用 history 查看版本。"
        )
    if not body.strip() and row["image_count"]:
        out["notice"] = "此记录没有可读正文。用 ocr 按图片序号读取已识别文字。"
        previews = c.execute(
            """SELECT substr(m.ocr_text,1,240) FROM record_media rm JOIN media_map m ON m.id=rm.media_id
               WHERE rm.record_id=? AND m.status='DONE' AND m.ocr_status='DONE' AND m.ocr_text!=''
               ORDER BY rm.position,m.id LIMIT 2""",
            (row["id"],),
        )
        out["ocr_previews"] = [clean(v[0]) for v in previews]
    if arg.platform == "zhihu" and row["record_type"] == "answer":
        try:
            level = json.loads(row["extra_metadata"] or "{}").get("zhihu_body")
        except (ValueError, AttributeError, TypeError):
            level = None
        out["body_kind"] = (
            level if level in ("body", "partial", "excerpt") else "unknown"
        )
    return out


def ocr(c, arg):
    row = record(c, arg)
    args = (row["id"], arg.size, arg.image - 1)
    count = c.execute(
        "SELECT count(*) FROM record_media WHERE record_id=?", (row["id"],)
    ).fetchone()[0]
    rows = c.execute(
        """SELECT m.status,m.ocr_status,m.ocr_text,m.width,m.height
           FROM record_media rm JOIN media_map m ON m.id=rm.media_id
           WHERE rm.record_id=? ORDER BY rm.position,m.id LIMIT ? OFFSET ?""",
        args,
    ).fetchall()
    items = []
    for i, item in enumerate(rows, arg.image):
        data = {
            "image": i,
            "media_status": item["status"],
            "ocr_status": item["ocr_status"],
            "width": item["width"],
            "height": item["height"],
        }
        if item["status"] == "DONE" and item["ocr_status"] == "DONE":
            data.update(
                section(
                    item["ocr_text"],
                    arg if i == arg.image else arg.model_copy(update={"offset": 0}),
                )
            )
        items.append(data)
    following = arg.image + len(items)
    return dict(
        **ref(arg.platform, arg.platform_id),
        items=items,
        image_count=count,
        next_image=following if following <= count else None,
    )


def image(c, arg, paths):
    row = record(c, arg)
    entry = c.execute(
        """SELECT m.sha256,m.ext,m.status FROM record_media rm
            JOIN media_map m ON m.id=rm.media_id WHERE rm.record_id=?
            ORDER BY rm.position,m.id LIMIT 1 OFFSET ?""",
        (row["id"], arg.image - 1),
    ).fetchone()
    if not entry or entry["status"] != "DONE":
        raise ReaderError("这张图片没有可用的归档原件。")
    mime = {
        "jpg": "image/jpeg",
        "jpeg": "image/jpeg",
        "gif": "image/gif",
        "webp": "image/webp",
        "png": "image/png",
    }.get(entry["ext"])
    if not mime:
        raise ReaderError("原件格式不支持通过 MCP 展示。")
    path = safe_media_path(paths.media_orig_dir, entry["sha256"], entry["ext"])
    limit = 4 * 1024 * 1024
    if not path.is_file() or path.stat().st_size > limit:
        raise ReaderError("原件缺失或超过 4 MiB。请在阅览室查看。")
    with path.open("rb") as f:
        content = f.read(limit + 1)
    if len(content) > limit or hashlib.sha256(content).hexdigest() != entry["sha256"]:
        raise ReaderError("原件未通过一致性检查。")
    return mime, content


def discussion(services, arg, origin):
    data = topic_detail(
        container=services,
        platform=arg.platform,
        platform_id=arg.platform_id,
        view=arg.view,
        page=arg.page,
        size=arg.size,
        brief=True,
        render_target=False,
        query=arg.query or "",
        author_id=arg.author_id or "",
        sort=arg.sort,
        floor=arg.floor,
        locate=arg.locate or "",
        since=arg.since_ms,
    )

    def node(v):
        if not v:
            return None
        return dict(
            **ref(v["platform"], v["platformId"], origin=origin),
            title=clean(v.get("title"), 150),
            state=v.get("state"),
            floor=v.get("floor"),
            author=clean(v.get("authorName"), 64),
            excerpt=clean(v.get("excerpt")),
            collected_at=stamp(v.get("captureTime")),
            parent_id=v.get("parentId"),
            references=(v.get("referenceIds") or [])[:10],
            backlink_count=v.get("backlinkCount"),
            reply_count=v.get("replyCount"),
        )

    topic = data["topic"]
    return dict(
        topic=ref(topic["platform"], topic["platformId"], origin=origin),
        title=clean(topic["title"]),
        root_stored=bool(topic["record"]),
        partial=data["partial"],
        focus=node(data["target"]),
        ancestors=[node(v) for v in data["ancestors"][-6:]],
        ancestors_truncated=len(data["ancestors"]) > 6,
        branch=node(data["branch"]),
        previous_id=data["previousId"],
        next_id=data["nextId"],
        **page(
            [node(v) for v in data["items"]],
            data["total"],
            arg.model_copy(update={"page": data["page"]}),
        ),
    )


def _changes(a, b):
    """Linear common prefix/suffix. Avoid unbounded quadratic diffs for very long posts."""
    n = min(len(a), len(b))
    start = 0
    while start < n and a[start] == b[start]:
        start += 1
    stop = 0
    while stop < n - start and a[-1 - stop] == b[-1 - stop]:
        stop += 1
    x = a[start : len(a) - stop]
    y = b[start : len(b) - stop]
    return {
        "offset": start,
        "before": clean(x, 1500),
        "after": clean(y, 1500),
        "before_length": len(x),
        "after_length": len(y),
        "truncated": max(len(x), len(y)) > 1500,
    }


def history(c, arg):
    def get(version):
        result = read_history(
            c,
            arg.platform,
            arg.platform_id,
            version=version,
            page=arg.page,
            size=arg.size,
            include_images=False,
        )
        if not result:
            raise ReaderError("未找到该内容或版本。请先列出可用的归档版本。")
        return result

    def item(v):
        return {
            "version": v["version"],
            "visibility": v["status"],
            "first_seen": stamp(v["capturedAt"]),
            "last_seen": stamp(v["lastSeenAt"]),
            "observations": v["observations"],
            "title": clean(v["title"]),
            "preview": clean(v["preview"]),
            "image_count": v["imageCount"],
            "stored_count": v["storedCount"],
            "floor": v["floor"],
            "references": v["references"][:10],
        }

    data = get(arg.version)
    out = dict(
        **ref(arg.platform, arg.platform_id),
        visibility=data["status"],
        complete=data["complete"],
        last_readable_version=data.get("lastReadableVersion"),
        total=data["total"],
    )
    if arg.version is None:
        out.update(page([item(v) for v in data["items"]], data["total"], arg))
    else:
        v = data["items"][0]
        if arg.compare_to is None:
            out.update(item=item(v), **section(v.get("body", ""), arg))
        else:
            other = get(arg.compare_to)
            z = other["items"][0]
            out.update(
                before=item(v),
                after=item(z),
                complete=data["complete"] and other["complete"],
                changed_span=_changes(v.get("body", ""), z.get("body", "")),
                note="差异为首尾共同文本之间的范围。版本变化也可能来自摘要补全、格式或可见状态变化。",
            )
    return out
