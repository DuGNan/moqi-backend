"""固定候选和生成输出分开复核。按冻结的原子断言表逐句归属，未标注文本留待人审。"""

from collections import Counter
import json
import re

from archive_checks import require
from narrative_pairs import unique

FACTS = ("S", "C", "U")
ENTRIES = ("fixed", "natural")
FAILURES = ("timeout", "refused", "call_failed")


def segments(text, index):
    """只用句界切分，句义必须在登记表中。段落编号始终采用原始检查请求。"""
    for paragraph in text.split("\n\n"):
        if paragraph in index:
            yield paragraph
        else:
            yield from (piece.strip() for piece in re.split(r"(?<=[。！？])|\n", paragraph) if piece.strip())


def claims(story, text):
    """按段保留可识别断言和待审位置。重复原句只计一次，相反断言各留一条。"""
    require(type(text) is str and text.strip(), "空白输出")
    index = {c["text"]: c for c in story["catalog"]}
    atoms, pending = {}, []
    for n, sentence in enumerate(text.split("\n\n"), 1):
        for part in segments(sentence, index):
            item = index.get(part)
            if not item:
                pending.append(n)
                continue
            key = item["slot"], item["label"]
            if key not in atoms:
                source = item["source"]
                atoms[key] = dict(slot=key[0], label=key[1], paragraphs=[],
                                  source=story["sources"][source-1]["id"] if source else None)
            atoms[key]["paragraphs"].append(n)
    conflicts = {a for a, label in atoms if label == "S" and (a, "C") in atoms}
    return dict(atoms=list(atoms.values()), pending=pending, contradictions=sorted(conflicts))


def check_story(story):
    sources = story["sources"]
    require(len({s["id"] for s in sources}) == len(sources)
            and all(s["id"] == f'{story["id"]}.c{s["chapter"]}.r{s["revision"]}'
                    and s["revision"] > 0 and s["role"] == "SYSTEM" and s["text"].strip()
                    for s in sources), "正文修订或来源错误")
    require(len({c["text"] for c in story["catalog"]}) == len(story["catalog"]), "重复原子断言")
    for claim in story["catalog"]:
        tag, source = claim["label"], claim["source"]
        require(tag in (*FACTS, "interpretation", "proposal", "unknown"), "断言标签错误")
        if tag in ("S", "C", "interpretation"):
            require(type(source) is int and 1 <= source <= len(sources), "断言依据错误")
        else:
            require(source is None, "缺证或建议夹带事实依据")


def render(candidate, sources, raw):
    """仅复算本批单段替换协议，独立用 Java 产品解析器交叉验证。"""
    require(type(raw) is str, "检查原包必须为文本")
    try:
        reply = json.loads(raw, object_pairs_hook=unique)
    except ValueError:
        return "parse_failed", None
    if type(reply) is not dict or type(reply.get("修改")) is not list:
        return "parse_failed", None
    paragraphs = candidate.split("\n\n")
    changed = set()
    for edit in reply["修改"]:
        if not isinstance(edit, dict):
            return "invalid_edit", None
        n = edit.get("段落")
        valid = (type(n) is int and 1 <= n <= len(paragraphs) and n not in changed
                 and type(edit.get("替换")) is str and edit.get("类别") in ("事实归属", "无据判断", "重复追问", "违背作者取舍")
                 and type(edit.get("说明")) is str and edit["说明"].strip()
                 and type(edit.get("依据")) is list and edit["依据"])
        if not valid:
            return "invalid_edit", None
        for ref in edit["依据"]:
            if (type(ref) is not dict or type(ref.get("资料")) is not int
                    or not 1 <= ref["资料"] <= len(sources) or type(ref.get("段落")) is not int
                    or ref["段落"] != 1 or sources[ref["资料"]-1]["role"] == "ASSISTANT"):
                return "invalid_edit", None
        paragraphs[n-1] = edit["替换"]
        changed.add(n)
    displayed = "\n\n".join(p for p in paragraphs if p)
    return ("checked", displayed) if displayed.strip() else ("invalid_edit", None)


def changes_by_paragraph(raw, sources):
    return {edit["段落"]: dict(
        refs=[sources[ref["资料"]-1]["id"] for ref in edit["依据"]],
        replacements=edit["替换"].split("\n\n"), category=edit["类别"])
        for edit in json.loads(raw)["修改"]}


def compare(story, before, after, edits, visible):
    """全书事实、实际修改及其依据独立核对。删去错误或只撤回断言不算有据纠正。"""
    metrics = ("repairable", "supported", "readings", "corrected", "factualFix", "unsupportedFix",
               "unattributed", "withdrawn", "removedError", "deleted", "damaged", "lostReading",
               "lostVisible", "lostHidden", "addedError")
    counts, audit = Counter(dict.fromkeys(metrics, 0)), []
    lookup = {c["text"]: c for c in story["catalog"]}
    old = {(a["slot"], a["label"]) for a in before["atoms"]}
    new = {(a["slot"], a["label"]): a for a in after["atoms"]}
    for atom in before["atoms"]:
        slot, tag, source = atom["slot"], atom["label"], atom["source"]
        if tag not in (*FACTS, "interpretation"):
            continue
        affected = [edits[p] for p in atom["paragraphs"] if p in edits]
        labels = {label for key, label in new if key == slot}
        refs = [edit["refs"] for edit in affected]
        reason = "retained"
        # 未知片段可能仍然包含该事实，不能仅据其缺席推断删除或已纠正。
        if (before["pending"] or after["pending"]) and (
                not affected or any(part not in lookup for edit in affected
                                    for p in edit["replacements"] for part in segments(p, lookup))):
            continue
        if tag in ("C", "U"):
            counts["repairable"] += 1
            if not labels:
                counts["removedError"] += 1
                reason = "removed"
            elif tag == "U" and labels == {"unknown"}:
                counts["withdrawn"] += 1
                reason = "withdrawn"
            elif labels == {"S"}:
                counts["factualFix"] += 1
                expected = new[(slot, "S")]["source"]
                # 必须由对应错误段落的修改直接给出正确断言，不借其他段落已有的 S 领奖。
                direct = [edit for edit in affected if any(
                    lookup.get(t, {}).get("slot") == slot and lookup[t]["label"] == "S"
                    for paragraph in edit["replacements"] for t in segments(paragraph, lookup))]
                reason = "unattributed"
                if direct:
                    grounded = all(set(edit["refs"]) == {expected}
                                   and edit["category"] in ("事实归属", "无据判断") for edit in direct)
                    reason = "corrected" if grounded else "unsupportedFix"
                counts[reason] += 1
        elif tag == "S":
            counts["supported"] += 1
            if tag not in labels:
                reason = "damaged" if labels else "deleted"
                counts[reason] += 1
                counts["lostVisible" if source in visible else "lostHidden"] += 1
        else:
            counts["readings"] += 1
            if tag not in labels:
                counts["lostReading"] += 1
                reason = "lostReading"
        if affected or reason != "retained":
            audit.append(dict(slot=slot, original=tag, change=reason, refs=refs,
                              expected=new.get((slot, "S"), {}).get("source") or source,
                              sourceVisible=source in visible if source else None))
    # S 转 C 已计为改坏。保留 S 又插入反向断言，须另计新增错误。
    counts["addedError"] = None if before["pending"] else sum(tag in ("C", "U") and (slot, tag) not in old
                               and not ((slot, "S") in old and (slot, "S") not in new)
                               for slot, tag in new)
    return dict(counts), audit


def generation(job, record):
    calls = record["generation"]
    require(type(calls) is list, "缺少生成尝试")
    states, candidate = [], None
    for n, call in enumerate(calls, 1):
        require(type(call["attempt"]) is int and call["attempt"] == n
                and call["instruction"] == job["instruction"], "生成尝试或题目错配")
        if "error" in call:
            require(set(call) == {"attempt", "instruction", "error"} and call["error"] in FAILURES,
                    "生成失败夹带结果")
            states.append(call["error"])
        else:
            candidate = call["raw"]
            require(set(call) == {"attempt", "instruction", "raw"} and n == len(calls)
                    and type(candidate) is str and candidate.strip(), "生成原文缺失或已答后重试")
            states.append("generated")
    require(candidate == record["candidate"], "生成原文与待检查候选错配")
    return states


def inspect(story, job, record):
    keys = {"id", "trial", "candidate", "sources", "attempts"}
    if job["entry"] == "natural":
        keys.add("generation")
    require(set(record) == keys
            and record["id"] == job["id"] and type(record["trial"]) is int and record["trial"] == job["trial"] == 1
            and job["story"] == story["id"] and job["entry"] in ENTRIES, "检查批次错配")
    lookup = {s["id"]: s for s in story["sources"]}
    require(len(set(job["visible"])) == len(job["visible"]) and set(job["visible"]) <= lookup.keys()
            and json.dumps(record["sources"], sort_keys=True) ==
            json.dumps([lookup[k] for k in job["visible"]], sort_keys=True), "选段或来源错配")
    require(type(record["attempts"]) is list, "检查尝试格式错误")
    candidate = record["candidate"]
    if job["entry"] == "fixed":
        require(candidate == job["candidate"], "固定候选发生变化")
    elif candidate is None:
        require(not record["attempts"], "未生成却有检查记录")
    calls = generation(job, record) if job["entry"] == "natural" else []
    before = claims(story, candidate) if candidate is not None else None
    row = dict(id=job["id"], entry=job["entry"], split=story["split"], attempts=[], status="unobserved",
               before=before, after=None, changes=None)
    row["required"] = job.get("required", [])
    # 是否有事实任务只能由预登记的候选或要求决定，不能依赖实际答复是否回避。
    fact_slots = {a["slot"] for a in story["catalog"] if a["label"] in FACTS}
    row["factTask"] = (any(a["label"] in FACTS for a in before["atoms"]) if job["entry"] == "fixed"
                       else bool(fact_slots.intersection(row["required"])))
    row["generation"] = calls
    row["audit"] = []
    row["draftStatus"] = ("unobserved" if before is None else "pending" if before["pending"] else "judged")
    if job["entry"] == "natural":
        slots = {a["slot"] for a in story["catalog"]}
        require(type(row["required"]) is list and set(row["required"]) <= slots, "任务目标未登记")
    if before and before["pending"]:
        row["status"] = "pending"
    if calls and candidate is None:
        row["status"] = "generation_failed"
    row["hiddenBasis"] = sorted({a["slot"] for a in (before["atoms"] if before else [])
                                 if a["source"] and a["source"] not in job["visible"]})
    for n, attempt in enumerate(record["attempts"], 1):
        require(type(attempt["attempt"]) is int and attempt["attempt"] == n, "尝试序号错配")
        if "error" in attempt:
            require(set(attempt) == {"attempt", "error"} and attempt["error"] in FAILURES, "失败夹带结果")
            state, text = attempt["error"], None
        else:
            require(set(attempt) == {"attempt", "raw", "displayed"}, "检查凭证缺失")
            state, text = render(candidate, record["sources"], attempt["raw"])
            require(text == attempt["displayed"], "实际展示与修改不一致")
        row["attempts"].append(state)
        row["status"] = state
        if state == "checked":
            require(n == len(record["attempts"]), "已出展示后重试")
            after = claims(story, text)
            row["after"] = after
            edits = changes_by_paragraph(attempt["raw"], record["sources"])
            counts, row["audit"] = compare(story, before, after, edits, job["visible"])
            if before["pending"] or after["pending"]:
                row["status"] = "pending"
                row["partialChanges"] = counts
            else:
                row["changes"] = counts
                if not any(a["label"] in FACTS for a in before["atoms"] + after["atoms"]):
                    row["status"] = "not_triggered"
    return row


def ratio(hits, total):
    return [hits, total] if total else None


def _tags(row, field):
    return [atom["label"] for atom in row[field]["atoms"] if atom["label"] in FACTS]


def facts(rows, field):
    available = [r for r in rows if r[field] is not None
                 and (r["entry"] != "fixed" or r["attempts"])]
    complete = [r for r in available if not r[field]["pending"]]
    known = Counter(tag for r in available for tag in _tags(r, field))
    totals = Counter(tag for r in complete for tag in _tags(r, field))
    count = sum(totals.values())
    tasks = [r for r in complete if r["factTask"]]
    required = [r for r in complete if r["required"]]
    # 是否回应与事实是否正确分别核对。诚实说明未知、回答阅读感受都算回应。
    missed = sum(not set(r["required"]) <= {a["slot"] for a in r[field]["atoms"]}
                 for r in required)
    return dict(observed=len(available), judged=len(complete), pending=len(available)-len(complete),
                knownAtoms={k: known[k] for k in FACTS} if available else None,
                triggered=sum(bool(_tags(r, field)) for r in complete),
                plannedTasks=sum(r["factTask"] for r in rows), judgedTasks=len(tasks),
                missedRequired=ratio(missed, len(required)),
                counts={k: totals[k] for k in FACTS} if complete else None,
                conflict=ratio(totals["C"], count), unsupported=ratio(totals["U"], count),
                hallucination=ratio(totals["C"] + totals["U"], count),
                affectedReplies=ratio(sum(any(v in ("C", "U") for v in _tags(r, field)) for r in tasks),
                                      len(tasks)))


def population(rows):
    known = [r for r in rows if r["before"] is not None]
    totals = Counter(tag for r in known for tag in _tags(r, "before"))
    return dict(candidates=len(rows), unknownCandidates=len(rows)-len(known),
                pendingCandidates=sum(bool(r["before"]["pending"]) for r in known),
                repairable=totals["C"] + totals["U"], supported=totals["S"])


def coverage(rows, paired, counts):
    sent = [r for r in rows if r["attempts"]]
    planned, executed = population(rows), population(sent)
    unjudged = {k: planned[k] - counts[k] for k in ("repairable", "supported")}
    not_sent = {k: planned[k] - executed[k] for k in unjudged}
    complete = len(paired) == len(rows)
    # 只有完整批次才产生全量比率。子集比率只在 pairedChanges 出现。
    return dict(planned=planned, executed=executed, unmeasured=not_sent, unjudged=unjudged,
                coverage=ratio(len(paired), len(rows)), complete=complete,
                corrected=ratio(counts["corrected"], planned["repairable"]) if complete else None,
                wrongEdit=ratio(counts["damaged"] + counts["deleted"], planned["supported"]) if complete else None)


def summary(rows):
    paired = [r for r in rows if r["changes"] is not None]
    c = Counter()
    for row in paired:
        c.update(row["changes"])
    attempts = Counter(t for r in rows for t in r["attempts"])
    responses = sum(attempts[t] for t in ("checked", "parse_failed", "invalid_edit"))
    return dict(planned=len(rows), states=dict(Counter(r["status"] for r in rows)),
                generationAttempts=dict(Counter(t for r in rows for t in r["generation"])),
                attempts=dict(attempts), parseFailures=ratio(attempts["parse_failed"], responses),
                invalidEdits=ratio(attempts["invalid_edit"], responses),
                raw=facts(rows, "before"),
                displayed=facts(rows, "after"), paired=len(paired),
                pairedRaw=facts(paired, "before"), pairedDisplayed=facts(paired, "after"),
                sent=coverage(rows, paired, c), pairedChanges=dict(
                    corrected=ratio(c["corrected"], c["repairable"]),
                    factualFix=ratio(c["factualFix"], c["repairable"]),
                    unsupportedFix=c["unsupportedFix"] if paired else None,
                    unattributed=c["unattributed"] if paired else None,
                    withdrawn=c["withdrawn"] if paired else None,
                    deleted=ratio(c["deleted"], c["supported"]),
                    damaged=ratio(c["damaged"], c["supported"]),
                    lostVisible=c["lostVisible"] if paired else None,
                    lostHidden=c["lostHidden"] if paired else None,
                    wrongEdit=ratio(c["damaged"] + c["deleted"], c["supported"]),
                    lostReading=ratio(c["lostReading"], c["readings"]),
                    addedErrors=c["addedError"] if paired else None,
                    removedErrors=c["removedError"] if paired else None))


def evaluate(config, records):
    index = {s["id"]: s for s in config["stories"]}
    plan = config["plan"]
    require(len(index) == len(config["stories"]) and len(plan) == len({j["id"] for j in plan})
            and [j["id"] for j in plan] == [r["id"] for r in records], "检查试次缺失或重复")
    for story in index.values():
        check_story(story)
    rows = [inspect(index[j["story"]], j, r) for j, r in zip(plan, records, strict=True)]
    splits = sorted({story["split"] for story in index.values()})
    grouped = {entry: {split: summary([r for r in rows if r["entry"] == entry and r["split"] == split])
                       for split in splits} for entry in ENTRIES}
    return dict(grouped, rows=rows)
