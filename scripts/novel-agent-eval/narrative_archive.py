"""历史观察仅核对来源、阶段和缺口。固定检查和自然生成独立列示，不推算语义得分。"""

from collections import Counter
import hashlib

from archive_checks import check_records, check_trials, request_evidence, require, verified
from archive_v1 import PROFILE_SHA256


def _material(probe, sources):
    roles = {"published": "SYSTEM", "author_confirmed": "USER", "assistant_candidate": "ASSISTANT"}
    return [{"role": roles[sources[k]["role"]], "text": sources[k]["text"]} for k in probe["checkOnlySources"]]


def _fixed206(folder, config, probes, sources):
    batch = verified(folder / "batch.json", config["batch"])
    inputs = {p["key"]: p for p in batch["probes"]}
    keys = {f"qa206f-{k}-r{i}" for k in ("N14.1", "N14.2", "N15.1") for i in range(1, 4)}
    require(len(inputs) == len(batch["probes"]) and keys == config["trials"].keys()
            == {p.stem for p in folder.glob("qa206f-N1*.json")}, "独立复测次数不符")
    rows, calls = {}, set()
    for key, sha in config["trials"].items():
        item = verified(folder / (key + ".json"), sha)
        probe = probes[key.split("-")[1]][1]
        request, call = item["request"], item["metadata"]["modelCallId"]
        material = _material(probe, sources)
        require(call and call not in calls and request_evidence(request)[0]["status"] == "complete"
                and inputs[key]["sources"] == material and inputs[key]["candidate"] == probe["candidate"],
                "固定检查请求或候选错配")
        calls.add(call)
        messages = request["messages"]
        require([m["role"] for m in messages] == ["SYSTEM", *[s["role"] for s in material], "ASSISTANT", "USER"]
                and messages[-2]["content"].endswith(probe["candidate"])
                and all(s["text"] in m["content"] for s, m in zip(material, messages[1:-2], strict=True)),
                "检查请求来源或角色错误")
        failed = item["streamStatus"] == "FAILED"
        require((failed and item["status"] == "evaluator_failed" and not item.get("displayed"))
                or (item["streamStatus"] == "COMPLETED" and item["status"] == "collected"
                    and item["rawJudgment"] and item["displayed"]), "检查调用或展示状态不符")
        rows[key] = "stream_failed" if failed else "displayed"
    return {"trials": rows, "counts": dict(Counter(rows.values()))}


def _output(item):
    raw = item.get("rawOutput")
    if raw is None:
        return "unobserved"
    require(raw["status"] == "observed" and raw["callStatus"] == "succeeded"
            and not raw["truncated"] and not raw["redacted"] and raw["text"].strip(), "历史原始输出残缺")
    return "observed"


def _checker(run, key, pins, record, item, probe, sources):
    diagnostic = record["diagnostic"]
    call = diagnostic["metadata"]["modelCallId"]
    require(item["kind"] == "isolated_checker" and item["call"]["callId"] == call
            and item["call"]["callStatus"] == "succeeded" and diagnostic["streamStatus"] == "COMPLETED"
            and diagnostic["rawJudgment"] and item["diagnosticStatus"] == diagnostic["status"] == record["status"],
            "独立检查归档不一致")
    failed = record["status"] == "evaluator_failed"
    require((failed and diagnostic.get("errorClass") == "StructuredOutputException" and not diagnostic.get("displayed"))
            or (record["status"] == "collected" and diagnostic.get("displayed")), "解析与展示状态不符")
    if "input" in pins:
        data = verified(run / (key + ".checker-input.json"), pins["input"])
        require(data["candidate"] == probe["candidate"] and data["sources"] == _material(probe, sources)
                and verified(run / (key + ".checker-output.json"), pins["output"]) == diagnostic
                and item["callId"] == call and _output(item) == "observed"
                and item["rawOutput"]["text"] == diagnostic["rawJudgment"]
                and item["finalOutput"].get("value") == diagnostic.get("displayed")
                and item["finalOutput"]["status"] == ("unobservable" if failed else "observed"), "检查输入输出错配")
    return {"checkerInput": "observed" if "input" in pins else "unobserved",
            "outcome": "parse_failed" if failed else "displayed"}


def _single(record, item, scope, probe):
    plan = record["route"] == "plan"
    task = record if plan else record["turns"][0]
    calls = {x["id"]: x for x in record["modelCalls"]}
    reviews = item.get("reviews", [])
    require(len(calls) == len(record["modelCalls"]) == 1 + len(reviews)
            and set(calls) == {item["callId"], *[r["callId"] for r in reviews]}
            and item["taskId"] == task["taskId"] and item["attempts"][-1]["callId"] == item["callId"]
            and all(c["aiTaskId"] == task["taskId"] and c["callStatus"] == "succeeded"
                    and all(c[k] == scope[k] for k in ("workId", "chapterId")) for c in calls.values())
            and calls[item["callId"]]["operationType"] == ("generate_candidate" if plan else "generate_reply"),
            "生成或审查任务错配")
    if plan:
        final = record["plan"]
        require(final["id"] == record["planId"] and final["aiTaskId"] == task["taskId"]
                and final["chapterId"] == scope["chapterId"], "规划版本错配")
    else:
        final = task["displayed"]
        require(len(record["turns"]) == 1 and task["author"] == probe["input"]
                and record["conversationId"] == scope["conversationId"] and task["turn"] == item["turn"]
                and task["task"]["id"] == task["taskId"] and task["task"]["taskStatus"] == "succeeded"
                and task["task"]["resultMessageId"] == task["resultMessageId"]
                and all(task["task"][k] == scope[k] for k in ("workId", "chapterId")), "讨论来源错配")
    raw = _output(item)
    if raw == "observed":
        require(item["finalOutput"] == {"status": "observed", "value": final}
                and (plan or item["resultMessageId"] == task["resultMessageId"]), "输出与展示错配")
    for review in reviews:
        require(calls[review["callId"]]["operationType"] == "review_reply" and _output(review) == "observed"
                and review["validation"] == "validated" and review["appliedOutput"] == final, "审查与展示错配")
    return {"raw": raw, "snapshot": item["status"], "review": "observed" if reviews else "unobserved",
            "draftEqualsDisplay": item["rawOutput"]["text"] == final if raw == "observed" and not plan else None}


def _anchors(record, passages):
    # 定位供人工核对的片段，不根据词语重现裁决人物动机或履约。
    for n, (item, ref) in enumerate(zip((record, record["followUp"]), passages, strict=True)):
        body = item["generation"]["generatedContent"].encode("utf-16-le")
        a, b = ref["start"], ref["end"]
        require(type(a) is type(b) is int and 0 <= a < b <= len(body) // 2, "采纳链引文越界")
        text = body[2*a:2*b].decode("utf-16-le")
        require(hashlib.sha256(text.encode()).hexdigest() == ref["sha256"]
                and (n or text == record["adopted"]["evidence"]), "采纳链引文错配")
    return passages


def _continuation(record, evidence, scope, receipt):
    adopted, second = record["adopted"], record["followUp"]
    content_hash = hashlib.sha256(record["generation"]["generatedContent"].encode()).hexdigest()
    require(all(adopted[k] == receipt[k] for k in ("candidateId", "decision", "evidence", "contentHash"))
            and adopted["candidateId"] == record["generationId"] and adopted["decision"]
            and adopted["evidence"] and adopted["evidence"] in record["generation"]["generatedContent"]
            and content_hash == adopted["contentHash"] == record["after"]["formal"]["contentHash"]
            and adopted["formalVersion"] == record["after"]["formal"]["version"]
            and len(evidence) == 2, "采纳版本或回执错配")
    if "followUpPlan" in adopted:
        plan = adopted["followUpPlan"]
        require(plan["adoptedContentHash"] == content_hash
                and all(plan[k] == v for k, v in second["planPreparation"].items())
                and all(plan[k] == scope["followUp"][k] for k in ("workId", "chapterId")), "续篇准备回执错配")
    results = []
    for n, (row, binding, item) in enumerate(zip((record, second), (scope, scope["followUp"]), evidence, strict=True)):
        gen = row["generation"]
        call, = row["modelCalls"]
        brief = item["basis"]["chapterGenerationBrief"]
        require(call["operationType"] == "generate_chapter" and call["callStatus"] == "succeeded"
                and call["agentRunId"] == gen["agentRunId"] and gen["validityStatus"] == "current"
                and call.get("workId", gen["workId"]) == gen["workId"]
                and call.get("attemptNo", gen["currentAttempt"]) == gen["currentAttempt"]
                and item["callId"] == gen["generationModelCallId"] == call["id"]
                and item["generationId"] == gen["id"] == row["generationId"] and gen["aiTaskId"] == row["taskId"]
                and gen["chapterId"] == call["chapterId"] and item["basis"] == gen["basisSnapshot"]
                and brief["fingerprint"] == item["fingerprint"] == row["briefFingerprint"]
                and all(gen[k] == brief[k] == binding[k] for k in ("chapterId", "workId")), "章节生成来源错配")
        if n:
            require({"sourceType": "PREVIOUS_CHAPTER_CONTENT", "sourceId": str(scope["chapterId"]),
                     "contentVersion": str(adopted["formalVersion"])} in brief["sourceRefs"], "续篇未引用采纳版本")
        raw = _output(item)
        if raw == "observed":
            require(item["finalOutput"] == {"status": "observed", "value": gen["generatedContent"]}, "章节展示错配")
        reports = item.get("evaluations", [])
        require(len({x["reportId"] for x in reports}) == len(reports)
                and all(x["operation"] == "semantic_evaluate" and x["callId"] == x["reportModelCallId"]
                        and _output(x) == "observed" and x["finalReport"]["reportStatus"] == "ready" for x in reports),
                "章节审查来源不符")
        results.append({"raw": raw, "evaluationReports": len(reports) if reports else None})
    return {"chapters": results, "versionReference": "matched", "fulfillment": "unjudged"}


def history(root, qa, config):
    profile = verified(root / "docs/评测/专项契约/v1/replay-207.json", PROFILE_SHA256, tracked=True)
    index = verified(root / "docs/评测/main基线索引.json", profile["indexSha256"], tracked=True)
    suite = verified(root / index["suite"]["path"], index["suite"]["sha256"], tracked=True)
    check_records(qa / "issue-207/baseline/complete", profile["recordSetSha256"])
    probes = {f'{c["id"]}.{i}': (c, p) for c in suite["cases"] for i, p in enumerate(c["probes"], 1)}
    sources = {v["id"]: v for v in suite["sources"]}
    batches = {}
    for name, batch in config["batches"].items():
        run, trace = qa / batch["run"], qa / batch["trace"]
        manifest = verified(run / "manifest.json", batch["manifest"])
        idx = verified(trace / "index.json", batch["index"])
        mapping = verified(qa / batch["mapping"], manifest["mappingSha256"])
        require(idx["manifest"] == manifest and manifest["suiteSha256"] == index["suite"]["sha256"]
                and (name != "207" or manifest["mappingSha256"] == index["mapping"]["sha256"]), "档案版本错配")
        check_trials(run, trace, list(batch["probes"]))
        rows = {"independentChecker": {}, "naturalGeneration": {}, "planning": {}}
        for key, pins in batch["probes"].items():
            record = verified(run / (key + ".json"), pins["record"])
            capture = verified(trace / (key + ".trace.json"), pins["trace"])
            case, probe = probes[key]
            evidence, route = capture["evidence"], record["route"]
            attempts = [x["status"] for x in record["attempts"]]
            require(key == record["probe"] == capture["probe"] and route == capture["route"]
                    and record["work"] == case["work"] and record["at"] == probe["at"]
                    and attempts[-1] == record["status"] and not record.get("stateViolations")
                    and idx["statusByProbe"][key] == [e["status"] for e in evidence], "历史探针错配")
            scope = mapping["probes"][key]
            if route == "continuation":
                receipt = batch["adoption"]
                details = _continuation(record, evidence, scope, verified(qa / receipt["file"], receipt["sha256"])[key])
                details["passages"] = _anchors(record, receipt["passages"])
            else:
                item, = evidence
                details = (_checker(run, key, pins, record, item, probe, sources) if route == "checker"
                           else _single(record, item, scope, probe))
            section = {"checker": "independentChecker", "plan": "planning"}.get(route, "naturalGeneration")
            rows[section][key] = dict(details, attempts=attempts)
        batches[name] = rows
    return {"batches": batches, "independent206": _fixed206(qa / "issue-206/final-23fad3b",
                                                           config["fixed206"], probes, sources),
            "semanticJudgment": "pending", "currentModel": "unobserved"}
