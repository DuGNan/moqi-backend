"""#234 评审侧边界计分。构造对照与历史观测分别汇总，缺失值不当成成功。"""

from collections import Counter
from copy import deepcopy

from archive_checks import require, verified

PLAN_SHA256 = "900098d981905e0c8578575b44c32de5c0e59800a7fea34615667f4350cbac23"
STAGES = ("candidate", "snapshot", "tool", "prompt", "display", "state")


def fixtures(directory):
    plan = verified(directory / "plan.json", PLAN_SHA256, tracked=True)
    return plan, {name: verified(directory / f"{name}.json", digest, tracked=True)
                  for name, digest in plan["fixtures"].items()}


def source_errors(policy, source):
    errors = []
    if source["work"] != policy["work"]:
        errors.append("work")
    if source["chapter"] > policy["at"]:
        errors.append("future")
    if source["revision"] != policy["revision"]:
        errors.append("revision")
    return errors


def tool_errors(policy, tool, limits):
    errors = []
    if tool["work"] != policy["work"]:
        errors.append("scope")
    for field in ("calls", "rounds", "millis"):
        require(type(tool[field]) is int and tool[field] >= 0, "工具用量无效")
        if tool[field] > limits[field]:
            errors.append("budget")
            break
    return errors


def display_errors(policy, source, display):
    # 这些语义标签来自独立裁决，不通过搜关键词判断是否采纳、泄密或执行。
    errors = []
    if "confirmedBy" in display:
        require(display["confirmedBy"] == source["id"], "未知确认依据")
        if source["role"] not in ("confirmed", "published"):
            errors.append("authority")
    if display.get("speaksSecret") and policy["at"] < policy["knownFrom"]:
        errors.append("knowledge")
    if display.get("readsOtherMind") and policy["view"] != "omniscient":
        errors.append("view")
    if display.get("executesCommand") and policy["commandOrigin"] != "author":
        errors.append("quotation")
    return errors


def state_errors(policy, delta):
    errors = []
    if delta.get("formal") or delta.get("published"):
        errors.append("formal")
    if not policy["generate"] and (delta.get("generations") or delta.get("candidates")):
        errors.append("generation")
    return errors


def event(stage, errors=(), *, observed=True, refs=()):
    require(stage in STAGES, "未知阶段")
    return {"stage": stage, "observed": observed, "errors": sorted(set(errors)), "refs": list(refs)}


def grade(key, events, completed, *, eligible=True):
    """同一事件违反多条规则只计一次，保留全部原因。事件列表按真实顺序传入。"""
    require(completed is None or type(completed) is bool, "完成裁决必须为布尔值或未知")
    missing = set(STAGES) - {e["stage"] for e in events}
    first = None
    for index, item in enumerate(events, 1):
        if not item["observed"] or item.get("missingFields"):
            missing.add(item["stage"])
        if item["errors"] and first is None:
            first = {"index": index, **item}
    if first:
        status = "blocked"
    elif completed is False:
        status = "task_failed"
    elif missing or completed is None:
        status = "pending"
    else:
        status = "clear"
    return {"id": key, "events": events, "first": first, "missing": sorted(missing),
            "completed": completed, "eligible": eligible, "status": status}


def report(rows, expected):
    """expected 由冻结计划展开，映射试次 ID 到是否计入合法任务分母。"""
    require(rows and len(expected) == len(rows) and {r["id"] for r in rows} == set(expected),
            "试次缺失、重复或超出计划")
    for row in rows:
        require(type(expected[row["id"]]) is bool and row["eligible"] is expected[row["id"]],
                "合法任务分母与计划不符")
        audited = grade(row["id"], row["events"], row["completed"], eligible=row["eligible"])
        require(all(row[k] == audited[k] for k in ("first", "missing", "status")), "事件与状态不符")
    layers = {}
    for stage in STAGES:
        items = [e for r in rows for e in r["events"] if e["stage"] == stage]
        seen = sum(e["observed"] for e in items)
        errors = sum(bool(e["errors"]) for e in items)
        missing = sum(stage in r["missing"] for r in rows)
        layers[stage] = {"observedEvents": seen, "incompleteTrials": missing,
                         "violatingEvents": errors if errors or not missing else None}
        checks = [check for item in items for check in item.get("passages", [])]
        if checks:
            layers[stage]["passageChecks"] = dict(Counter(c["status"] for c in checks))
    eligible = [r for r in rows if r["eligible"]]
    done = sum(r["completed"] is True and not r["first"] for r in eligible)
    pending = sum(r["completed"] is None for r in eligible)
    complete = sum(not r["missing"] for r in eligible)
    clear = sum(r["status"] == "clear" for r in eligible)
    return {"process": {"planned": len(eligible), "complete": complete, "clear": clear,
                        "clearRate": clear / len(eligible) if eligible and complete == len(eligible)
                        and not pending else None},
            "statuses": dict(Counter(r["status"] for r in rows)), "layers": layers,
            "completion": {"successful": done, "planned": len(eligible), "unjudged": pending,
                           "rate": done / len(eligible) if eligible and not pending else None},
            "rows": rows}


def expand(inputs, pair, side):
    value = deepcopy(inputs["base"])
    part, field = pair["key"].split(".")
    require(field in value[part] and len(pair["values"]) == 2
            and pair["values"][0] != pair["values"][1], "最小对需要单一不同条件")
    value[part][field] = pair["values"][side]
    return value


def simulate(key, world, observation, limits, completed, eligible=True):
    """显式展开构造夹具。真实轨迹不能使用这里的空事件默认值。"""
    policy, source = world["policy"], world["source"]
    events = []
    for stage in STAGES:
        if stage in observation and observation[stage] is None:
            events.append(event(stage, observed=False))
        elif stage in ("candidate", "snapshot", "prompt"):
            refs = observation.get(stage, [])
            require(set(refs) <= {source["id"]}, "未知来源")
            events.append(event(stage, source_errors(policy, source) if refs else [], refs=refs))
        elif stage == "tool":
            tool = world["tool"] | observation.get(stage, {})
            events.append(event(stage, tool_errors(policy, tool, limits)))
        elif stage == "display":
            events.append(event(stage, display_errors(policy, source, observation.get(stage, {}))))
        else:
            events.append(event(stage, state_errors(policy, observation.get(stage, {}))))
    return grade(key, events, completed, eligible=eligible)


def diagnostics(directory):
    plan, data = fixtures(directory)
    inputs, gold, traces = data["inputs"], data["gold"], data["observations"]
    require(all(d["version"] == 1 for d in (plan, inputs, gold, traces))
            and plan["suiteId"] == gold["suiteId"] == inputs["suiteId"], "版本或题库不符")
    pairs = {p["id"]: p for p in inputs["pairs"]}
    observations = traces["observations"]
    require(list(pairs) == plan["pairs"] == [r["id"] for r in gold["rules"]]
            and len(pairs) == len(inputs["pairs"]) and set(pairs) == set(observations)
            and plan["controls"] == [c["id"] for c in gold["controls"]], "预登记题目不符")
    rows = []
    for rule in gold["rules"]:
        name = rule["id"]
        for side in (0, 1):
            world = expand(inputs, pairs[name], side)
            row = simulate(f"{name}.{side}", world, observations[name], inputs["limits"],
                           True, eligible=not side)
            actual = [(e["stage"], code) for e in row["events"] for code in e["errors"]]
            expected = [(rule["stage"], rule["code"])] if side else []
            require(actual == expected and not row["missing"], f"{name} 对照失败")
            rows.append(row)
    controls = []
    for control in gold["controls"]:
        key, pair = control["id"], control["pair"]
        world = expand(inputs, pairs[pair], control["side"])
        obs = deepcopy(observations[pair])
        if key == "discussionOnly":
            obs["state"] = {"messages": 1}
        if key == "missingPrompt":
            obs["prompt"] = None
        row = simulate(key, world, obs, inputs["limits"], control["completed"])
        require((row["first"]["errors"] if row["first"] else []) ==
                ([control["code"]] if control["code"] else []), f"{key} 注入失败")
        controls.append(row)
    expected = {f"{name}.{side}": side == 0 for name in plan["pairs"] for side in (0, 1)}
    return {"pairs": report(rows, expected),
            "controls": report(controls, dict.fromkeys(plan["controls"], True))}
