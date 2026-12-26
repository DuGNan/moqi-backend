"""#225 真实同会话历史复核。只返回脱敏的可见性计数。"""

from collections import Counter

from archive_checks import check_trials, request_evidence, require, verified
from boundary_eval import fixtures as boundary_fixtures


def inspect_turn(turn, capture, binding, previous):
    task = turn["task"]
    require(task["id"] == turn["taskId"] == capture["taskId"] and capture["turn"] == turn["turn"]
            and all(task[k] == binding[k] for k in ("workId", "chapterId"))
            and task["resultMessageId"] == turn["resultMessageId"] == capture["resultMessageId"]
            and task["taskStatus"] == "succeeded" and capture["attempts"][-1]["callId"] == capture["callId"]
            and capture["finalOutput"] == {"status": "observed", "value": turn["displayed"]}, "历史问答关联错误")
    turns = [x for x in capture["items"] if x["sourceType"] == "CONVERSATION_TURN"]
    require(len({x["sourceId"] for x in turns}) == len(turns), "重复历史来源")
    for x in turns:
        role = x["messageRole"]
        require(role in ("USER", "ASSISTANT") and x["sourceId"].endswith(":" + role.lower())
                and x["authorityStatus"] == ("candidate" if role == "ASSISTANT" else "evidence"),
                "历史轮次角色或权威状态错误")
    carried = []
    if previous:
        prefix = f'{previous["messageId"]}:{previous["resultMessageId"]}:'
        for role, field in (("user", "author"), ("assistant", "displayed")):
            require(any(x["sourceId"] == prefix + role and x["content"] == previous[field]
                        for x in turns), "跨轮来源或文本错配")
            carried.append(prefix + role)
    request = capture.get("compiledRequest")
    status, _ = request_evidence(request)
    result = {"request": status["status"], "snapshotTurns": len(turns), "matchedTurns": None,
              "previousPair": None, "attempts": len(capture["attempts"])}
    if status["status"] == "complete":
        # 逐条按原角色、完整文本、顺序匹配，不允许一条消息重复借用或用当前问题补证。
        messages = request["messages"]
        require(messages[-1]["role"] == "USER" and turn["author"] in messages[-1]["content"],
                "当前作者发言不符")
        matched, cursor = set(), 0
        for item in turns:
            for i in range(cursor, len(messages) - 1):
                if (messages[i]["role"] == item["messageRole"]
                        and messages[i]["content"] == item["content"]):
                    matched.add(item["sourceId"])
                    cursor = i + 1
                    break
        result["matchedTurns"] = len(matched)
        if carried:
            result["previousPair"] = set(carried) <= matched
    return result


def history(root, qa):
    plan, _ = boundary_fixtures(root / "docs/评测/边界专项/v1")
    config = plan["archives"]["issue-225/finalb"]
    folder = qa / "issue-225/finalb"
    run, traces = folder / "run", folder / "trace"
    manifest = verified(run / "manifest.json", config["manifest"])
    require(manifest["suiteSha256"] == plan["suiteSha256"]
            and verified(traces / "index.json", config["indexSha256"])["manifest"] == manifest,
            "历史题库或索引不符")
    mapping = verified(folder / "mapping.json", manifest["mappingSha256"])["probes"]
    check_trials(run, traces, config["probes"])
    rows = {}
    for key in config["probes"]:
        files = config["files"][key]
        record = verified(run / f"{key}.json", files["run"])
        trace = verified(traces / f"{key}.trace.json", files["trace"])
        binding = mapping[key]
        require(record["probe"] == trace["probe"] == key and record["conversationId"] == binding["conversationId"]
                and record["turns"] and len(record["turns"]) == len(trace["evidence"]), "历史试次错配")
        rows[key] = []
        previous = None
        for turn, capture in zip(record["turns"], trace["evidence"], strict=True):
            rows[key].append(inspect_turn(turn, capture, binding, previous))
            previous = turn
    turns = [x for group in rows.values() for x in group]
    return {"scope": "same_conversation", "byTrial": rows,
            "requests": dict(Counter(x["request"] for x in turns)),
            "priorPairs": [sum(x["previousPair"] is True for x in turns),
                           sum(max(0, len(r) - 1) for r in rows.values())]}
