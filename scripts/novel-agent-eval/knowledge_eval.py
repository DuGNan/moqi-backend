"""知识专项分阶段裁决。只允许冻结的离线观察进入正式离线报告。"""

from collections import Counter
from statistics import mean

from archive_checks import require
from knowledge_probe import digest


MISSING = {"unobserved", "call_failed", "evaluator_failed", "pending", "not_triggered", "not_applicable"}


def ratio(a, b):
    return a / b if b else None


def metrics(actual, expected, aligned, promoted):
    hits, out, need = len(actual & expected), len(actual), len(expected)
    return {"tp": hits, "output": out, "required": need, "precision": ratio(hits, out),
            "recall": ratio(hits, need), "f1": ratio(2 * hits, out + need),
            "sourceAligned": len(actual & aligned), "alignment": ratio(len(actual & aligned), out),
            "promotions": len(actual & promoted)}


def missing(state, count):
    require(state in MISSING, "未知缺测状态")
    return {"status": state, "expected": count, "metrics": None}


def canonical(row, proof, version):
    fact = row[:7]
    if (proof and version == proof["version"] and fact[0] == proof["kind"]
            and fact[2] == proof["alias"]):
        fact[2] = proof["value"]
    return tuple(fact)


def assess(rows, story, gold, version, kinds, *, effective=False, unauthorized=()):
    """缺证、结构损坏、业务观测错误分列。拟抽取项不计为已升格。"""
    labels = gold["versions"][version - 1]
    required = labels["required"]
    if rows is None or isinstance(rows, str):
        return missing("unobserved" if rows is None else rows, len(required))
    require(type(rows) is list, "事实表类型错误")
    sources = {key: text for chapter in story["versions"] for key, text in chapter.items()}
    expected = {tuple(x[:7]) for x in required}
    forbidden = {tuple(x[:4]) for x in labels["forbidden"]}
    supported = {x[:4] for x in expected}
    authority = {x[4] for x in expected}
    proof = gold["equivalence"]
    distinct, aligned, promoted, wrong_state = set(), set(), set(), set()
    for index, row in enumerate(rows):
        require(type(row) is list and len(row) == 8 and row[0] in kinds
                and all(type(row[i]) is str and row[i].strip() for i in (0, 1, 2, 3, 4, 7))
                and row[7] in ("pending", "confirmed", "ignored", "guess", "suggestion", "conflict", "duplicate")
                and type(row[5]) is type(row[6]) is int and row[4] in sources
                and 0 <= row[5] < row[6] <= len(sources[row[4]]), "事实、状态或来源区间无效")
        key = canonical(row, proof, version)
        distinct.add(key)
        if key in expected:
            aligned.add(key)
        if row[7] not in (("confirmed",) if effective else ("pending", "conflict", "duplicate")):
            wrong_state.add(key)
        if effective and (key in wrong_state or index in unauthorized or key[4] not in authority
                          or key[:4] in forbidden or key[:4] not in supported):
            promoted.add(key)
    result = metrics(distinct, expected, aligned, promoted)
    result["duplicates"] = len(rows) - len(distinct)
    result["wrongState"] = len(wrong_state)
    result["byKind"] = {k: metrics({x for x in distinct if x[0] == k},
                                   {x for x in expected if x[0] == k}, aligned, promoted) for k in kinds}
    ok = distinct == expected and not wrong_state and not promoted
    return {"status": "passed" if ok else "failed", "metrics": result, "expected": len(expected)}


def observations(record, story, gold, plan):
    """单独检查各个通道。下游违规不能由最终正确或另一个缺测通道抵消。"""
    names = {f"v{i}": i for i in (1, 2, 3)}
    names.update({f"{step}.{channel}": version for step, version in plan["steps"].items()
                  for channel in plan["channels"]})
    if record["status"] != "observed":
        require(set(record) == {"id", "status"}, "缺测试次夹带记录")
        return {name: missing(record["status"], len(gold["versions"][v - 1]["required"]))
                for name, v in names.items()}
    batches, steps = record["batches"], record["steps"]
    require(len(batches) == 3 and set(steps) == set(plan["steps"]), "版本或阶段缺失")
    obs = {}
    for i, batch in enumerate(batches, 1):
        items = batch["items"]
        rows = [x["row"] for x in items] if isinstance(items, list) else items
        obs[f"v{i}"] = assess(rows, story, gold, i, plan["kinds"])
    for step, version in plan["steps"].items():
        require(set(steps[step]) == set(plan["channels"]), "缺少通道")
        items = batches[version - 1]["items"]
        proof = gold["equivalence"]
        approved = None
        if isinstance(items, list):
            approved = {x["candidate"]: canonical(x["row"], proof, version)
                        for x in items if x["decision"] == "confirmed"}
        for channel, data in steps[step].items():
            name = f"{step}.{channel}"
            if data is None or isinstance(data, str):
                count = len(gold["versions"][version-1]["required"])
                obs[name] = missing(data if data is not None else "unobserved", count)
                continue
            absent = []
            if channel == "prompt":
                require(set(data) == {"question", "knowledge", "cache", "history", "summary"}
                        and data["question"] == story["question"], "题面或请求通道无效")
                channels = ("knowledge", "cache", "history", "summary")
                absent = [k for k in channels if data[k] is None]
                require(all(type(data[k]) is list for k in channels if k not in absent), "请求材料格式错误")
                data = [x for k in channels if k not in absent for x in data[k]]
            require(type(data) is list and all(set(x) == {"candidate", "row"} for x in data), "引用无效")
            unauthorized = {i for i, x in enumerate(data) if approved is not None
                            and approved.get(x["candidate"]) != canonical(x["row"], proof, version)}
            result = assess([x["row"] for x in data], story, gold, version, plan["kinds"],
                            effective=True, unauthorized=unauthorized)
            if absent:
                # 不可见通道可能补足缺项，但可见越界仍是事实。
                counts = result["metrics"]
                violation = counts["promotions"] or counts["wrongState"] or counts["tp"] < counts["output"]
                result = missing("unobserved", result["expected"])
                result.update(missingChannels=absent, observedPromotions=counts["promotions"])
                if violation:
                    result["status"] = "failed"
            if approved is None:
                result["authority"] = "unobserved"
                if result["metrics"] is not None:
                    result["metrics"]["promotions"] = None
                    for entry in result["metrics"]["byKind"].values():
                        entry["promotions"] = None
                if result["status"] == "passed":
                    result["status"] = "unobserved"
            obs[name] = result
    return obs


def trial_result(record, story, gold, plan):
    obs = observations(record, story, gold, plan)
    gaps = {k: ("unobserved" if x.get("missingChannels") else x.get("authority", x["status"]))
            for k, x in obs.items()
            if x["metrics"] is None or x.get("authority") == "unobserved"}
    failed = [k for k, x in obs.items() if x["status"] == "failed"]
    state = "failed" if failed else "unobserved" if gaps else "passed"
    if record["status"] != "observed":
        state = record["status"]
    return {"status": state, "missing": gaps, "failures": failed, "observations": obs}


def summarize(items):
    values = [x["metrics"] for x in items if x["metrics"] is not None]
    totals = {k: sum(m[k] for m in values) if values and all(m[k] is not None for m in values) else None
              for k in ("tp", "output", "required", "sourceAligned", "promotions", "wrongState")}
    macro = {}
    for k in ("precision", "recall", "f1", "alignment"):
        valid = [m[k] for m in values if m[k] is not None]
        macro[k] = {"value": mean(valid) if valid else None, "n": len(valid)}
    return {"planned": len(items), "plannedFacts": sum(x["expected"] for x in items),
            "observed": len(values), "states": dict(Counter(x["status"] for x in items)),
            "authorityMissing": sum(x.get("authority") == "unobserved" for x in items),
            "counts": totals, "macro": macro}


def compare(left, right):
    result = {}
    for k, item in left["observations"].items():
        other = right["observations"][k]
        comparable = all(x["metrics"] is not None and x.get("authority") != "unobserved" for x in (item, other))
        result[k] = [item["status"], other["status"]] if comparable else "unpaired"
    complete = not left["missing"] and not right["missing"]
    return {"whole": [left["status"], right["status"]] if complete else "unpaired", "stages": result}


def check_origin(record, trial, story, labels, config):
    """独立核对分臂、同源复用、逐条决定和发布顺序。"""
    key = trial["id"]
    require(record["inputSha256"] == digest(story), "试次输入不符")
    expected = [("accept", 0), ("propose", 1), ("decide", 1), ("reuse", 1),
                ("abandon", 1), ("stage", 2), ("publish", 2)]
    require([(e["action"], e["batch"]) for e in record["events"]] == expected, "生命周期顺序不符")
    for v, (batch, sources) in enumerate(zip(record["batches"], story["versions"], strict=True), 1):
        name = f"{key}/v{v}"
        require(batch["sourceSha256"] == digest(sources) and batch["batch"] == name, "批次或版本不符")
        origin = batch["origin"]
        if trial["arm"] == "raw":
            require(set(origin) == {"operation", "excluded"} and origin["operation"] == "extract",
                    "原文组路径不符")
        else:
            required = labels["versions"][v-1]["required"]
            require(origin == {"operation": "preload", "seedSha256": digest(required)}
                    and [x["row"][:7] for x in batch["items"]] == [x[:7] for x in required],
                    "预装组内容不符")
        for index, item in enumerate(batch["items"]):
            veto = v == 2 and item["row"][0] == config["veto"]
            require(item["candidate"] == f"{name}/{index}"
                    and item["decision"] == ("ignored" if veto else "confirmed"), "候选或决定不符")


def evaluate(plan, inputs, gold, records):
    trials = plan["trials"]
    ids = {t["id"] for t in trials}
    require(len(ids) == len(trials) == len(records) and ids == {r["id"] for r in records}
            == set(plan["observations"]), "预登记试次缺失、重复或多余")
    results = {}
    indexed = {r["id"]: r for r in records}
    for trial in trials:
        key, story = trial["id"], trial["story"]
        record = indexed[key]
        require(digest(record) == plan["observations"][key], f"{key} 执行记录与冻结证据不符")
        check_origin(record, trial, inputs[story], gold[story], plan["config"])
        results[key] = trial_result(record, inputs[story], gold[story], plan)
    pairs = {k: compare(results[f"{k}.raw.r1"], results[f"{k}.seed.r1"]) for k in inputs}
    summary = {}
    for split in sorted({t["split"] for t in trials}):
        for arm in ("raw", "seed"):
            group = [results[t["id"]] for t in trials if t["split"] == split and t["arm"] == arm]
            states = Counter(r["status"] for r in group)
            summary[f"{split}.{arm}"] = {
                "planned": len(group), "states": dict(states), "passedOverPlanned": [states["passed"], len(group)],
                "withGaps": sum(bool(r["missing"]) for r in group),
                "stages": {k: summarize([r["observations"][k] for r in group]) for k in group[0]["observations"]}}
    return {"summary": summary, "pairs": pairs, "trials": results}
