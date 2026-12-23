"""只读接入受控产品归档。核验原生候选响应及人工标注，不授予端到端通过。"""

import hashlib

from archive_checks import require, verified
from knowledge_eval import assess
from knowledge_probe import digest


def offsets(text, evidence):
    # 产品 Evidence 使用 Java UTF-16 半开区间，转换到金标的 Unicode 码点。
    left, right = evidence["startOffset"], evidence["endOffset"]
    data = text.encode("utf-16-le")
    require(type(left) is type(right) is int and 0 <= left < right <= len(data) // 2, "产品区间越界")
    start = len(data[:left * 2].decode("utf-16-le"))
    end = len(data[:right * 2].decode("utf-16-le"))
    require(text[start:end] == evidence["text"], "产品引用与冻结原文不符")
    return start, end


def fingerprint(batch, text, revision_version):
    """与 KnowledgeExtractionServiceImpl 的两种来源指纹保持一致。"""
    revision = batch.get("sourceProseRevisionId")
    if revision is None:
        content = f'{batch["generationId"]}:{batch["sourceContentRevision"]}:{text}'
    else:
        require(type(revision_version) is int and revision_version >= 0, "缺少修订实体版本")
        content = f"revision:{revision}:{revision_version}:{hashlib.sha256(text.encode()).hexdigest()}"
    return hashlib.sha256(content.encode()).hexdigest()


def candidates(record, source, text, version):
    batch = record["batch"]
    require(batch["workId"] == record["workId"] and batch["batchStatus"] == "ready"
            and batch["extractorVersion"] == "story-knowledge-extractor-v1"
            and all(type(batch[k]) is int and batch[k] > 0 for k in
                    ("workId", "id", "chapterId", "aiTaskId", "agentRunId", "generationId"))
            and type(batch["sourceContentRevision"]) is int
            and (batch.get("sourceProseRevisionId") is None) == (version == 1)
            and batch["sourceFingerprint"] == fingerprint(batch, text, record.get("revisionVersion")),
            "抽取批次或来源路径不符")
    items = batch["candidates"]
    labels = record["annotations"]
    require(len(items) == len(labels) == batch["candidateCount"]
            and {str(c["id"]) for c in items} == set(labels), "候选分母或人工标注缺失")
    rows = []
    for item in items:
        label = labels[str(item["id"])]
        require(item["batchId"] == batch["id"] and item["candidateStatus"] in ("pending", "conflict", "duplicate")
                and digest(item) == label["candidateSha256"] and len(label["fact"]) == 4,
                "候选版本或人工引用不符")
        start, end = offsets(text, item["evidence"])
        rows.append([*label["fact"], source, start, end, item["candidateStatus"]])
    return rows


def replay_capture(path, pin, plan_sha, plan, inputs, gold):
    """pin 由独立保管的归档清单提供。缺失试次保留，不能替换为模拟记录。"""
    data = verified(path, pin)
    require(data["planSha256"] == plan_sha and data["backendCommit"] == plan["version"]["backend"],
            "产品采集版本不符")
    entries = data["records"]
    require(all(type(r["version"]) is int for r in entries), "版本类型错误")
    index = {(r["trial"], r["version"]): r for r in entries}
    expected = {(t["id"], v) for t in plan["trials"] for v in (1, 2, 3)}
    require(len(index) == len(entries) and set(index) <= expected, "产品采集试次重复或越界")
    result, works, batches, revisions = {}, {}, set(), set()
    chapters, tasks, runs = {}, set(), set()
    for trial in plan["trials"]:
        key, story, arm = trial["id"], trial["story"], trial["arm"]
        result[key] = []
        for version in (1, 2, 3):
            record = index.get((key, version))
            if record is None:
                result[key].append({"status": "unobserved"})
                continue
            source = f"{story}.v{version}.text"
            text = inputs[story]["versions"][version - 1][source]
            require(record["content"] == text and type(record["workId"]) is int and record["workId"] > 0
                    and record["workId"] == works.setdefault(key, record["workId"])
                    and len(works) == len(set(works.values())), "原文或作品隔离不符")
            if "failure" in record:
                require(set(record) == {"trial", "version", "workId", "content", "failure"}
                        and record["failure"] in ("call_failed", "not_triggered", "evaluator_failed", "pending"),
                        "失败记录夹带成绩或状态无效")
                result[key].append({"status": record["failure"], "metrics": None})
                continue
            if arm == "raw":
                require("preload" not in record and "batch" in record, "抽取臂夹带预装")
                rows = candidates(record, source, text, version)
                batch = record["batch"]
                require(batch["id"] not in batches and batch["aiTaskId"] not in tasks
                        and batch["agentRunId"] not in runs
                        and batch["chapterId"] == chapters.setdefault(key, batch["chapterId"]),
                        "多个采集记录复用批次、任务或串章")
                tasks.add(batch["aiTaskId"])
                runs.add(batch["agentRunId"])
                batches.add(batch["id"])
                if version > 1:
                    revision = batch["sourceProseRevisionId"]
                    require(revision and revision not in revisions, "修订重复")
                    revisions.add(revision)
                result[key].append(assess(rows, inputs[story], gold[story], version, plan["kinds"]))
            else:
                require("batch" not in record and "preload" in record, "预装臂路径不符")
                receipt = record["preload"]
                required = gold[story]["versions"][version-1]["required"]
                require(receipt["workId"] == record["workId"] and receipt["rows"] == required
                        and len(set(receipt["targetRefs"])) == len(receipt["targetRefs"]) == len(required)
                        and all(receipt["targetRefs"]), "预装凭证或事实不符")
                result[key].append({"status": "receipt_checked", "metrics": None})
    return {"candidateDiagnostics": result, "archiveSha256": pin, "livePairs": "unobserved",
            "readback": "unobserved", "requests": "unobserved", "completeImportChain": False}
