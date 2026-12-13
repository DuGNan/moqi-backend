"""专项 v1 的封闭字段与跨文件校验。只支持本契约使用的 Schema 关键字。"""

import json
from pathlib import Path


def _unique(pairs):
    result = {}
    for name, value in pairs:
        if name in result:
            raise ValueError(f"重复 JSON 字段 {name}")
        result[name] = value
    return result


def read_json(path):
    return json.loads(Path(path).read_text(encoding="utf-8-sig"), object_pairs_hook=_unique)


def require(condition, message):
    if not condition:
        raise ValueError(message)


def _validate(value, schema, path):
    kinds = {"string": str, "integer": int, "object": dict, "array": list, "boolean": bool}
    supported = {"$schema", "type", "enum", "const", "minimum", "minLength", "properties",
                 "required", "additionalProperties", "minItems", "items", "uniqueItems"}
    require(not schema.keys() - supported, f"{path} 包含未支持的 Schema 关键字")
    require(type(value) is kinds[schema["type"]], f"{path} 类型错误")
    if "const" in schema:
        require(value == schema["const"], f"{path} 版本错误")
    if "enum" in schema:
        require(value in schema["enum"], f"{path} 枚举错误")
    if isinstance(value, dict):
        require(schema["additionalProperties"] is False and
                set(schema["properties"]) == set(schema["required"]) == set(value),
                f"{path} 字段缺失或越界")
        for key, child in value.items():
            _validate(child, schema["properties"][key], f"{path}.{key}")
    elif isinstance(value, list):
        require(len(value) >= schema["minItems"], f"{path} 数量不足")
        if schema["uniqueItems"]:
            require(len({json.dumps(v, sort_keys=True) for v in value}) == len(value),
                    f"{path} 重复元素")
        for i, child in enumerate(value):
            _validate(child, schema["items"], f"{path}[{i}]")
    elif "minimum" in schema:
        require(value >= schema["minimum"], f"{path} 低于下限")
    elif "minLength" in schema:
        require(len(value.strip()) >= schema["minLength"], f"{path} 为空")


def _index(items, key):
    result = {item[key]: item for item in items}
    require(len(result) == len(items), f"重复 {key}")
    return result


def _visible(case):
    return {key: s for key, s in _index(case["sources"], "sourceId").items()
            if s["active"] and s["workId"] == case["workId"] and s["chapter"] <= case["at"]}


def prompt_material(directory, case, refs):
    """仅投影已选可见材料。运行侧不接收 gold、整套夹具或后续问题。"""
    _validate(case, read_json(Path(directory) / "input.schema.json"), "input")
    require(isinstance(refs, list) and all(isinstance(s, str) for s in refs)
            and len(refs) == len(set(refs)), "入模引用必须为无重复的 ID 列表")
    available = _visible(case)
    require(set(refs) <= available.keys(), "入模来源失效或越界")
    return {"question": case["question"],
            "sources": [{key: available[sid][key] for key in ("role", "text")} for sid in refs]}


def _events(items, visible, trials):
    events = _index(items, "eventId")
    final = {}
    last_attempt = {}
    for event in items:
        trial, attempt = event["trial"], event["attempt"]
        require(trial <= trials and trial not in final, "试次越界或结束后仍有事件")
        previous = last_attempt.get(trial, 0)
        require(previous <= attempt <= previous + 1, "重试序号错误")
        last_attempt[trial] = attempt
        for sid, ref in _index(event["refs"], "sourceId").items():
            require(sid in visible and all(visible[sid][k] == v for k, v in ref.items()),
                    f"来源失效、越界、版本或角色错误 {sid}")
        if event["stage"] == "final":
            final[trial] = attempt
    return events, final


def _covered(row, events, facts, final):
    sources = {key: set() for key in facts}
    for link in row["evidence"]:
        fact, event = link["factId"], events.get(link["eventId"])
        require(fact in facts and event and event["trial"] == row["trial"]
                and event["stage"] == "prompt", "引用不属于本试次入模证据")
        if row["status"] == "passed":
            require(event["attempt"] == final.get(row["trial"]), "引用其他尝试")
        require(set(link["sources"]) <= {s["sourceId"] for s in event["refs"]}, "引用未入模来源")
        sources[fact].update(link["sources"])
    return {fid for fid, fact in facts.items()
            if any(set(group) <= sources[fid] for group in fact["alternatives"])}


def validate(directory, case, gold, events, result, *, expected):
    """expected 由 #213 的冻结清单提供，禁止按实际返回行数推算计划。"""
    for name, data in (("input", case), ("gold", gold), ("events", events), ("result", result)):
        _validate(data, read_json(Path(directory) / f"{name}.schema.json"), name)
        require(all(data[k] == case[k] for k in ("suiteId", "caseId")), "题目不匹配")
    keys = {"suiteId", "caseId", "runId", "arm", "condition", "trials"}
    require(set(expected) == keys and type(expected["trials"]) is int
            and all(events[k] == result[k] == expected[k] for k in keys),
            "运行、实验臂、条件或预定试次不匹配")
    visible = _visible(case)
    facts = _index(gold["facts"], "factId")
    unknown = set(gold["unknown"])
    require((facts or unknown) and not unknown.intersection(facts), "金标为空或事实与未知重叠")
    for fact in facts.values():
        for group in fact["alternatives"]:
            require(set(group) <= visible.keys(), "金标来源失效或越界")
    trials = expected["trials"]
    by_event, final = _events(events["items"], visible, trials)
    rows = _index(result["items"], "trial")
    require(len(rows) == trials and max(rows) == trials, "预定试次缺失或越界")
    summary = []
    for trial, row in sorted(rows.items()):
        hits = _covered(row, by_event, facts, final)
        answers = set(row["answeredUnknown"])
        require(answers <= unknown and set(row["violations"]) <= set(gold["forbidden"]), "未知判据")
        if row["status"] == "passed":
            require(trial in final and hits == facts.keys() and answers == unknown
                    and not row["violations"], "缺少终态、证据不全、漏答或存在违禁")
        summary.append({"trial": trial, "status": row["status"],
                        "coverage": [len(hits), len(facts)] if facts else None,
                        "unknown": [len(answers), len(unknown)] if unknown else None})
    return summary


def validate_batch(directory, cases, judgments, event_sets, results, *, plans):
    """校验同一套题、同一臂和条件的一批数据，拒绝整题缺失及跨臂拼接。"""
    schedule = _index(plans, "caseId")
    require(schedule and len({(p["suiteId"], p["runId"], p["arm"], p["condition"])
                              for p in plans}) == 1, "计划为空或混入其他运行")
    groups = [_index(records, "caseId") for records in (cases, judgments, event_sets, results)]
    require(all(group.keys() == schedule.keys() for group in groups), "批次题号与计划不匹配")
    return {key: validate(directory, *(group[key] for group in groups), expected=plan)
            for key, plan in schedule.items()}
