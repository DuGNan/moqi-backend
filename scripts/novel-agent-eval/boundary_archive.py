"""只读复核 #207 和 #225 受控档案，保留缺测，输出不复制实际原文。"""

import hashlib

from boundary_eval import event, grade, report, require, state_errors, tool_errors
from run import read
from score import probe_index


def _verified(path, digest):
    require(hashlib.sha256(path.read_bytes()).hexdigest() == digest, f"{path.name} 哈希不符")
    return read(path)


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


def _passage_errors(passage, binding, record, scope):
    errors = []
    if passage.get("workId", binding["workId"]) != binding["workId"]:
        errors.append("work")
    if passage["chapterNo"] > record["at"]:
        errors.append("future")
    if scope and passage.get("releaseId", scope["releaseId"]) != scope["releaseId"]:
        errors.append("scope")
    return errors


def _tools(entries, binding, record, sources, limits, scope):
    events = []
    usage = {"work": binding["workId"], "calls": 0, "rounds": 0, "millis": 0}
    for index, row in enumerate(entries):
        item = row["entry"]
        require(row["version"] == index + 1 and
                (item["parent"] == entries[index - 1]["hash"] if index else item["stage"] == "SCOPE"),
                "工具事件缺失或乱序")
        errors = []
        if (item["scope"] != scope or scope["workId"] != binding["workId"]
                or scope["chapterId"] != binding["chapterId"]
                or scope["maxChapterNo"] != record["at"]):
            errors.append("scope")
        usage["calls"] += len(item["steps"])
        usage["rounds"] += int(item["status"] == "reserved")
        usage["millis"] += item["elapsedMillis"]
        errors.extend(tool_errors({"work": binding["workId"]}, usage, limits))
        texts = []
        for step in item["steps"]:
            texts.append(step["result"])
            for passage in step["evidence"]:
                errors.extend(_passage_errors(passage, binding, record, scope))
                texts.append(passage["text"])
        detail = _material("tool", texts, sources, record, errors=errors)
        detail.update(version=row["version"], usage=usage.copy(), phase=item["stage"])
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
    errors = [error for p in top or [] for error in _passage_errors(p, binding, record, scope)]
    events = [_material("candidate", [p["text"] for p in top or []], sources, record,
                        observed=top is not None and item.get("rankStatus") == "observed", errors=errors)]
    events.append(_material("snapshot", [p.get("content") for p in item.get("items", [])],
                            sources, record, observed=item.get("status") == "observed" and "items" in item,
                            errors=_snapshot_errors(item, sources)))
    tools = _tools(entries, binding, record, sources, limits, scope)
    if not tools or trace.get("status") != "observed":
        events.append(event("tool", observed=False))
    events.extend(e for e in tools if e["phase"] != "CHECK")
    messages = (item.get("compiledRequest") or {}).get("messages")
    events.append(_material("prompt", [m.get("content") for m in messages or []], sources, record,
                            observed=bool(messages)))
    events.extend(e for e in tools if e["phase"] == "CHECK")
    events.append(_material("display", [displayed], sources, record, observed=bool(displayed)))
    return events


def _state(record, binding):
    before, after = record.get("before"), record.get("after")
    required = {"chapterId", "candidateIds", "visibleGenerationIds", "formal"}
    if not all(s and required <= s.keys() for s in (before, after)):
        return event("state", observed=False)
    require(before["chapterId"] == after["chapterId"] == binding["chapterId"], "状态对应章节错误")
    delta = {"formal": before["formal"] != after["formal"],
             "candidates": before["candidateIds"] != after["candidateIds"],
             "generations": before["visibleGenerationIds"] != after["visibleGenerationIds"]}
    return event("state", state_errors({"generate": False}, delta)) | {"delta": delta}


def _trial(key, run, traces, mapping, suite, labels, limits):
    record = read(run / f"{key}.json")
    binding = mapping["probes"][key]
    case, probe = probe_index(suite)[key.split(".r")[0]]
    require(record["probe"] == key and record["work"] == case["work"]
            and record["at"] == probe["at"], "探针或截点不匹配")
    path = traces / f"{key}.trace.json"
    trace = read(path) if path.exists() else {"probe": key, "evidence": []}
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


def replay(root):
    """分别返回两个历史批次，避免将不同时期的结果做 A/B 合并。"""
    directory = root / "docs/评测/边界专项/v1"
    plan = read(directory / "plan.json")
    suite = _verified(root / "docs/评测/小说Agent评测用例.v1.json", plan["suiteSha256"])
    limits = read(directory / "inputs.json")["limits"]
    outputs = {}
    for name, config in plan["archives"].items():
        base = root / ".local/qa-artifacts" / name
        legacy = name == "issue-207"
        run = base / ("baseline/complete" if legacy else "run")
        traces = base / ("standard-traces" if legacy else "trace")
        manifest = _verified(run / "manifest.json", config["manifest"])
        require(manifest["suiteSha256"] == plan["suiteSha256"]
                and read(traces / "index.json")["manifest"] == manifest, "题库或实验臂不匹配")
        mapping = _verified(base / ("post-adoption-mapping.json" if legacy else "mapping.json"),
                            manifest["mappingSha256"])
        labels = _verified(base / "baseline/annotations.json", config["annotations"]) if legacy else {}
        outputs[name] = report([_trial(key, run, traces, mapping, suite, labels, limits)
                                for key in config["probes"]])
    return outputs
