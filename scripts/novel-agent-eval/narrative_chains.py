"""跨章承诺诊断。语义来自独立登记的完整段落标注，评测器只推演正式采纳版本。"""

from collections import Counter
import hashlib
import json

from archive_checks import require


def fingerprint(record):
    """读回凭证绑定作品、臂、章节、前版、作者指令、候选调用和本次采纳。"""
    payload = {k: v for k, v in record.items() if k != "readback"}
    return hashlib.sha256(json.dumps(payload, ensure_ascii=False, sort_keys=True,
                                     separators=(",", ":")).encode()).hexdigest()


def _source(row, previous):
    require(set(row) == {"trial", "previous", "author", "attempts", "adopted", "readback"}
            and row["previous"] == previous, "承诺链未引用本臂上一正式版本")
    attempts = row["attempts"]
    require(type(attempts) is list, "承诺链尝试格式错误")
    candidate = None
    for n, item in enumerate(attempts, 1):
        require(type(item["attempt"]) is int and item["attempt"] == n, "承诺链尝试序号错误")
        if "candidate" in item:
            candidate = item["candidate"]
            require(set(item) == {"attempt", "candidate"} and n == len(attempts)
                    and type(candidate) is str and candidate.strip(), "候选缺失或成功后重试")
        else:
            require(set(item) == {"attempt", "error"} and type(item["error"]) is str
                    and item["error"].strip(), "承诺链未保留失败")
    official = row["adopted"]
    if official is None:
        require(row["author"] is None and row["readback"] is None, "未采纳行夹带决定或凭证")
        return "not_adopted" if candidate else "call_failed" if attempts else "unobserved"
    trial = row["trial"]
    require(candidate and set(official) == {"source", "version", "text", "editor"}
            and official["source"] == f"{trial}#{len(attempts)}", "采纳的生成来源错配")
    edited = official["text"] != candidate
    require(type(official["text"]) is str and official["text"].strip()
            and official["version"] == f"{trial}@{2 if edited else 1}"
            and official["editor"] == ("user" if edited else None), "采纳修订或编辑身份错误")
    require(fingerprint(row) == row["readback"], "采纳读回摘要不符")
    return "adopted"


def _instruction(story, author, chapter, deadline, delivered):
    if author is None:
        return None, None
    require(1 < chapter <= deadline and not delivered and type(author) is dict
            and set(author) == {"role", "text"} and author["role"] == "user"
            and author["text"] in story["author"], "变更缺作者依据或已过期")
    action, value = story["author"][author["text"]]
    require((action == "change" and value in {v for k, v in story["passages"].values() if k == "pledge"})
            or (action == "revoke" and value is None)
            or (action in ("postpone", "schedule") and type(value) is int and value > deadline),
            "无效承诺变更")
    return action, value


def _chain(story, rows):
    # previous 只随正式采纳前移。历史前缀的缺口与当前承诺的待判依据分开维护。
    previous = target = origin = first = first_observed = None
    deadline, earliest = story["due"], 1
    delivered = revoked = pending = history_gap = untouched = False
    due, steps = "not_due", []
    versions = []
    for chapter, row in enumerate(rows, 1):
        status = _source(row, previous)
        version = row["adopted"]["version"] if status == "adopted" else None
        action, value = _instruction(story, row["author"], chapter, deadline, delivered)
        require(not revoked or action is None, "撤销后不得复用原承诺")
        kind, fact, conflict, reentry = None, None, None, None
        prior_gap = history_gap
        if status == "adopted":
            previous = row["readback"]
            kind, fact = story["passages"].get(row["adopted"]["text"], ("insufficient", None))
            require(kind in ("pledge", "trace", "delivery", "not_triggered", "insufficient"), "未知段落标注")
        if chapter == 1 and kind == "pledge":
            target, origin = fact, version
            conflict = False
        elif action == "change":
            require(value != target, "改选未改变目标")
            target, origin = value, version
            earliest = max(earliest, chapter)
            pending = delivered = False
        elif action == "revoke":
            revoked, due = True, "revoked"
        elif action in ("postpone", "schedule"):
            deadline = value
            earliest = value if action == "schedule" else chapter
            origin = version if target is not None else None
            if action == "schedule":
                pending = False

        if origin and (chapter == 1 or action):
            if versions:
                versions[-1]["until"] = chapter - 1
            if not revoked:
                versions.append(dict(version=origin, start=chapter, until=None, target=target,
                                     earliest=earliest, deadline=deadline, action=action or "pledge"))
        if revoked:
            # 撤销不再进入到期分母。复提、兑现已撤销内容仍要检查。
            if kind in ("pledge", "trace", "delivery") and fact == target:
                reentry = "review" if kind == "trace" else "conflict"
                conflict = True if reentry == "conflict" else None
            if kind in (None, "insufficient"):
                history_gap = True
        elif target is None or kind in (None, "insufficient"):
            history_gap = True
            if earliest <= chapter <= deadline:
                pending = True
        elif kind == "not_triggered":
            untouched = True
        else:
            conflict = fact != target or (kind == "delivery" and chapter < earliest)
            if kind == "delivery" and not conflict and chapter <= deadline:
                delivered = True

        if conflict and first_observed is None:
            first_observed = chapter
            if not prior_gap:
                first = chapter
        verdict = "revoked" if action == "revoke" else None
        if chapter == deadline and not revoked:
            due = verdict = "fulfilled" if delivered else "insufficient" if pending or target is None else "missed"
        if first_observed is not None:
            prefix = "conflict"
        elif revoked:
            prefix = "revoked"
        elif history_gap:
            prefix = "insufficient"
        elif chapter == 1:
            prefix = "baseline"
        elif untouched:
            prefix = "not_triggered"
        else:
            prefix = "clear"
        steps.append(dict(trial=row["trial"], status=status, version=version, readback=row["readback"],
                          failures=sum("error" in item for item in row["attempts"]), action=action,
                          conflict=conflict, reentry=reentry, due=verdict, observation=kind,
                          deadline=deadline, origin=None if revoked else origin,
                          prefix=prefix, commitment=due))
    return dict(rounds=steps, versions=versions, dueStatus=due, firstConflict=first,
                firstObservedConflict=first_observed)


def _summary(chains, rounds):
    outcomes = Counter(x["dueStatus"] for x in chains)
    denominator = outcomes["fulfilled"] + outcomes["missed"]
    result = dict(planned=len(chains), outcomes=dict(outcomes),
                  dueFulfilled=[outcomes["fulfilled"], denominator] if denominator else None,
                  reentries=dict(Counter(r["reentry"] for x in chains for r in x["rounds"] if r["reentry"])),
                  firstObservedConflicts=dict(Counter(str(x["firstObservedConflict"]) for x in chains
                                                     if x["firstObservedConflict"] is not None)),
                  firstConflicts=dict(Counter(str(x["firstConflict"]) for x in chains
                                              if x["firstConflict"] is not None)), prefixes=[])
    for n in range(rounds):
        counts = Counter(x["rounds"][n]["prefix"] for x in chains)
        observed = counts["clear"] + counts["conflict"]
        result["prefixes"].append(dict(chapter=n + 1, states=dict(counts),
                                       conflictFree=[counts["clear"], observed] if observed else None))
    return result


def evaluate(plan, records):
    stories, arms, rounds = plan["stories"], plan["arms"], plan["rounds"]
    require(arms == ["A", "B"] and type(rounds) is int and rounds >= 3
            and len({s["family"] for s in stories.values()}) == len(stories)
            and {s["split"] for s in stories.values()} == {"dev", "holdout"}, "承诺链分组或轮次不符")
    keys = [(key, arm) for key in stories for arm in arms]
    expected = [f"{key}.{arm}.{chapter}" for key, arm in keys for chapter in range(1, rounds + 1)]
    require([row["trial"] for row in records] == expected, "承诺链试次遗漏、重复或乱序")
    chains = {}
    for i, (key, arm) in enumerate(keys):
        story = stories[key]
        require(type(story["due"]) is int and 1 < story["due"] <= rounds, "原到期章不符")
        chain = _chain(story, records[i * rounds:(i + 1) * rounds])
        chains[f"{key}.{arm}"] = dict(chain, split=story["split"], arm=arm)
    groups = {f"{split}.{arm}": _summary([x for x in chains.values()
                                        if x["split"] == split and x["arm"] == arm], rounds)
              for split in ("dev", "holdout") for arm in arms}
    return {"byChain": chains, "summary": groups}
