"""复用三套历史材料。词法、模拟向量、工具调用各自保留证据范围。"""

import hashlib
import json

from rag_eval import measure, require, summarize
from run import read
from score import probe_index
from trace import frozen_ranking


def _verified(path, expected):
    data = path.read_bytes()
    require(hashlib.sha256(data).hexdigest() == expected, f"归档哈希不符 {path.name}")
    return json.loads(data)


def lexical(directory, archive, config, suite):
    base = archive / "issue-208-v2/derived-t02"
    manifest = _verified(base / "run/manifest.json", config["manifest208"])
    require(manifest["suiteSha256"] == config["suite"], "历史题库版本不符")
    annotations = _verified(base / "annotations.json", config["annotations"])
    reviews = read(directory / "review208.json")
    probes = probe_index(suite)
    facts = {f["id"]: f for f in suite["facts"]}
    sources = {s["id"]: s for s in suite["sources"]}
    require(set(probes) == set(annotations) and set(reviews) ==
            {k for k, (case, _) in probes.items() if case["entry"] != "回复检查"}, "缺评或混入检查器")
    rows = []
    for key, links in reviews.items():
        case, probe = probes[key]
        a = annotations[key]
        row = measure(key, case, probe, facts, sources, a["retrieved"], a["modelInput"],
                      used=links, claims=a["finalClaims"], passed=a.get("taskPassed"))
        row["citation"] = a.get("citation")
        row["unknownHandled"] = a.get("unknownHandled")
        rows.append(row)
    result = summarize(rows)
    result.update(model=manifest["model"], build=manifest["configuration"]["codeSha"],
                  mode="cold-lexical", annotationHash=config["annotations"])
    return result


def hybrid(archive, config):
    captures = _verified(archive / "issue-224/provider-snapshots.json", config["captures224"])
    rows = []
    for key, capture in captures.items():
        snapshot = frozen_ranking(capture["snapshot"])
        require(snapshot["rankStatus"] == "observed", "混合排序缺测")
        retrieval = snapshot["retrieval"]
        require(retrieval["semantic"]["modelKey"] == "qa:vector", "模拟向量身份变化")
        messages = capture["request"]["messages"]
        for p in retrieval["top5"]:
            rows.append({"sample": key, "strategy": retrieval["strategy"], "rank": p["rank"],
                         "characters": len(p["text"]),
                         "wholePassage": any(p["text"] in m["content"] for m in messages),
                         "keySentence": any("钥匙在窗台。" in m["content"] for m in messages)})
    return {"mode": "mock-vector-and-provider", "rows": rows}


def _tool_turn(item, binding, at):
    ranking = frozen_ranking(item)
    top = ranking.get("retrieval", {}).get("top5")
    require(ranking["rankStatus"] == "observed", "初次排名缺测")
    for hit in top:
        require(hit["workId"] == binding["workId"] and hit["chapterNo"] <= at, "初次排名越界")
    trace = item.get("toolTrace", {})
    require(trace.get("status") == "observed" and trace["events"], "工具轨迹缺测")
    release = trace["events"][0]["entry"]["scope"]["releaseId"]
    require(all(p["releaseId"] == release for p in top), "排名发布不一致")
    messages = (item.get("compiledRequest") or {}).get("messages")
    steps = []
    for index, event in enumerate(trace["events"]):
        entry = event["entry"]
        scope = entry["scope"]
        require(event["version"] == index + 1 and (not index or
                entry["parent"] == trace["events"][index-1]["hash"]), "工具顺序错误")
        require(scope["workId"] == binding["workId"] and scope["chapterId"] == binding["chapterId"]
                and scope["maxChapterNo"] == at and scope["releaseId"] == release, "补查作用域错误")
        for step in entry["steps"]:
            step_row = {"stage": entry["stage"], "status": step["status"], "passages": []}
            for p in step["evidence"]:
                require(0 < p["chapterNo"] <= at, "补查越过章节")
                duplicate = any(h["revisionId"] == p["revisionId"] and h["startOffset"] == p["startOffset"]
                                and h["endOffset"] == p["endOffset"] for h in top)
                shown = None
                if messages and entry["stage"] == "DISCUSSION":
                    shown = any(p["text"] in m["content"] for m in messages)
                step_row["passages"].append({"alsoRanked": duplicate, "exactTextInRequest": shown})
            steps.append(step_row)
    return {"initialCount": len(top), "generationRequest": bool(messages), "steps": steps}


def tools(archive, config, suite):
    base = archive / "issue-225/finalb"
    manifest = _verified(base / "run/manifest.json", config["manifest225"])
    require(manifest["suiteSha256"] == config["suite"]
            and read(base / "trace/index.json")["manifest"] == manifest, "补查配置错配")
    bindings = _verified(base / "mapping.json", manifest["mappingSha256"])["probes"]
    probes = probe_index(suite)
    rows = {}
    trials = [probe + suffix for probe in config["tools"] for suffix in config["trialSuffixes"]]
    require(len(set(trials)) == len(trials), "重复工具试次")
    for key in trials:
        trace = read(base / f"trace/{key}.trace.json")
        record = read(base / f"run/{key}.json")
        case, probe = probes[key.split(".r")[0]]
        require(trace["probe"] == record["probe"] == key and record["at"] == probe["at"]
                and record["work"] == case["work"], "工具试次错配")
        require([e["taskId"] for e in trace["evidence"]] == [t["taskId"] for t in record["turns"]],
                "任务不一致")
        rows[key] = [_tool_turn(e, bindings[key], record["at"]) for e in trace["evidence"]]
    return {"mode": "historical-tools", "rows": rows}


def replay(root):
    directory = root / "docs/评测/RAG专项/v1"
    archive = root / ".local/qa-artifacts"
    config = read(directory / "plan.json")["historical"]
    suite = _verified(root / "docs/评测/小说Agent评测用例.v1.json", config["suite"])
    return {"lexical": lexical(directory, archive, config, suite),
            "hybrid": hybrid(archive, config), "tools": tools(archive, config, suite),
            "populatedKnowledge": None, "liveEmbedding": None}
