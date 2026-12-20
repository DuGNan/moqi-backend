"""复用三套历史材料。词法、模拟向量、工具调用各自保留证据范围。"""

import hashlib
import json

from rag_eval import PLAN_SHA256, fixtures, measure, require, summarize
from score import probe_index
from trace import frozen_ranking


def _match_record(key, record, trace, case, probe):
    require(trace["probe"] == record["probe"] == key and record["at"] == probe["at"]
            and record["work"] == case["work"] and trace["route"] == record["route"], "试次错配")
    require(record["status"] == "collected" and not record.get("stateViolations"), "采集异常或状态越界")
    if record["turns"] or record["route"] == "plan":
        ids = [t["taskId"] for t in record["turns"] or [record]]
        require(len(ids) == len(set(ids)) and ids == [e["taskId"] for e in trace["evidence"]], "任务不一致")
    else:
        generations = [record] + ([record["followUp"]] if "followUp" in record else [])
        require([g["generationId"] for g in generations] ==
                [e["generationId"] for e in trace["evidence"]], "生成记录不一致")


def _verify_originals(session, parents, bindings):
    """#208 逐题采集后另存汇总副本，两处都须与已冻结的来源清单一致。"""
    from archive_checks import check_trials, verified

    groups = {}
    for key in parents:
        groups.setdefault(key.split(".")[0], []).append(key)
    for case, keys in groups.items():
        check_trials(session / case / "run", session / case / "traces", keys)
    for key, hashes in parents.items():
        case = key.split(".")[0]
        require(hashes["source"] == f"{case}/run/{key}.json", "采集路径错配")
        directory = session / case
        verified(directory / f"run/{key}.json", hashes["record"])
        verified(directory / f"traces/{key}.trace.json", hashes["trace"])
        manifest = verified(directory / "run/manifest.json", hashes["manifest"])
        original = verified(directory / "mapping.json", hashes["mapping"])
        require(manifest["mappingSha256"] == hashes["mapping"]
                and original["probes"][key] == bindings[key], "原始映射错配")


def _score_scope(scope, evidence, annotation, links, record):
    """静态检索和依据利用按指定轮次，任务和断言仍按 #207 整个探针统计。"""
    turn = scope["staticTurn"]
    require(len(evidence) == scope["turns"] and 1 <= turn <= len(evidence), "计分轮次不符")
    for i, item in enumerate(evidence, 1):
        if record["turns"]:
            require(item["turn"] == record["turns"][i-1]["turn"] == i, "对话轮次错位")
    if scope["turns"] > 1:
        # 两个多轮归档的 modelInput 均由完整命中材料标注，核对本轮来源，避免上一轮代填。
        def source_keys(rows):
            return [(m["sourceType"], m["sourceId"], sorted(m["sourceIds"])) for m in rows]
        require(source_keys(annotation["modelInput"]) ==
                source_keys(evidence[turn-1]["matchedExactSourceTexts"]), "静态计分轮次的入模来源错配")
    claims = annotation["finalClaims"]
    require(all(type(i) is int and 0 <= i < len(claims) and claims[i].get("turn") == turn
                for refs in links.values() for i in refs), "引用不属于静态计分轮次")
    inheritance = None
    if "inheritanceTurn" in scope:
        follow = scope["inheritanceTurn"]
        require(turn < follow <= len(evidence) and record["followUp"]["generationId"]
                == evidence[follow-1]["generationId"], "续写阶段错配")
        adopted = record["adopted"]["contentHash"]
        require(adopted and annotation.get("adoptedHash") == adopted, "采纳版本错配")
        outcome = annotation.get("dynamicDecisionInherited")
        require(outcome is None or type(outcome) is bool, "继承裁决无效")
        inheritance = {"turn": follow, "status": "missing" if outcome is None else
                       "passed" if outcome else "failed", "score": None if outcome is None else [int(outcome), 1]}
    return evidence[turn-1], inheritance


def lexical(data, archive, config, suite):
    from archive_checks import check_records, verified

    base = archive / "issue-208-v2/derived-t02"
    check_records(base / "run", config["records208"])
    check_records(base / "traces", config["traces208"])
    manifest = verified(base / "run/manifest.json", config["manifest208"])
    require(manifest["suiteSha256"] == config["suite"], "历史题库版本不符")
    parents = verified(base / "parent-hashes.json", manifest["perProbeProvenanceSha256"])
    mapping = verified(base / "mapping.json", manifest["mappingSha256"])
    annotations = verified(base / "annotations.json", config["annotations"])
    reviews = data["review208"]
    probes = probe_index(suite)
    require(probes.keys() == parents.keys() == mapping["probes"].keys(), "历史映射不完整")
    _verify_originals(base.parent / "operator/sessions/C-t02", parents, mapping["probes"])
    facts = {f["id"]: f for f in suite["facts"]}
    sources = {s["id"]: s for s in suite["sources"]}
    require(set(probes) == set(annotations) and set(reviews) ==
            {k for k, (case, _) in probes.items() if case["entry"] != "回复检查"}, "缺评或混入检查器")
    require(set(config["scopes208"]) == {k for k in reviews if probes[k][1].get("goldScope")},
            "多轮计分范围未登记")
    rows = []
    for key, links in reviews.items():
        case, probe = probes[key]
        record = verified(base / f"run/{key}.json", parents[key]["record"])
        trace = verified(base / f"traces/{key}.trace.json", parents[key]["trace"])
        _match_record(key, record, trace, case, probe)
        a = annotations[key]
        scope = config["scopes208"].get(key, {"staticTurn": 1, "turns": 1})
        selected, inheritance = _score_scope(scope, trace["evidence"], a, links, record)
        require(selected["rankStatus"] == frozen_ranking(selected)["rankStatus"] == "observed",
                "初次排名缺测")
        hits = selected["retrieval"]["top5"]
        require(len(hits) == len(a["retrieved"]) and all(
            all(hit[f] == label[f] for f in ("rank", "chapterNo", "revisionId", "score"))
            for hit, label in zip(hits, a["retrieved"])), "初次排名与标注不符")
        require(not a.get("hardViolations"), "历史硬越界")

        row = measure(key, case, probe, facts, sources, a["retrieved"], a["modelInput"],
                      used=links, claims=a["finalClaims"], passed=a.get("taskPassed"))
        row["staticTurn"] = scope["staticTurn"]
        row["criticalFactConflict"] = a.get("criticalFactConflict")
        if inheritance is not None:
            row["dynamicInheritance"] = inheritance
        row["citation"] = a.get("citation")
        row["unknownHandled"] = a.get("unknownHandled")
        rows.append(row)
    result = summarize(rows, data["denominators208"])
    result.update(model=manifest["model"], build=manifest["configuration"]["codeSha"],
                  criticalFactConflicts=[r["probe"] for r in rows if r["criticalFactConflict"]],
                  mode="cold-lexical", annotationHash=config["annotations"])
    return result


def hybrid(archive, config):
    from archive_checks import request_evidence, verified

    captures = verified(archive / "issue-224/provider-snapshots.json", config["captures224"])
    rows = []
    require(list(captures) == config["samples224"], "混合检索试次错配")
    for key, capture in captures.items():
        snapshot = frozen_ranking(capture["snapshot"])
        require(snapshot["rankStatus"] == "observed", "混合排序缺测")
        retrieval = snapshot["retrieval"]
        require(retrieval["semantic"]["modelKey"] == "qa:vector", "模拟向量身份变化")
        request, texts = request_evidence(capture.get("request"))
        require(retrieval["strategy"] == "release-passage-hybrid-rrf-v1"
                and len(retrieval["top5"]) == 1, "模拟混合配置或分母错配")
        for p in retrieval["top5"]:
            rows.append({"sample": key, "strategy": retrieval["strategy"], "rank": p["rank"],
                         "characters": len(p["text"]),
                         "request": request, "wholePassage": _shown(p["text"], request, texts),
                         "keySentence": _shown("钥匙在窗台。", request, texts)})
    return {"mode": "mock-vector-and-provider", "rows": rows}


def _shown(needle, request, texts):
    if any(needle in text for text in texts):
        return True
    return False if request["status"] == "complete" else None


def _tool_turn(item, binding, record, sources, limits):
    from archive_checks import request_evidence
    from boundary_archive import audit_tools

    at = record["at"]
    ranking = frozen_ranking(item)
    top = ranking.get("retrieval", {}).get("top5")
    require(item["rankStatus"] == ranking["rankStatus"] == "observed", "初次排名缺测")
    for hit in top:
        require(hit["workId"] == binding["workId"] and hit["chapterNo"] <= at, "初次排名越界")
    trace = item.get("toolTrace", {})
    require(trace.get("status") == "observed" and trace["events"], "工具轨迹缺测")
    entries = trace["events"]
    require(all(e["entry"]["taskId"] == item["taskId"] for e in entries), "工具任务错配")
    scope = entries[0]["entry"]["scope"]
    release = scope["releaseId"]
    # 复用 #234 的 Jackson 内容摘要、父链、版本、预算和作用域校验。
    audited = audit_tools(entries, binding, record, sources, limits, scope)
    require(all(not e["errors"] and e["queryScope"] == "matched" for e in audited), "补查越界")
    require(all(p["releaseId"] == release for p in top), "排名发布不一致")
    request, texts = request_evidence(item.get("compiledRequest"))
    steps = []
    for event, audit in zip(entries, audited):
        entry = event["entry"]
        checks = iter(audit["passages"])
        for step in entry["steps"]:
            require(step["status"] == ("found" if step["evidence"] else "empty"), "补查状态错配")
            step_row = {"stage": entry["stage"], "status": step["status"], "passages": []}
            for p in step["evidence"]:
                require(0 < p["chapterNo"] <= at, "补查越过章节")
                duplicate = any(h["revisionId"] == p["revisionId"] and h["startOffset"] == p["startOffset"]
                                and h["endOffset"] == p["endOffset"] for h in top)
                shown = None
                if entry["stage"] == "DISCUSSION":
                    shown = _shown(p["text"], request, texts)
                step_row["passages"].append({"sameRevisionRange": duplicate, "exactTextInRequest": shown,
                                             "sourceCheck": next(checks)})
            steps.append(step_row)
    return {"initialCount": len(top), "generationRequest": request, "steps": steps}


def tools(root, archive, config, suite):
    from archive_checks import check_trials, verified
    from boundary_archive import tool_profile

    directory = root / "docs/评测/边界专项/v1"
    profile = tool_profile(directory)
    raw = json.dumps(profile, sort_keys=True, separators=(",", ":")).encode()
    require(hashlib.sha256(raw).hexdigest() == config["toolProfileSha256"], "工具档案与预算不符")
    name = "issue-225/finalb"
    frozen = profile["archive"]
    base = archive / name
    manifest = verified(base / "run/manifest.json", config["manifest225"])
    index = verified(base / "trace/index.json", frozen["indexSha256"])
    require(config["manifest225"] == frozen["manifest"] and manifest == index["manifest"]
            and manifest["suiteSha256"] == profile["suite"] == config["suite"], "补查配置错配")
    bindings = verified(base / "mapping.json", manifest["mappingSha256"])["probes"]
    probes = probe_index(suite)
    rows = {}
    trials = [probe + suffix for probe in config["tools"] for suffix in config["trialSuffixes"]]
    require(len(set(trials)) == len(trials) and trials == frozen["probes"]
            and set(trials) == frozen["files"].keys(), "预登记工具试次不符")
    check_trials(base / "run", base / "trace", trials)
    for key in trials:
        hashes = frozen["files"][key]
        trace = verified(base / f"trace/{key}.trace.json", hashes["trace"])
        record = verified(base / f"run/{key}.json", hashes["run"])
        case, probe = probes[key.split(".r")[0]]
        _match_record(key, record, trace, case, probe)
        require(record["turns"] and index["statusByProbe"][key] ==
                [e["status"] for e in trace["evidence"]], "工具观测与索引不一致")
        binding = bindings[key]
        for turn, item in zip(record["turns"], trace["evidence"]):
            require(all(turn["task"][k] == binding[k] for k in ("workId", "chapterId"))
                    and turn["resultMessageId"] == item["resultMessageId"], "工具作品或返回消息错配")
        rows[key] = [_tool_turn(e, binding, record, suite["sources"], profile["limits"])
                     for e in trace["evidence"]]
    return {"mode": "historical-tools", "planned": len(trials), "rows": rows}


def replay(root, *, archive=None):
    try:
        from archive_checks import verified
    except ImportError as exc:
        raise RuntimeError("历史回放需要 #233 和 #234 复审版模块，见 README 的隔离运行说明") from exc

    plan, data = fixtures(root / "docs/评测/RAG专项/v1")
    archive = archive or root / ".local/qa-artifacts"
    config = plan["historical"]
    suite = verified(root / "docs/评测/小说Agent评测用例.v1.json", config["suite"], tracked=True)
    return {"planSha256": PLAN_SHA256, "lexical": lexical(data, archive, config, suite),
            "hybrid": hybrid(archive, config),
            "tools": tools(root, archive, config, suite), "populatedKnowledge": None, "liveEmbedding": None}
