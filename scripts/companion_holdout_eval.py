"""Offline holdout evaluator for Echo-Dots backlog latency, cross-batch grouping, mute, and noise non-suppression."""
from collections import defaultdict
import math


MAX_BATCH = 12
MAX_ITEM_RETRIES = 3

NOISE_TOKENS = {"哈哈哈", "66666", "😂😂", "来了来了", "已收藏", "学会了，三连了"}


def is_substantive(text):
    stripped = (text or "").strip()
    return bool(stripped) and stripped not in NOISE_TOKENS


def simulate_backlog_and_grouping(arrivals, classifier_fn, *, batch_size=MAX_BATCH):
    """Simulate MysqlCompanionChecks + MysqlCompanionInbox behavior over multi-round arrivals.

    Each arrival item: dict(id, round, source, viewer, text, topic, signal='NORMAL', poison=False, muted_topic=False)
    classifier_fn(batch, history) -> (groups, skip_ids) or raises ValueError for model format error.
    """
    pending = []
    isolated = []
    retry_counts = defaultdict(int)
    exhausted = set()
    history = {}          # finding_id -> topic/title
    topic_to_finding = {} # oracle tracking for cross-batch consistency
    findings_evidence = defaultdict(lambda: {"comment": set(), "danmaku": set(), "strong_comment": set(), "strong_danmaku": set()})
    muted_findings = set()

    fresh_wait_rounds = []
    format_errors = 0
    service_failures = 0
    round_logs = []

    max_arrival_round = max((item["round"] for item in arrivals), default=0)
    by_round = defaultdict(list)
    for item in arrivals:
        by_round[item["round"]].append(item)

    current_round = 0
    while current_round <= max_arrival_round or pending or isolated:
        current_round += 1
        if current_round > max_arrival_round + 50:
            break
        for item in by_round.get(current_round, []):
            if is_substantive(item["text"]):
                pending.append(item)

        batch = []
        if pending:
            # 50/50 comment/danmaku reservation, then lend unused slots in arrival order
            half = batch_size // 2
            chosen_ids = set()
            for src in ("comment", "danmaku"):
                count = 0
                for item in pending:
                    if item["source"] == src and item["id"] not in chosen_ids and count < half:
                        batch.append(item)
                        chosen_ids.add(item["id"])
                        count += 1
            for item in pending:
                if len(batch) >= batch_size:
                    break
                if item["id"] not in chosen_ids:
                    batch.append(item)
                    chosen_ids.add(item["id"])
            pending = [i for i in pending if i["id"] not in chosen_ids]
        elif isolated:
            batch = [isolated.pop(0)]

        if not batch:
            continue

        try:
            groups, _skip = classifier_fn(batch, dict(history))
        except ValueError:
            format_errors += 1
            if len(batch) == 1:
                only = batch[0]
                retry_counts[only["id"]] += 1
                if retry_counts[only["id"]] >= MAX_ITEM_RETRIES:
                    exhausted.add(only["id"])
                else:
                    isolated.append(only)
            else:
                isolated.extend(batch)
            round_logs.append({"round": current_round, "outcome": "FORMAT_ERROR", "batch": len(batch)})
            continue

        for item in batch:
            fresh_wait_rounds.append(current_round - item["round"])

        id_map = {item["id"]: item for item in batch}
        for group in groups:
            fid = group["prior"]
            if fid is None:
                fid = f"F{len(history) + 1}"
                history[fid] = group["title"]
            for iid in group["ids"]:
                item = id_map[iid]
                if item.get("topic"):
                    topic_to_finding.setdefault(item["topic"], set()).add(fid)
                ev = findings_evidence[fid]
                ev[item["source"]].add(item["viewer"])
                if group.get("signal", "NORMAL") in ("NORMAL", "CODE_ERROR"):
                    ev["strong_" + item["source"]].add(item["viewer"])
                if item.get("mute_after"):
                    muted_findings.add(fid)

        outcome = "MORE" if (pending or isolated) else "DONE"
        round_logs.append({"round": current_round, "outcome": outcome, "batch": len(batch)})

    # Compute per-finding eligibility (respecting mute, strong >= 3 & strong*10 >= audience)
    comment_audience = {i["viewer"] for i in arrivals if i["source"] == "comment" and is_substantive(i["text"])}
    danmaku_audience = {i["viewer"] for i in arrivals if i["source"] == "danmaku" and is_substantive(i["text"])}

    notifications = {}
    for fid, ev in findings_evidence.items():
        if fid in muted_findings:
            notifications[fid] = "MUTED"
            continue
        c_strong = len(ev["strong_comment"])
        d_strong = len(ev["strong_danmaku"])
        c_qual = c_strong >= 3 and c_strong * 10 >= max(1, len(comment_audience))
        d_qual = d_strong >= 3 and d_strong * 10 >= max(1, len(danmaku_audience))
        notifications[fid] = "NOTIFY" if (c_qual or d_qual) else "SILENT"

    sorted_waits = sorted(fresh_wait_rounds)
    p95 = sorted_waits[math.ceil(0.95 * len(sorted_waits)) - 1] if sorted_waits else 0
    return {
        "max_fresh_wait_rounds": max(sorted_waits, default=0),
        "p95_fresh_wait_rounds": p95,
        "format_errors": format_errors,
        "service_failures": service_failures,
        "exhausted_ids": sorted(exhausted),
        "retry_counts": dict(retry_counts),
        "topic_finding_sets": {k: sorted(v) for k, v in topic_to_finding.items()},
        "notifications": notifications,
        "muted_findings": sorted(muted_findings),
        "rounds": len(round_logs),
    }
