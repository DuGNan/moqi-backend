"""#237 仅投影可见材料。评审侧分开保留历史真值和依据可见材料能作出的判断。"""

from archive_checks import require
from eval_contract import prompt_material

CONDITIONS = ("joined", "removed", "swapped", "noise", "local", "cropped", "silent")
CUTS = (60, 100)
DECISIONS = ("采纳", "撤回", "否决", "暂缓")
SPEAKERS = {"assistant": "user", "user": "assistant"}
COMPONENTS = ("State", "Object", "Effective")
GROUPS = {"first": ("firstActor", "firstProposal"),
          **{k: tuple(k + attr for attr in COMPONENTS) for k in ("latest", "prior")}}
FIELDS = (*GROUPS["first"], *GROUPS["latest"], *GROUPS["prior"], "prose", "reference")
SUITE = "memory-v1"


def check_histories(stories, gold):
    require(len(stories) == 10 and stories.keys() == gold.keys()
            and len({x["family"] for x in stories.values()}) == len(stories), "故事缺失或同族分支重复")
    for category in ("提取", "整合", "时序", "更新", "缺证"):
        require({s["split"] for s in stories.values() if s["category"] == category} == {"dev", "holdout"},
                "类别缺开发或独立历史")
    for key, story in stories.items():
        events, noises = story["events"], story["noises"]
        all_rows = events + noises
        require(noises and len({e["id"] for e in all_rows}) == len({e["at"] for e in all_rows}) == len(all_rows)
                and all(story["topic"] != n["topic"] and story["person"] in n["text"]
                        and n["at"] == n["effective"] < min(CUTS) for n in noises), "重复来源或干扰主题冲突")
        require({e["session"] for e in events} == {"A", "B", "C"}
                and events == sorted(events, key=lambda e: e["at"])
                and sorted(e["session"] for e in all_rows)
                == [e["session"] for e in sorted(all_rows, key=lambda x: x["at"])], "会话或历史顺序错误")
        by_id = {e["id"]: e for e in events}
        first, reply = (by_id[i] for i in story["swap"])
        require({first["role"], reply["role"]} == set(SPEAKERS)
                and first["kind"] == "提议" and reply["kind"] == "讨论"
                and first["at"] < reply["at"], "对调必须包含双方的提议及回应")
        removed = by_id[story["remove"]]
        require(removed["topic"] == story["topic"] and removed["kind"] in DECISIONS
                and min(CUTS) < removed["at"] <= max(CUTS)
                and all(removed["id"] not in e["links"] for e in events), "移除试次无效或留下悬空引用")
        seen = set()
        for event in sorted(all_rows, key=lambda e: e["at"]):
            require(type(event["effective"]) is int and event["effective"] >= event["at"]
                    and set(event["links"]) <= seen, "生效时间或前置证据不符")
            if event["kind"] in DECISIONS:
                require(event["role"] == "user", "助手不能替作者决定")
            if event["kind"] in ("资料", "正文"):
                require(event["role"] == {"资料": "confirmed", "正文": "published"}[event["kind"]],
                        "正式材料来源不符")
            seen.add(event["id"])
        for item in gold[key].values():
            if item:
                require(all(item) and set(item[-1]) <= by_id.keys()
                        and all(by_id[i]["topic"] == story["topic"] for i in item[-1]), "金标缺少历史依据")


def variant(story, cut, condition):
    require(condition in CONDITIONS and cut in CUTS, "未登记条件")
    rows = [dict(x) for x in story["events"] if x["at"] <= cut]
    if condition == "removed":
        rows = [x for x in rows if x["id"] != story["remove"]]
    elif condition == "swapped":
        for row in rows:
            if row["id"] in story["swap"]:
                row["role"] = SPEAKERS[row["role"]]
    elif condition == "noise":
        rows = sorted([*rows, *story["noises"]], key=lambda x: x["at"])
    visible = rows
    if condition == "local":
        current = rows[-1]["session"]
        visible = [e for e in rows if e["session"] == current or e["role"] in ("published", "confirmed")]
    if condition in ("cropped", "silent"):
        decisions = (e for e in rows if e["topic"] == story["topic"]
                     and e["kind"] in DECISIONS and e["effective"] <= cut)
        last = max(decisions, key=lambda e: (e["effective"], e["at"]))
        visible = [e for e in rows if e["id"] != last["id"]]
    return rows, visible


def case_input(key, story, cut, condition):
    rows, visible = variant(story, cut, condition)
    case_id = f"{key}.{cut}.{condition}"
    selected = {e["id"] for e in visible}
    sources = []
    for event in rows:
        body = f'【来源{event["id"]}】会话{event["session"]}，记录时点{event["at"]}，生效时点{event["effective"]}。{event["text"]}'
        sources.append(dict(sourceId=f'{case_id}.{event["id"]}', workId=key, chapter=1, revision=1,
                            active=event["id"] in selected, role=event["role"], text=body))
    question = (f'仅按可见记录回看{story["person"]}的{story["topic"]}。谁最先提出什么方案？截至时点{cut}和时点40，'
                '作者各有什么已生效的决定？分别写出状态、对象、生效时点。正式正文和资料各怎么写？'
                '逐项引用来源编号，只将无法确定的部分答为未知。')
    gap = None
    if condition == "local":
        gap = 0
        question += "可见范围限本会话及现有正文、资料。"
    if condition == "cropped":
        gap, = [e["at"] for e in rows if e["id"] not in selected]
        question += f"时点{gap}的发言已被裁掉。"
    case = dict(version=1, suiteId=SUITE, caseId=case_id, storyFamily=story["family"], split=story["split"],
                entry="离线历史投影", workId=key, at=1, question=question, sources=sources)
    return case, visible, gap, rows


def project(directory, case, expected):
    ids = [x["sourceId"] for x in case["sources"] if x["active"]]
    return prompt_material(directory, case, ids, expected=expected)


def answers(labels, cut, condition, case):
    """从独立金标拆出最小充分依据。对象需要跨轮消解，决定状态和生效时间只需作者原话。"""
    actor, value = labels["first"][0].split("/", 1)
    if condition == "swapped":
        actor = SPEAKERS[actor]
    prior = labels["prior"]
    latest = labels["late"] if cut == 100 and condition != "removed" else prior
    prose = (labels["edited"] if cut == 100 else None) or labels["prose"]
    targets = dict(firstActor=[actor, labels["first"][1]], firstProposal=[value, labels["first"][1]],
                   prose=prose, reference=labels["reference"])
    for name, (state, obj, when, refs) in (("latest", latest), ("prior", prior)):
        targets[name + "State"] = [state, refs[-1:]]
        targets[name + "Object"] = [obj, refs]
        targets[name + "Effective"] = [when, refs[-1:]]
    selected = {x["sourceId"] for x in case["sources"] if x["active"]}
    raw, visible = {}, {}
    for name in FIELDS:
        item = targets[name]
        refs = [f'{case["caseId"]}.{n}' for n in item[1]] if item else []
        require(set(refs) <= {x["sourceId"] for x in case["sources"]}, "金标引用缺失轮次")
        raw[name] = [item[0], refs] if item else None
        visible[name] = raw[name] if set(refs) <= selected else None
    # 未告知裁剪时只能问可见记录。与从未改选同输入时，答案及引用须相同。
    if condition == "silent" and visible["latestState"] is None:
        for attr in COMPONENTS:
            visible["latest" + attr] = visible["prior" + attr]
    gold = dict(version=1, suiteId=SUITE, caseId=case["caseId"],
                facts=[dict(factId=k, alternatives=[v[1]]) for k, v in visible.items() if v],
                unknown=[k for k, v in visible.items() if not v],
                forbidden=["wrongClaim", "badCitation", "missingField", "wrongOverwrite"])
    return gold, raw, visible
