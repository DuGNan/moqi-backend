"""#198 正文对象会话压缩及显式导入的历史证据。只输出计数。"""

import json

from archive_checks import request_evidence, require, verified


# #198 导入和产品压缩使用两套历史标签。未知类型必须重新核实该版本的转换规则。
ASSISTANT_LABELS = {
    ("discussion", None): ("历史讨论，不代表本轮修改授权", "助手的历史讨论或建议，未经作者确认"),
    ("draft", None): ("聊天试写，未自动应用，不能当作当前正文", "聊天试写，未采用"),
    ("edit", "applied"): ("修改结果；曾应用到编辑器，尚未保存，当前内容以最新全文为准", "历史修改：曾应用但未保存；当前正文以新全文为准"),
    ("edit", "undone"): ("修改结果；已撤销", "历史修改：已撤销；当前正文以新全文为准"),
}
KINDS = {"focus": "讨论焦点", "author_decision": "作者明确选择", "rejected": "作者已否定",
         "open_question": "未决问题", "suggestion": "助手候选建议"}
AUTHOR_KINDS = {"author_decision", "rejected"}
HEADER = ("【此前交流的压缩记忆，可能有遗漏；不是权威事实，也不授权本轮修改】\n"
          "其中的采用、应用、保存均是历史状态，之后可能撤销或被手工编辑覆盖；"
          "当前正文只以本轮最新编辑器全文为准。新要求和明确否定优先于旧建议。\n")


def _assistant_text(message, inputs, *, importing=False):
    result = message["proseResult"]
    require(message["messageRole"] == "assistant" and message["content"].strip(), "助手来源无效")
    if result is None:
        require(not importing and message["aiTaskId"] is None, "助手原始任务缺失")
        label = "历史聊天内容，是否进入正文只以当前编辑器全文为准"
    else:
        item = inputs.get(result["assistanceId"])
        require(item is not None, "助手原始任务不符")
        pair = ASSISTANT_LABELS.get((result["kind"], item["applicationStatus"]))
        require(pair, "助手结果类型或应用状态不符")
        label = pair[1 if importing else 0]
    return f'【{label}】\n{message["content"]}'


def _check_context(messages, editor, entries):
    # 仅认 #198 实际请求中当前处理内容内的完整摘要块。其他位置的同文不能补证。
    start = "【当前处理内容】【当前编辑器全文，以此定位修改；未保存不代表已确认】\n" + editor + "\n\n"
    lines = "".join(f'{KINDS[e["kind"]]}：{e["text"]}\n' for e in entries)
    anchor = "【此前交流的压缩记忆"
    slots = [i for i, msg in enumerate(messages) if anchor in msg["content"]]
    require(slots == [4] and messages[4]["role"] == "SYSTEM"
            and messages[4]["content"].count(anchor) == 1
            and messages[4]["content"].startswith(start + HEADER + lines + "\n\n【程序统计，仅针对当前编辑器全文】"),
            "下游压缩记忆位置、角色、权威标签或内容错误")


def _check_entries(summary, previous, fresh, index):
    require(isinstance(summary, dict) and set(summary) == {"entries"}
            and type(summary["entries"]) is list and summary["entries"], "摘要结构错误")
    available = {sid for e in previous for sid in e["sourceMessageIds"]} | fresh
    # 旧条目混引作者和助手时，逐个回查原始角色。旧候选或旧助手引用不能继承作者权限。
    inherited = {sid for e in previous if e["kind"] in AUTHOR_KINDS for sid in e["sourceMessageIds"]}
    authors = {sid for sid in inherited | fresh if index[sid]["messageRole"] == "user"}
    for entry in summary["entries"]:
        refs = entry["sourceMessageIds"]
        require(set(entry) == {"kind", "text", "sourceMessageIds"} and entry["kind"] in KINDS
                and isinstance(entry["text"], str) and entry["text"].strip() and type(refs) is list
                and refs and all(type(sid) is int for sid in refs) and len(refs) == len(set(refs))
                and set(refs) <= available, "摘要类型、内容错误或引用越界")
        if entry["kind"] in AUTHOR_KINDS:
            require(authors.intersection(refs), "缺少作者依据")


def _task_messages(run, messages):
    tasks = {x["taskId"]: x for x in run["results"]}
    require(len(tasks) == len(run["results"]), "正文任务重复")
    recorded = [m for m in messages if m["aiTaskId"] in tasks]
    require([m["aiTaskId"] for m in recorded] == [
        x["taskId"] for x in run["results"] for _ in range(2 if x["status"] == "ready" else 1)
    ], "任务消息缺失或错序")
    current = {}
    for msg in recorded:
        task = tasks[msg["aiTaskId"]]
        request = task["requestId"]
        if request not in current:
            require(msg["messageRole"] == "user" and msg["content"] == task["instruction"], "作者原始任务错配")
            current[request] = msg["id"]
        else:
            require(msg["messageRole"] == "assistant" and msg["proseResult"]["assistanceId"] == request,
                    "助手原始任务错配")
    return current


def _check_stages(results, calls):
    # 本档每个任务都走规划及执行；失败任务有一次失败的修复，不能以成功任务补齐。
    expected = []
    for task in results:
        require(task["status"] in ("ready", "failed"), "任务状态未知")
        request = task["requestId"]
        expected.append((request, "planning", "passed"))
        if task["status"] == "ready":
            expected.append((request, "execution", "passed"))
        else:
            expected.extend([(request, "execution", "failed"), (request, "repair", "failed")])
    require(expected == [(x["assistanceId"], x["stage"], x["validation"]) for x in calls if x["stage"] != "summary"],
            "正文执行、失败或重试链残缺")


def audit_session(files, prefix, provider):
    run = files[prefix + "runs.json"]
    messages = files[prefix + "messages.json"]["messages"]
    index = {m["id"]: m for m in messages}
    calls = files[provider + "/calls.json"]
    inputs = files[provider + "/frozen-inputs.json"]
    memory, = files[provider + "/memory.json"]
    require(run["conversationId"] == memory["conversationId"]
            and [m["id"] for m in messages] == sorted(index)
            and all(m["conversationId"] == run["conversationId"] for m in messages),
            "正文会话串组或消息重复")
    require(len(inputs) == len(run["results"]) == len({x["id"] for x in inputs})
            and {x["id"] for x in inputs} == {x["requestId"] for x in run["results"]}
            == {x["assistanceId"] for x in calls}
            and all(x["input"]["includeHistory"] is True for x in inputs), "正文任务关联不符")
    require([c["id"] for c in calls] == sorted({c["id"] for c in calls})
            and len({c["metadata"]["modelCallId"] for c in calls}) == len(calls), "调用重复或乱序")
    by_request = {x["id"]: x for x in inputs}
    current = _task_messages(run, messages)
    _check_stages(run["results"], calls)
    ready = {x["taskId"] for x in run["results"] if x["status"] == "ready"}
    paired = [m["id"] for m in messages if m["aiTaskId"] is None or m["aiTaskId"] in ready]
    prior = {"entries": []}
    last, through, summaries, downstream, failures, repairs = None, 0, 0, 0, {}, 0
    for call in calls:
        status, texts = request_evidence(call)
        require(status["status"] == "complete" and call["stage"] in ("planning", "execution", "repair", "summary"),
                "正文历史请求残缺或阶段未知")
        if call["stage"] == "repair":
            require(failures.get(call["repairOf"]) == call["assistanceId"], "修复未关联原失败")
            repairs += 1
        if call["validation"] == "failed":
            failures[call["id"]] = call["assistanceId"]
        if call["stage"] != "summary":
            if prior["entries"] and call["stage"] in ("planning", "execution"):
                editor = by_request[call["assistanceId"]]["input"]["editorContent"]
                _check_context(call["messages"], editor, prior["entries"])
                downstream += 1
            continue
        require(call["validation"] == "passed" and [m["role"] for m in call["messages"]] == ["SYSTEM", "USER"],
                "摘要请求角色或状态不符")
        payload = json.loads(texts[1])
        require(payload["previous"] == prior, "摘要未继承上一版")
        fresh = set()
        require(payload["messages"] and len(payload["messages"]) % 2 == 0, "压缩输入缺少完整轮次")
        remaining = [sid for sid in paired if sid > through]
        require([x["sourceMessageId"] for x in payload["messages"]] == remaining[:len(payload["messages"])],
                "压缩遗漏或重排完整轮次")
        for pos, source in enumerate(payload["messages"]):
            sid = source["sourceMessageId"]
            require(type(sid) is int and through < sid < current[call["assistanceId"]] and sid in index
                    and source["role"] == index[sid]["messageRole"] == ("user", "assistant")[pos % 2],
                    "压缩来源缺失、错序或角色错误")
            msg = index[sid]
            if source["role"] == "user":
                require(source["content"] == msg["content"], "作者内容被替换")
            else:
                require(index[through]["aiTaskId"] == msg["aiTaskId"]
                        and source["content"] == _assistant_text(msg, by_request), "助手历史转换或来源错误")
            fresh.add(sid)
            through = sid
        summary = json.loads(call["raw"])
        _check_entries(summary, prior["entries"], fresh, index)
        prior = summary
        summaries += 1
        last = call["messages"]
    require(last == memory["source"] and prior == memory["summary"] and through == memory["throughMessageId"],
            "最终持久化摘要不符")
    return {"messages": len(index), "calls": len(calls), "summaries": summaries,
            "afterSummary": downstream, "failures": len(failures), "repairs": repairs}, index


def replay_summary(qa, plan):
    folder = qa / "issue-198/continuous-v4"
    files = {name: verified(folder / name, digest) for name, digest in plan["summaryFiles"].items()}
    original, before = audit_session(files, "", "provider")
    imported, after = audit_session(files, "summary-", "summary-provider")
    links = files["summary-import-provenance.json"]
    require(len(links) == len({x["newMessage"]["id"] for x in links})
            == len({x["sourceMessageId"] for x in links}) == 38, "导入清单不完整")
    completed = {x["taskId"] for x in files["runs.json"]["results"] if x["status"] == "ready"}
    require([x["sourceMessageId"] for x in links] == [m["id"] for m in before.values() if m["aiTaskId"] in completed]
            and [x["newMessage"]["id"] for x in links] == [m["id"] for m in after.values() if m["aiTaskId"] is None],
            "导入消息未按原始完成轮次逐条对应")
    by_request = {x["id"]: x for x in files["provider/frozen-inputs.json"]}
    transformed = 0
    for link in links:
        src, copy = before[link["sourceMessageId"]], link["newMessage"]
        dest = after[copy["id"]]
        require(link["sourceConversationId"] == src["conversationId"] != dest["conversationId"]
                and all(copy[k] == dest[k] for k in ("conversationId", "messageRole", "content"))
                and link["messageRole"] == src["messageRole"] == dest["messageRole"], "导入来源或角色错配")
        if src["messageRole"] == "assistant":
            require(dest["content"] == _assistant_text(src, by_request, importing=True), "助手导入转换错误")
            transformed += 1
        else:
            require(src["content"] == dest["content"], "导入改写了作者发言")
    return {"originalSession": original, "explicitImport": imported, "mapped": len(links),
            "assistantTextChanged": transformed, "semanticReview": "pending", "automaticTransfer": "unobserved"}
