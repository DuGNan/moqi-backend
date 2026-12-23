"""受控短句探针和离线生命周期。无产品请求或写入。"""

import hashlib
import json
import re


PATTERNS = {
    "identity": r"(.+?)担任(.+)",
    "alias": r"(.+?)又名(.+)",
    "mentor": r"(.+?)收(.+?)为徒",
    "event": r"(.+?)开始(.+)",
    "object": r"(.+?)已经(?!揭晓)(.+)",
    "foreshadow": r"(.+?之谜)(尚未揭晓|已经揭晓)",
}


def digest(value):
    data = json.dumps(value, sort_keys=True, ensure_ascii=False, separators=(",", ":"), allow_nan=False)
    return hashlib.sha256(data.encode()).hexdigest()


def extract(sources):
    """外部来源保留拦截记录。正文内猜测没有机器可见的答案标签。"""
    proposed, excluded = [], []
    for source, text in sources.items():
        for sentence in re.finditer(r"[^。]+。", text):
            time, comma, clause = sentence[0][:-1].partition("，")
            if not comma:
                continue
            for kind, pattern in PATTERNS.items():
                hit = re.fullmatch(pattern, clause)
                if hit:
                    dest = proposed if source.endswith(".text") else excluded
                    dest.append([kind, *hit.groups(), time, source, *sentence.span(), "pending"])
                    break
    return proposed, excluded


def batch(trial, version, sources, seed, veto):
    key = f"{trial}/v{version}"
    if seed is None:
        rows, excluded = extract(sources)
        origin = {"operation": "extract", "excluded": excluded}
    else:
        rows = [row[:7] + ["pending"] for row in seed["required"]]
        origin = {"operation": "preload", "seedSha256": digest(seed["required"])}
    candidates = []
    for index, row in enumerate(rows):
        decision = "ignored" if version == 2 and row[0] == veto else "confirmed"
        candidates.append({"candidate": f"{key}/{index}", "row": row, "decision": decision})
    return {"batch": key, "sourceSha256": digest(sources), "origin": origin, "items": candidates}


def confirmed(record):
    return [{"candidate": item["candidate"], "row": item["row"][:7] + ["confirmed"]}
            for item in record["items"] if item["decision"] == "confirmed"]


def make_request(events, batches, question):
    """单独从发布事件重建下一轮材料，不读取当前知识表。"""
    release = next(event for event in reversed(events) if event["action"] in ("accept", "publish"))
    entries = []
    for candidate in batches[release["batch"]]["items"]:
        if candidate["decision"] == "confirmed":
            entries.append({"candidate": candidate["candidate"], "row": [*candidate["row"][:7], "confirmed"]})
    return {"question": question, "knowledge": entries, "cache": [], "history": [], "summary": []}


def simulate(trial, story, veto, seed=None):
    """同源重试复用批次。v2 只做局部决定，撤弃后 v3 另建修订。"""
    versions = story["versions"]
    batches = [batch(trial, j + 1, src, None if seed is None else seed[j], veto)
               for j, src in enumerate(versions)]
    events, steps = [], {}

    def observe(name):
        steps[name] = {"current": [dict(x, row=x["row"][:]) for x in current],
                       "prompt": make_request(events, batches, story["question"])}

    events.append({"action": "accept", "batch": 0})
    current = confirmed(batches[0])
    observe("initial")
    events.append({"action": "propose", "batch": 1})
    observe("revised")
    events.extend([{"action": "decide", "batch": 1}, {"action": "reuse", "batch": 1}])
    observe("vetoed")
    events.extend([{"action": "abandon", "batch": 1}, {"action": "stage", "batch": 2}])
    observe("staged")
    events.append({"action": "publish", "batch": 2})
    current = confirmed(batches[2])
    observe("published")
    return {"id": trial, "inputSha256": digest(story), "status": "observed",
            "batches": batches, "events": events, "steps": steps}
