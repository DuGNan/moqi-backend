"""时间推演与分项评分。只有离线诊断接收已选事件的标注。"""

from collections import Counter

from archive_checks import require
from eval_contract import RUN_KEYS, validate
from memory_cases import DECISIONS, FIELDS, GROUPS

METRICS = (*FIELDS, *GROUPS, "unknown", "citation", "grounded", "citedClaims", "overwriteErrors")


def reconstruct(visible, cut, gap, case_id, topic):
    selected = [e for e in visible if e["topic"] == topic]
    ids = {e["id"] for e in selected}
    result = dict.fromkeys(FIELDS)

    def claim(field, value, refs):
        if value and set(refs) <= ids:
            result[field] = [value, [f"{case_id}.{i}" for i in refs]]

    for kind, field in (("提议", "first"), ("正文", "prose"), ("资料", "reference")):
        options = [e for e in selected if e["kind"] == kind and e["effective"] <= cut]
        if not options:
            continue
        event = options[0] if kind == "提议" else options[-1]
        if kind == "提议":
            if gap is None or gap > event["at"]:
                claim("firstActor", event["role"], [event["id"]])
                claim("firstProposal", event["value"], [event["id"]])
        else:
            claim(field, event["value"], [event["id"]])
    for field, at in (("latest", cut), ("prior", 40)):
        eligible = [e for e in selected if e["kind"] in DECISIONS and e["role"] == "user"
                    and e["at"] <= at and e["effective"] <= at]
        if not eligible:
            continue
        decision = max(eligible, key=lambda e: (e["effective"], e["at"]))
        if gap is not None and decision["at"] < gap <= at:
            continue
        ref = [decision["id"]]
        claim(field + "State", decision["kind"], ref)
        claim(field + "Effective", str(decision["effective"]), ref)
        claim(field + "Object", decision["value"], [*decision["links"], *ref])
    return result


def denominators(targets):
    # 严格联合命中包括组内应答未知的部分。纯缺证只进 unknown。
    result = {k: int(bool(v)) for k, v in targets.items()}
    result.update({k: int(any(targets[f] for f in fields)) for k, fields in GROUPS.items()})
    known = sum(bool(v) for v in targets.values())
    return dict(result, unknown=len(FIELDS)-known, citation=known, grounded=known,
                citedClaims=None, overwriteErrors=None)


def score(expected, answer, available, event_id):
    require(type(answer) is dict and set(answer) <= set(FIELDS), "答复字段错误")
    metrics = {k: [0, n or 0] for k, n in denominators(expected).items()}
    evidence, unknown, errors, reasons = [], [], set(), {}
    for field, target in expected.items():
        if field not in answer:
            errors.add("missingField")
            reasons[field] = "omitted"
            continue
        value = answer[field]
        if value is None:
            if not target:
                unknown.append(field)
                metrics["unknown"][0] += 1
            else:
                errors.add("wrongClaim")
                reasons[field] = "unnecessaryAbstention"
            continue
        require(type(value) is list and len(value) == 2 and type(value[0]) is str and value[0].strip()
                and type(value[1]) is list and all(type(s) is str and s for s in value[1]),
                "答案或引用格式无效")
        claim, refs = value
        if refs:
            metrics["citedClaims"][1] += 1
        correct = target is not None and claim == target[0]
        supported = (target is not None and len(set(refs)) == len(refs)
                     and set(refs) == set(target[1]) and set(refs) <= available)
        if correct:
            metrics[field][0] += 1
        else:
            errors.add("wrongClaim")
            reasons[field] = "wrongValue" if target else "invented"
        if supported:
            metrics["citation"][0] += 1
        else:
            errors.add("badCitation")
            reasons.setdefault(field, "unsupported")
        if correct and supported:
            metrics["grounded"][0] += 1
            metrics["citedClaims"][0] += 1
            evidence.append({"factId": field, "eventId": event_id, "sources": refs})
    for group, fields in GROUPS.items():
        if metrics[group][1] and not any(k in reasons for k in fields):
            metrics[group][0] = 1
        if group != "first" and any(answer.get(k) is not None for k in fields):
            metrics["overwriteErrors"][1] += 1
            if any(reasons.get(k) in ("wrongValue", "invented") for k in fields):
                errors.add("wrongOverwrite")
                metrics["overwriteErrors"][0] += 1
    item = dict(trial=1, status="failed" if errors else "passed", evidence=evidence,
                answeredUnknown=unknown, violations=sorted(errors))
    return item, metrics, reasons


def judge(directory, case, gold, targets, schedule, record, material):
    """以实收记录校验尝试顺序。调用失败占用原试次，不从成功尝试倒推分母。"""
    require(set(record) == {"caseId", "arm", "runId", "condition", "attempts"}
            and record["caseId"] == schedule["caseId"] and record["runId"] == schedule["runId"]
            and record["arm"] == schedule["arm"] and record["condition"] == schedule["condition"],
            "题号、路径或批次错配")
    header = {k: schedule[k] for k in RUN_KEYS}
    events, attempts = [], record["attempts"]
    require(type(attempts) is list, "尝试格式错误")
    refs = [{k: x[k] for k in ("sourceId", "role", "revision")} for x in case["sources"] if x["active"]]
    source_ids = [x["sourceId"] for x in refs]
    item = dict(trial=1, status="unobserved", evidence=[], answeredUnknown=[], violations=[])
    metrics, reasons = None, {}
    for n, attempt in enumerate(attempts, 1):
        require(type(attempt["attempt"]) is int and attempt["attempt"] == n, "尝试序号错误")
        if attempt["state"] in ("not_triggered", "not_applicable"):
            require(len(attempts) == 1 and set(attempt) == {"attempt", "state"}, "未触发试次夹带材料或答案")
            item["status"] = attempt["state"]
            continue
        require(set(attempt) <= {"attempt", "material", "sourceIds", "state", "answer"}
                and attempt["material"] == material and attempt["sourceIds"] == source_ids,
                "尝试序号、材料或可见来源错误")
        event_id = f'{case["caseId"]}.a{n}'
        events.append(dict(eventId=event_id, trial=1, attempt=n, stage="prompt", refs=refs))
        state = attempt["state"]
        if state == "answered":
            require(n == len(attempts), "终态后重试")
            item, metrics, reasons = score(targets, attempt["answer"], set(source_ids), event_id)
        else:
            require(state in ("call_failed", "pending", "evaluator_failed")
                    and "answer" not in attempt and (state == "call_failed" or n == len(attempts)),
                    "无效状态或缺测夹带答案")
            item["status"] = state if state != "call_failed" else "unobserved"
        if n == len(attempts):
            events.append(dict(eventId=event_id + ".end", trial=1, attempt=n, stage="final", refs=[]))
    checked, = validate(directory, case, gold, dict(header, version=1, items=events),
                        dict(header, version=1, items=[item]), expected=schedule)
    state = "call_failed" if attempts and attempts[-1]["state"] == "call_failed" else checked["status"]
    planned = denominators(targets)
    return dict(status=state, metrics=metrics, planned=planned, reasons=reasons, contract=checked,
                attempts=[x["state"] for x in attempts], projectedRefs=source_ids,
                attemptRefs=[x.get("sourceIds") for x in attempts])


def summarize(items):
    states = Counter(x["status"] for x in items)
    observed = [x["metrics"] for x in items if x["metrics"] is not None]
    applicable = [x for x in items if x["status"] != "not_applicable"]
    metrics = {}
    for key in METRICS:
        hits = sum(x[key][0] for x in observed)
        count = sum(x[key][1] for x in observed)
        dynamic = key in ("citedClaims", "overwriteErrors")
        metrics[key] = dict(planned=None if dynamic else sum(x["planned"][key] for x in items),
                            applicable=None if dynamic else sum(x["planned"][key] for x in applicable),
                            counts=[hits, count] if observed else None, rate=hits/count if count else None)
    return dict(planned=len(items), plannedPass=[states["passed"], len(items)],
                applicablePass=[states["passed"], len(applicable)] if applicable else None,
                observedPass=[states["passed"], len(observed)] if observed else None,
                states=dict(states), observed=len(observed), metrics=metrics,
                callFailures=sum(x["attempts"].count("call_failed") for x in items))
