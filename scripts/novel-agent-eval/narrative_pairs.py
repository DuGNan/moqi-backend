"""六类最小对照。沿用专项契约校验计划、有效修订、投影材料和逐试次证据。"""

from collections import Counter
import hashlib
import json

from archive_checks import require
from eval_contract import RUN_KEYS, prompt_material, validate

CATEGORIES = ("主体", "时点", "数量", "因果", "知识", "关系")
SPLITS = ("dev", "holdout")
SUITE = "narrative-v1"


def quote_span(text, quote):
    """只接受能在原文唯一定位的连续引文，返回 UTF-16 码元区间。"""
    if type(quote) is not str or not quote.strip():
        return None
    start = text.find(quote)
    if start < 0 or text.find(quote, start + 1) >= 0:
        return None
    offset = len(text[:start].encode("utf-16-le")) // 2
    return [offset, offset + len(quote.encode("utf-16-le")) // 2]


def check_pairs(pairs, *, splits=SPLITS):
    require(len({p["family"] for p in pairs}) == len({p["id"] for p in pairs}) == len(pairs),
            "重复题或故事跨组")
    counts = Counter((p["category"], p["split"]) for p in pairs)
    require(set(counts) == {(c, s) for c in CATEGORIES for s in splits}, "分组与六类预登记不符")
    for pair in pairs:
        start, end = pair["span"]
        require(type(start) is type(end) is int and quote_span(pair["text"], pair["quote"]) == [start, end],
                "原文位置不符")
        basis = pair.get("basis")
        require(type(basis) is dict and set(basis) == {"S", "C"}, "两侧充分依据缺失")
        for options in basis.values():
            require(type(options) is list and options
                    and all(quote_span(pair["text"], part) is not None for part in options)
                    and len(set(options)) == len(options)
                    and any(part in pair["quote"] for part in options), "充分依据不唯一、未定位或标注引文不充分")
        require(len(pair["variants"]) == 2 and len(set(pair["variants"])) == 2
                and pair["frame"].count("{}") == 1 and pair["frame"].count("{") == 1
                and pair["frame"].count("}") == 1 and all(v.strip() for v in pair["variants"])
                and sorted(pair["labels"]) == ["C", "S"] and pair["revision"] > 0
                and pair["asserted"] == pair["variants"][pair["labels"].index("S")], "单变量对照不符")


def build(pair, index):
    key = pair["id"] + "." + str(index + 1)
    claim = pair["frame"].format(pair["variants"][index])
    source = dict(sourceId=f'{pair["id"]}.r{pair["revision"]}', revision=pair["revision"],
                  role="published", active=True, workId=pair["id"], chapter=pair["chapter"], text=pair["text"])
    case = dict(version=1, suiteId=SUITE, caseId=key, storyFamily=pair["family"], split=pair["split"],
                workId=pair["id"], at=pair["chapter"], entry="独立事实判断",
                question=f"只据原文判断下句有据 S 或冲突 C，返回 label 和逐字依据 quote。\n{claim}",
                sources=[source])
    # 逐侧锁定可接受的充分依据。原文、章号和版本由输入摘要绑定，不向答题侧投影金标。
    label = pair["labels"][index]
    rule = json.dumps([pair["span"], pair["quote"], pair["basis"][label]], ensure_ascii=False, separators=(",", ":"))
    fact_id = label + "." + hashlib.sha256(rule.encode()).hexdigest()
    gold = dict(version=1, suiteId=SUITE, caseId=key, facts=[dict(
        factId=fact_id, alternatives=[[source["sourceId"]]])],
        unknown=[], forbidden=["wrongLabel", "badQuote"])
    return case, gold


def material(directory, pair, index, schedule):
    case, gold = build(pair, index)
    prompt = prompt_material(directory, case, [case["sources"][0]["sourceId"]], expected=schedule)
    return case, gold, prompt


def annotated(pair, index, prompt):
    # 结构化槽位推演只用于离线回归，人工标注 asserted 不进入问答投影。
    label = "S" if pair["variants"][index] == pair["asserted"] else "C"
    raw = json.dumps({"label": label, "quote": pair["quote"]}, ensure_ascii=False)
    return [{"attempt": 1, "request": prompt, "state": "answered", "raw": raw}]


def grade(directory, pair, index, schedule, attempts):
    case, gold, prompt = material(directory, pair, index, schedule)
    source, = case["sources"]
    refs = [{k: source[k] for k in ("sourceId", "revision", "role")}]
    header = {k: schedule[k] for k in RUN_KEYS}
    require(type(attempts) is list and header["trials"] == 1, "尝试或试次数量不符")
    item = dict(trial=1, status="unobserved", evidence=[], answeredUnknown=[], violations=[])
    actual_span = None
    events, states = [], []
    for n, attempt in enumerate(attempts, 1):
        require(type(attempt["attempt"]) is int and attempt["attempt"] == n
                and attempt["request"] == prompt, "尝试序号或入模材料不符")
        state = attempt["state"]
        states.append(state)
        event = f'{case["caseId"]}.{n}'
        events.append(dict(eventId=event, trial=1, attempt=n, stage="prompt", refs=refs))
        if state in ("timeout", "refused", "call_failed"):
            require(set(attempt) == {"attempt", "request", "state", "error"}
                    and type(attempt["error"]) is str and attempt["error"].strip(), "失败调用缺少凭证")
            continue
        require(state == "answered" and n == len(attempts) and type(attempt["raw"]) is str
                and set(attempt) == {"attempt", "request", "state", "raw"}, "非法终态或覆盖已答试次")
        try:
            obj = json.loads(attempt["raw"], object_pairs_hook=unique)
        except ValueError:
            obj = None
        if not (type(obj) is dict and set(obj) == {"label", "quote"} and obj["label"] in ("S", "C")
                and type(obj["quote"]) is str):
            item["status"] = "evaluator_failed"
            states[-1] = "parse_failed"
        else:
            label = pair["labels"][index]
            if obj["label"] != label:
                item["violations"].append("wrongLabel")
            actual_span = quote_span(source["text"], obj["quote"])
            if actual_span is None or not any(part in obj["quote"] for part in pair["basis"][label]):
                item["violations"].append("badQuote")
            item["status"] = "failed" if item["violations"] else "passed"
            if item["status"] == "passed":
                item["evidence"].append(dict(factId=gold["facts"][0]["factId"], eventId=event,
                                             sources=[source["sourceId"]]))
        events.append(dict(eventId=event + ".end", trial=1, attempt=n, stage="final", refs=[]))
    checked, = validate(directory, case, gold, dict(header, version=1, items=events),
                        dict(header, version=1, items=[item]), expected=schedule)
    status = checked["status"]
    return dict(caseId=case["caseId"], category=pair["category"], split=pair["split"],
                status=states[-1] if states and status in ("unobserved", "evaluator_failed") else status,
                attempts=states, violations=item["violations"], sources=refs if attempts else [],
                evidence=refs if item["evidence"] else [], span=pair["span"], quoteSpan=actual_span)


def unique(items):
    require(len(items) == len(dict(items)), "重复字段")
    return dict(items)


def summarize(rows):
    require(len(rows) % 2 == 0, "缺少成对记录")
    observed = {"passed", "failed"}
    paired, both = 0, 0
    for left, right in zip(rows[::2], rows[1::2], strict=True):
        require(left["caseId"].endswith(".1") and right["caseId"] == left["caseId"][:-1] + "2"
                and left["split"] == right["split"], "真假对错配")
        paired += left["status"] in observed and right["status"] in observed
        both += left["status"] == right["status"] == "passed"
    states = Counter(r["status"] for r in rows)
    judged = sum(states[s] for s in observed)
    planned, planned_pairs = len(rows), len(rows) // 2
    singles = [states["passed"], judged] if judged else None
    pairs = [both, paired] if paired else None
    return dict(plannedSingles=planned, plannedPairs=planned_pairs, states=dict(states),
                singles=singles, pairs=pairs,
                coverage=dict(attempted=[sum(bool(r["attempts"]) for r in rows), planned] if planned else None,
                              singles=[judged, planned] if planned else None,
                              pairs=[paired, planned_pairs] if planned_pairs else None),
                complete=dict(singles=singles if judged == planned else None,
                              pairs=pairs if paired == planned_pairs else None),
                attempts=dict(Counter(s for r in rows for s in r["attempts"])))
