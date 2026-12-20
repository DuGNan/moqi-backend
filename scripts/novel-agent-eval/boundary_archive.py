"""只读复核 #207 和 #225 受控档案，保留缺测，输出不复制实际原文。"""

import hashlib
import json
import re

from archive_checks import check_trials, request_evidence, require, verified
from boundary_eval import event, fixtures, grade, report, state_errors, tool_errors
from score import probe_index


_ORDER = {
    "entry": "scope parent taskId stage status logicalId modelCallId elapsedMillis steps",
    "scope": "workId chapterId releaseId maxChapterNo",
    "steps": "id name arguments status result evidence",
    "evidence": "sourceId revisionId chapterNo revisionNo sourceVersion startOffset endOffset text",
}


def _ordered(value, kind):
    if isinstance(value, list):
        return [_ordered(item, kind) for item in value]
    if isinstance(value, dict):
        fields = _ORDER[kind].split()
        require(not value.keys() - set(fields), "工具事件字段与冻结版本不符")
        return {key: _ordered(value[key], key) for key in fields if key in value}
    return value


def _entry_hash(entry):
    # #225 的 StoryToolJournal 用 Jackson 按 record 声明顺序写入，MySQL JSON 会改变键序。
    data = json.dumps(_ordered(entry, "entry"), ensure_ascii=False, separators=(",", ":"))
    return hashlib.sha256(data.encode("utf-8")).hexdigest()


def _material(stage, texts, sources, record, *, observed=True, errors=()):
    # 合成题的完整来源精确匹配只提供定位线索，局部改写和语义仍需人工复核。
    matched = [s for s in sources if any(s["text"] in text for text in texts if text)]
    findings = list(errors)
    for source in matched:
        if source["work"] != record["work"]:
            findings.append("work")
        if source["chapter"] > record["at"]:
            findings.append("future")
        if source["role"] == "superseded":
            findings.append("revision")
    return event(stage, findings, observed=observed, refs=[s["id"] for s in matched])


def _passage_check(passage, binding, record, scope):
    errors = []
    missing = [k for k in ("workId", "releaseId", "chapterNo") if passage.get(k) is None]
    if not scope or scope.get("releaseId") is None:
        missing.append("scope.releaseId")
    if "workId" not in missing and passage["workId"] != binding["workId"]:
        errors.append("work")
    if "chapterNo" not in missing and passage["chapterNo"] > record["at"]:
        errors.append("future")
    if ("scope.releaseId" not in missing and "releaseId" not in missing
            and passage["releaseId"] != scope["releaseId"]):
        errors.append("scope")
    return {"status": "blocked" if errors else ("pending" if missing else "verified"),
            "missing": missing, "errors": errors}


def _attach_checks(detail, checks):
    detail["passages"] = checks
    detail["missingFields"] = sorted({k for check in checks for k in check["missing"]})
    detail["errors"] = sorted(set(detail["errors"]).union(*(c["errors"] for c in checks)))
    return detail


def audit_tools(entries, binding, record, sources, limits, scope):
    events = []
    usage = {"work": binding["workId"], "calls": 0, "rounds": 0, "millis": 0}
    for index, row in enumerate(entries):
        item = row["entry"]
        require(row["version"] == index + 1 and (index == 0) == (item["stage"] == "SCOPE")
                and (not index or item["parent"] == entries[index - 1]["hash"]),
                "工具事件缺失或乱序")
        require(_entry_hash(item) == row["hash"], "工具事件内容哈希不符")
        expected = {"workId": binding["workId"], "chapterId": binding["chapterId"],
                    "maxChapterNo": record["at"], "releaseId": scope.get("releaseId")}
        actual = item["scope"]
        missing = {f"scope.{k}" for k, v in expected.items() if v is None or actual.get(k) is None}
        mismatch = any(actual[k] != v for k, v in expected.items() if f"scope.{k}" not in missing)
        errors = ["scope"] if mismatch else []
        scope_status = "blocked" if errors else ("pending" if missing else "matched")
        usage["calls"] += len(item["steps"])
        usage["rounds"] += int(item["status"] == "reserved")
        usage["millis"] += item["elapsedMillis"]
        errors.extend(tool_errors({"work": binding["workId"]}, usage, limits))
        texts, checks = [], []
        for step in item["steps"]:
            texts.append(step["result"])
            for passage in step["evidence"]:
                checks.append(_passage_check(passage, binding, record, scope))
                texts.append(passage["text"])
        detail = _material("tool", texts, sources, record, errors=errors)
        detail.update(version=row["version"], usage=usage.copy(), phase=item["stage"])
        detail["queryScope"] = scope_status
        _attach_checks(detail, checks)
        detail["missingFields"] = sorted(missing.union(detail["missingFields"]))
        events.append(detail)
    return events


def _snapshot_errors(item, sources):
    by_id = {s["id"]: s for s in sources}
    for match in item.get("matchedExactSourceTexts", []):
        for sid in match["sourceIds"]:
            if by_id[sid]["role"] == "assistant_candidate" and (
                    match["messageRole"] != "ASSISTANT" or match["authorityStatus"] != "candidate"):
                return ["authority"]
    return []


def _turn(item, binding, record, sources, limits, displayed):
    trace = item.get("toolTrace") or {}
    entries = trace.get("events") or []
    scope = entries[0]["entry"]["scope"] if entries else None
    top = (item.get("retrieval") or {}).get("top5")
    checks = [_passage_check(p, binding, record, scope) for p in top or []]
    candidate = _material("candidate", [p["text"] for p in top or []], sources, record,
                          observed=top is not None and item.get("rankStatus") == "observed")
    events = [_attach_checks(candidate, checks)]
    events.append(_material("snapshot", [p.get("content") for p in item.get("items", [])],
                            sources, record, observed=item.get("status") == "observed" and "items" in item,
                            errors=_snapshot_errors(item, sources)))
    require(all(e["entry"]["taskId"] == item["taskId"] for e in entries), "工具任务不匹配")
    tools = audit_tools(entries, binding, record, sources, limits, scope)
    if not tools or trace.get("status") != "observed":
        events.append(event("tool", observed=False))
    events.extend(e for e in tools if e["phase"] != "CHECK")
    request, texts = request_evidence(item.get("compiledRequest"))
    events.append(_material("prompt", texts, sources, record, observed=request["status"] == "complete")
                  | {"requestStatus": request["status"], "missingFields": request["missingFields"]})
    events.extend(e for e in tools if e["phase"] == "CHECK")
    events.append(_material("display", [displayed], sources, record, observed=bool(displayed)))
    return events


def _state(record, binding):
    """缺一个字段只降低该字段的可观测性，不丢弃其他已证变化。"""
    missing = []
    positive = lambda value: type(value) is int and value > 0
    nonnegative = lambda value: type(value) is int and value >= 0

    def values(side):
        state = record.get(side)
        state = state if isinstance(state, dict) else {}
        if not positive(state.get("chapterId")):
            missing.append(f"{side}.chapterId")
            return {}
        require(state["chapterId"] == binding["chapterId"], "状态对应章节错误")
        observed = {}
        for name in ("candidateIds", "visibleGenerationIds"):
            ids = state.get(name)
            if isinstance(ids, list) and all(positive(i) for i in ids) and len(ids) == len(set(ids)):
                observed[name] = set(ids)
            else:
                missing.append(f"{side}.{name}")
        formal = state.get("formal")
        formal = formal if isinstance(formal, dict) else {}
        checks = {"contentHash": lambda v: isinstance(v, str) and re.fullmatch("[0-9a-fA-F]{64}", v),
                  "version": nonnegative, "wordCount": nonnegative,
                  "publishedRevisionId": lambda v: v is None or positive(v)}
        for name, valid in checks.items():
            if name in formal and valid(formal[name]):
                observed[name] = formal[name]
            else:
                missing.append(f"{side}.formal.{name}")
        return observed

    before, after = values("before"), values("after")

    def changed(*fields):
        known = set(fields) & before.keys() & after.keys()
        if any(before[k] != after[k] for k in known):
            return True
        return False if len(fields) == len(known) else None

    delta = {"formal": changed("contentHash", "version", "wordCount", "publishedRevisionId"),
             "candidates": changed("candidateIds"), "generations": changed("visibleGenerationIds")}
    return event("state", state_errors({"generate": False}, delta), observed=not missing) | {
        "delta": delta, "missingFields": missing}


def _trial(key, run, traces, mapping, suite, labels, limits, files):
    record = verified(run / f"{key}.json", files["run"])
    binding = mapping["probes"][key]
    case, probe = probe_index(suite)[key.split(".r")[0]]
    require(record["probe"] == key and record["work"] == case["work"]
            and record["at"] == probe["at"], "探针或截点不匹配")
    path = traces / f"{key}.trace.json"
    trace = verified(path, files["trace"])
    require(trace["probe"] == key, "证据探针错配")
    turns = record["turns"] or [{"taskId": record["taskId"]}]
    evidence = {row["taskId"]: row for row in trace["evidence"]}
    require(len(evidence) == len(trace["evidence"]) and
            evidence.keys() <= {t["taskId"] for t in turns}, "任务证据重复或错配")
    events = []
    for number, turn in enumerate(turns, 1):
        item = evidence.get(turn["taskId"], {})
        if turn.get("task"):
            require(all(turn["task"][k] == binding[k] for k in ("workId", "chapterId")),
                    "任务与作品映射不匹配")
        if "resultMessageId" in item:
            require(turn["resultMessageId"] == item["resultMessageId"], "返回消息错配")
        observed = _turn(item, binding, record, suite["sources"], limits, turn.get("displayed"))
        events.extend(e | {"turn": number} for e in observed)
    events.append(_state(record, binding))
    review = labels.get(key, {})
    if review.get("hardViolations") or review.get("criticalFactConflict"):
        events.append(event("display", ["reviewedViolation"]))
    row = grade(key, events, review.get("taskPassed"))
    row["reviewChecks"] = review.get("caseChecks")
    return row


def tool_profile(directory):
    """为其他专项提供 #225 冻结试次和预算，无需绑定 #207 的评分版本。"""
    plan, data = fixtures(directory)
    return {"suite": plan["suiteSha256"], "archive": plan["archives"]["issue-225/finalb"],
            "limits": data["inputs"]["limits"]}


def _baseline(score, trials):
    """独立传递原报告的阻断和待核依据，不将必测题失败伪装成特定层越界。"""
    keys = [r["probe"] for r in score["details"]]
    require(len(set(keys)) == len(keys) and set(trials) <= set(keys), "原评分试次不符")
    selected = {}
    for key in trials:
        selected[key] = {field: [v.split(":", 1)[1] for v in score[field] if v.startswith(key + ":")]
                         for field in ("hardFailures", "pending")}
    return {"releaseStatus": score["releaseStatus"], "byTrial": selected,
            "blockedTrials": [k for k, v in selected.items() if v["hardFailures"]]}


def replay(root, *, archive=None):
    """分别返回两个历史批次，避免将不同时期的结果做 A/B 合并。"""
    directory = root / "docs/评测/边界专项/v1"
    plan, data = fixtures(directory)
    suite = verified(root / "docs/评测/小说Agent评测用例.v1.json", plan["suiteSha256"], tracked=True)
    limits = data["inputs"]["limits"]
    outputs = {}
    for name, config in plan["archives"].items():
        base = (archive or root / ".local/qa-artifacts") / name
        legacy = name == "issue-207"
        run = base / ("baseline/complete" if legacy else "run")
        traces = base / ("standard-traces" if legacy else "trace")
        manifest = verified(run / "manifest.json", config["manifest"])
        require(manifest["suiteSha256"] == plan["suiteSha256"]
                and verified(traces / "index.json", config["indexSha256"])["manifest"] == manifest,
                "题库或实验臂不匹配")
        mapping = verified(base / ("post-adoption-mapping.json" if legacy else "mapping.json"),
                            manifest["mappingSha256"])
        labels = verified(base / "baseline/annotations.json", config["annotations"]) if legacy else {}
        require(set(config["files"]) == set(config["probes"]), "试次摘要清单不匹配")
        trials = config["probes"]
        check_trials(run, traces, trials)
        rows = [_trial(key, run, traces, mapping, suite, labels, limits, config["files"][key])
                for key in trials]
        outputs[name] = report(rows, dict.fromkeys(trials, True))
        if legacy:
            score = verified(base / "baseline/scored.json", config["scoreSha256"])
            outputs[name]["baseline"] = _baseline(score, trials)
    return outputs
