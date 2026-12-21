"""Bilibili OID/RPID and X status relationships, derived from captured evidence only."""

from __future__ import annotations

import re
from collections import defaultdict

from app.services.relations import _canonical_identity_id as canonical
from app.services.relations import _positive, bili_facts

# The source archive retains both tweet and comment captures. Only projection
# rows point at the current readable copy; media and snapshots keep their IDs.
SCHEMA = """
CREATE TABLE IF NOT EXISTS social_nodes (
    id INTEGER PRIMARY KEY, direct TEXT NOT NULL, anchor TEXT NOT NULL,
    chosen INTEGER, parent TEXT NOT NULL DEFAULT '', subject INTEGER NOT NULL DEFAULT 0
);
"""
_X_STATUS = re.compile(r"twitter_(?:tweet|comment|status)_([1-9][0-9]{0,24})")


def social_facts(row, meta):
    """Return owning topic, direct parent, root comment. An anchor is not a direct reply."""
    p, key, parent = row["platform"], row["platform_id"], row["parent_id"]
    if p == "bilibili":
        return bili_facts(key, parent, meta)

    own = canonical(p, key)
    if not _X_STATUS.fullmatch(own) or meta.get("is_retweet") is True:
        return "", "", ""
    conversation = _positive(meta.get("conversation_id"))
    reply = _positive(meta.get("in_reply_to_status_id"))
    direct = "twitter_status_" + reply if reply else canonical(p, parent) if _X_STATUS.fullmatch(parent) else ""
    scope = "twitter_status_" + conversation if conversation else ""
    return scope, direct if own != direct else "", ""


def resolve_social(rows, resolve):
    """Resolve one representative per identity, then project it back onto both roles."""
    if not rows:
        return {}, {}, {}
    groups = defaultdict(list)
    for r in rows.values():
        groups[r["platform"], r["canonical"]].append(r)
    winners, scopes, parents, choices = {}, {}, {}, {}
    for group in groups.values():
        group.sort(key=lambda r: (r["captured"] or 0, r["published"] or 0, r["storage"]), reverse=True)
        winner = group[0]
        rid = winner["id"]
        winners[rid] = winner
        direct = next((r["direct"] for r in group if r["direct"]), "")
        scope = next((r["scope"] for r in group if r["scope"]), "")
        parents[rid] = direct
        scopes[rid] = scope
        choices[rid] = [direct] if direct else []
        if winner["platform"] == "bilibili" and winner["kind"] == "comment":
            choices[rid] += [winner["anchor"], scope]
    graph = resolve(winners.values(), choices, scopes)
    social, membership = {}, {}
    for rid in sorted(winners, key=lambda k: graph[k][2]):
        row = winners[rid]
        key, kind, p = row["canonical"], row["kind"], row["platform"]
        scope, direct, anchor = scopes[rid], parents[rid], row["anchor"]
        par = graph[rid][1]
        subject = False
        if p == "twitter":
            subject = bool(not direct and ((not scope and kind == "tweet") or scope == key))
            # A declared conversation cannot borrow a different known
            # original, even through unscoped intermediate statuses.
            if (
                par and scope and membership[par][0] != scope
                and (social[graph[par][0]][2] or membership[par][0] != membership[par][1])
            ):
                par = None
            if par:
                topic, branch, partial = membership[par]
                topic = scope or topic
            else:
                topic, branch, partial = scope or key, key, not subject
        else:
            subject = kind in ("video", "opus") and scope == key
            topic = scope or key
            if par and anchor and membership[par][1] not in (anchor, topic):
                # Invalid cross-branch evidence. Preserve the explicit root RPID
                # as a directory key without attributing a reply to a stranger.
                par = None
            branch = anchor or (membership[par][1] if par and membership[par][1] != topic else key)
            partial = not subject and (not par or direct != winners[par]["canonical"] or membership[par][2])
        graph[rid] = (graph[par][0], par, graph[par][2] + 1) if par else (rid, None, 0)
        membership[rid] = topic, branch, int(partial)
        social[rid] = rid, direct, int(subject)

    for group in groups.values():
        winner = group[0]["id"]
        for hidden in group[1:]:
            rid = hidden["id"]
            graph[rid] = graph[winner][0], None, graph[winner][2]
            membership[rid] = membership[winner]
            social[rid] = social[winner]
    return graph, membership, social
