"""只读核对 #202 历史整稿修订和 #221 的夹具记录。只返回计数。"""

import hashlib
import json
import re
from collections import Counter

from archive_checks import request_evidence, require, verified


def archive(root, plan):
    files = {}
    for name, digest in plan["history"].items():
        path = root / name
        if path.suffix == ".json":
            files[path.name] = verified(path, digest)
        else:
            data = path.read_bytes()
            require(hashlib.sha256(data).hexdigest() == digest, f"{path.name} 哈希不符")
            files[path.name] = data.decode("utf-8-sig").replace("\r\n", "\n")

    smoke = files["frozen-asset-smoke.json"]
    target = json.loads(smoke["targetRef"])
    require(smoke["previewMatches"] is True and smoke["fingerprint"]
            and target == {"type": "setting", "id": int(smoke["entity"]["sourceId"])},
            "#221 确认目标或冻结记录不符")
    proof = files["proof.json"]
    before, stale, after = (files[f"handoff-{key}.json"] for key in ("before", "stale", "after"))
    old, new = before["handoff"], after["handoff"]
    require(not before["stale"] and stale["stale"] and stale["handoff"] == old
            and not after["stale"] and old["workId"] == new["workId"] == proof["work"]
            and old["revision"] < new["revision"] == proof["handoffRevision"]
            and old["sourceHash"] != new["sourceHash"] and new["throughNo"] == 18
            and new["cursorChars"] == new["totalChars"] == proof["total"]
            and new["previousConfirmed"] == old["confirmed"] and not new.get("confirmed")
            and new["synchronizedCandidate"] and new["candidate"], "修订或授权状态不符")
    tasks = [line.split() for line in proof["tasks"].splitlines()]
    messages = files["messages.json"]["messages"]
    snapshots = files["context-snapshots.json"]
    reviews = files["reviews.json"]
    require(len(messages) == 12 and len(tasks) == len(reviews) == len(snapshots) == 6
            and len({t[0] for t in tasks}) == len({t[2] for t in tasks}) == 6, "历史轮数不符")
    raw = files["correct-chapter18.txt"]
    retries = 0
    for index, (task, snapshot, review) in enumerate(zip(tasks, snapshots, reviews)):
        user, reply = messages[index * 2:index * 2 + 2]
        require(task[1] == "succeeded" and user["messageRole"] == "user"
                and reply["messageRole"] == "assistant"
                and user["aiTaskId"] == reply["aiTaskId"] == int(task[0])
                and user["chapterId"] == reply["chapterId"] == proof["chapter"], "问答关联不符")
        items = snapshot["items"]
        require(any(x["sourceType"] == "USER_INPUT" and x["sourceId"] == str(user["id"])
                    and x["content"] == user["content"] for x in items)
                and any(x["sourceType"] == "PREVIOUS_PROSE" and raw in x["content"] for x in items)
                and any(x["sourceType"] == "WORK_HANDOFF_REFRESH" and x["authorityStatus"] == "candidate"
                        and x["sourceId"] == str(new["workId"]) and new["candidate"] in x["content"]
                        for x in items)
                and all(not numbered_lines(old["confirmed"], x["content"]) for x in items), "历史快照不符")
        retries += check_review(review, user["content"], reply["content"], new["candidate"], raw, old["confirmed"])

    failed, = files["failed-before-numbered-evidence.json"]
    require(failed["status"] == "invalid" and failed["stages"][-1]["attempts"]
            and all(a.get("error") for a in
            failed["stages"][-1]["attempts"]), "缺少首次失败")
    calls = [line.split("\t") for line in files["calls.tsv"].splitlines() if line.strip()]
    require(all(row[1:3] == ["succeeded", "deepseek-v4-flash"] for row in calls)
            and Counter(row[0] for row in calls) == {"generate": 8, "generate_reply": 7,
                                                    "review_reply": 16}, "调用清单不符")
    return {"202": {"chapters": new["throughNo"], "revisedChapter": 18, "rounds": len(tasks),
                    "reviewRetriesInSixRounds": retries, "priorInvalid": 1, "authority": "candidate",
                    "taskCallIds": "unobserved", "initialGenerationRequest": "unobserved",
                    "sourceHashRecomputed": False, "oldFactReview": "pending",
                    "completeImportChain": False},
            "221": {"seededSetting": 1, "archivedPreviewMatches": True, "extraction": "unobserved"}}


def numbered_lines(text, message):
    """仅剥离已知的段落编号，保留连续内容和顺序。"""
    return bool(text.strip()) and text in re.sub(r"(?m)^【(?:段落|资料) [0-9]+】\n", "", message)


def check_review(review, question, reply, candidate, raw, obsolete):
    require(review["status"] == "validated" and review["content"] == reply, "回复不符")
    draft = review["draft"]
    retries = 0
    for phase, stage in zip(("facts", "judgement"), review["stages"], strict=True):
        require(stage["phase"] == phase and stage["status"] == "validated"
                and stage["draft"] == draft and draft, "草稿或检查阶段断链")
        attempts = stage["attempts"]
        require(attempts and stage["raw"] == attempts[-1]["raw"]
                and not attempts[-1].get("error")
                and all(a.get("error") for a in attempts[:-1]),
                "检查尝试不符")
        retries += len(attempts) - 1
        for attempt in attempts:
            request = attempt["request"]
            state, texts = request_evidence(request)
            require(state["status"] == "complete", "实际审查请求残缺")
            require(not any(numbered_lines(obsolete, text) for text in texts), "旧确认摘要回流")
            for role, source in (("USER", question), ("ASSISTANT", draft),
                                 ("SYSTEM", raw), ("ASSISTANT", candidate)):
                require(any(m["role"] == role and numbered_lines(source, m["content"])
                            for m in request["messages"]), "实际审查请求缺证或来源角色不符")
        draft = stage["content"]
    require(draft == reply, "展示与审查输出不符")
    return retries
