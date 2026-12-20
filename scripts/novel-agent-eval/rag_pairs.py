"""生成同一条件下的自然、保留干扰补齐、纯净完整三组材料包。全程离线。"""

import hashlib
import json
import os
from pathlib import Path
import subprocess
import zipfile

from rag_eval import PLAN_SHA256, RANK_METRICS, check_metric, fixtures, measure, require
from run import write
from trace import frozen_ranking


# 首批三臂复算的独立信任起点。禁止从待验输出自动登记或更新。
FROZEN_SHA256 = "b54044d44dbd28c124eca39e9e3b8b38a264df4755ec4879242f543e4363dcf9"


def _index(rows):
    index = {row["id"]: row for row in rows}
    require(len(index) == len(rows), "重复样本")
    return index


def jobs(directory):
    plan, data = fixtures(directory)
    return _jobs(plan, data)


def _jobs(plan, data):
    inputs = _index(data["inputs"])
    require(plan["trials"] == 1 and plan["atRevision"] == 1 and
            plan["arms"] == ["natural", "supplemented", "complete"], "不支持的实验配置")
    require({k: v["split"] for k, v in inputs.items()} == plan["splits"], "故事划分不符")
    require(list(inputs) == plan["cases"], "预登记题号不一致")
    result = []
    for key, case in inputs.items():
        pool = _index(case["passages"])
        for condition, members in plan["conditions"].items():
            selected = [pool[k] for k in members + plan["padding"]]
            require(len(set(p["chapter"] for p in selected)) == len(selected)
                    and all(0 < p["chapter"] <= case["at"] for p in selected), "非法段落范围")
            result.append({"key": key + "." + condition, "question": case["question"],
                           "at": case["at"], "passages": selected})
    return result


def _retrieve(jar, output):
    libs = output / "lib"
    libs.mkdir()
    with zipfile.ZipFile(jar) as archive:
        for name in archive.namelist():
            if name.startswith("BOOT-INF/lib/") and name.endswith(".jar"):
                (libs / Path(name).name).write_bytes(archive.read(name))
    source = Path(__file__).with_name("RagProbe.java")
    subprocess.run(["javac", "-proc:none", "--release", "17", "-encoding", "UTF-8", "-cp", str(libs / "*"),
                    "-d", str(output), str(source)], check=True, timeout=90)
    subprocess.run(["java", "-Dfile.encoding=UTF-8", "-cp", os.pathsep.join([str(output), str(libs / "*")]),
                    "RagProbe", str(output / "jobs.json"), str(output / "ranking.json")], check=True, timeout=90)
    return (output / "ranking.json").read_bytes()


def _design(job, gold, plan):
    case, condition = job["key"].split(".")
    require(case == gold["id"], "证据跨题")
    members = plan["conditions"][condition]
    targets = gold["required"]
    conflict = set(gold["contradiction"]).intersection(members)
    if conflict:
        return "conflict", set(targets) | conflict
    if targets and set(targets) <= set(members):
        return "answerable", set(targets)
    # 缺证时保留当前条件全部题内线索，含相似事件和无关属性冲突，绝不补回已删除段落。
    return "unknown", set(members)


def _ranked_ids(job, retrieval, plan):
    pool = _index(job["passages"])
    require(frozen_ranking({"retrieval": retrieval})["rankStatus"] == "observed"
            and retrieval["query"] == job["question"] and retrieval["strategy"] == plan["strategy"], "缺失排名或问题不符")
    by_chapter = {p["chapter"]: p for p in pool.values()}
    ids = []
    for hit in retrieval["top5"]:
        require(hit["chapterNo"] in by_chapter, "排名章节不在条件内")
        item = by_chapter[hit["chapterNo"]]
        require(all(type(hit[k]) is int for k in ("workId", "releaseId", "revisionNo", "chapterId",
                                                   "revisionId", "chapterNo", "rank", "startOffset", "endOffset")),
                "排序字段类型错误")
        require(hit["workId"] == hit["releaseId"] == hit["revisionNo"] == 1
                and hit["text"] == item["text"] and hit["revisionId"] == hit["chapterId"] == item["chapter"]
                and hit["startOffset"] == 0 and hit["endOffset"] == len(item["text"].encode("utf-16-le")) // 2,
                "排序来源漂移")
        ids.append(item["id"])
    require(len(set(ids)) == len(ids), "重复命中")
    return ids


def pair(job, retrieval, gold, plan):
    key = job["key"]
    pool = _index(job["passages"])
    ids = _ranked_ids(job, retrieval, plan)
    kind, proof = _design(job, gold, plan)
    targets = gold["required"]
    supplemented = ids + [sid for sid in pool if sid in proof and sid not in ids]
    complete = [sid for sid in supplemented if sid in proof]
    require(proof and set(complete) == proof, "本条件必要材料不完整")
    sources = {sid: dict(work=gold["id"], chapter=p["chapter"], role="published") for sid, p in pool.items()}
    facts = {"conclusion": {"alternatives": [targets]}}
    probe = {"at": job["at"], "gold": ["conclusion"] if kind == "answerable" else []}

    def material(sid):
        return {"sourceIds": [sid], "supports": {"conclusion": [sid]} if sid in targets else {}}

    ranked = [dict(material(sid), rank=i) for i, sid in enumerate(ids, 1)]
    result = {"key": key, "kind": kind, "packets": {}, "split": plan["splits"][gold["id"]],
              "rankingStatus": "observed" if kind == "answerable" else "not_applicable"}
    # 排名只计一次。构造的包不能充当已观测的模型请求。
    initial = measure(key, {"work": gold["id"]}, probe, facts, sources, ranked, None)
    result["ranking"] = initial["metrics"]
    for arm, chosen in zip(plan["arms"], (ids, supplemented, complete)):
        result["packets"][arm] = {"question": job["question"], "passages": [pool[sid] for sid in chosen]}
        result[arm] = {"taskStatus": "missing", "metrics": _packet_metrics(kind, proof, chosen)}
    return result


def _packet_metrics(kind, proof, chosen):
    if kind == "unknown":
        return {}
    name = "conflictComplete" if kind == "conflict" else "packetCoverage"
    return {name: [int(proof <= set(chosen)), 1]}


def prompt_material(packet):
    """模型侧仅用原问题、章节和原文，避免固定 P1/P3 编号泄露角色。"""
    return {"question": packet["question"],
            "passages": [{"chapter": p["chapter"], "text": p["text"]} for p in packet["passages"]]}


def _check_packets(row, job, proof, arms):
    require(set(row["packets"]) == set(arms), "缺臂或多臂")
    pool = _index(job["passages"])
    ids = {}
    for arm in arms:
        packet = row["packets"][arm]
        chosen = _index(packet["passages"])
        require(packet["question"] == job["question"] and all(pool.get(k) == v for k, v in chosen.items()),
                "材料超出条件或题面不符")
        ids[arm] = list(chosen)
        for name, value in row[arm]["metrics"].items():
            check_metric(name, value, 1)
        require(row[arm]["taskStatus"] == "missing" and
                row[arm]["metrics"] == _packet_metrics(row["kind"], proof, chosen), "材料包分母或状态不符")
    natural, supplemented, complete = (ids[arm] for arm in arms)
    require(supplemented == natural + [sid for sid in pool if sid in proof and sid not in natural]
            and complete == [sid for sid in supplemented if sid in proof] and set(complete) == proof,
            "补齐或去干扰改变了其他材料")


def breakdown(rows, directory, rankings):
    """外部汇总必须重新读取可信预登记，不能按待汇总行自行缩小计划。"""
    plan, data = fixtures(directory)
    return _breakdown(rows, plan, data, rankings)


def _breakdown(rows, plan, data, rankings):
    jobs_by_key = {job["key"]: job for job in _jobs(plan, data)}
    gold = _index(data["gold"])
    require(set(gold) == set(plan["cases"]) and len(rows) == len(jobs_by_key)
            and {row["key"] for row in rows} == jobs_by_key.keys(), "预登记试次不符")
    require([r["key"] for r in rankings] == list(jobs_by_key), "排名错配或缺试次")
    retrievals = {r["key"]: r["retrieval"] for r in rankings}
    groups = {}
    for row in rows:
        job = jobs_by_key[row["key"]]
        case, condition = row["key"].split(".")
        kind, proof = _design(job, gold[case], plan)
        require(row["kind"] == kind and row["split"] == plan["splits"][case], "分组错配")
        _check_packets(row, job, proof, plan["arms"])
        ranked = _ranked_ids(job, retrievals[row["key"]], plan)
        require(ranked == [p["id"] for p in row["packets"]["natural"]["passages"]], "自然材料与排名不符")
        if kind == "answerable":
            positions = [i for i, sid in enumerate(ranked, 1) if sid in proof]
            hits = int(proof <= set(ranked))
            require(row["ranking"] == dict(recallAt5=[hits, 1], publishedRecallAt5=[hits, 1],
                                           precisionAt5=[len(positions), 5],
                                           reciprocalRank=[1 / positions[0] if positions else 0, 1]),
                    "排名与原始命中不符")
        key = (row["split"], condition, kind)
        group = groups.setdefault(key, {"split": key[0], "condition": condition, "kind": kind,
                                        "trials": 0, "totals": {}, "insufficient": [],
                                        "rankingStatus": "observed" if kind == "answerable" else "not_applicable",
                                        "taskStatus": "missing"})
        require(group["rankingStatus"] == row["rankingStatus"], "排名状态错配")
        group["trials"] += 1
        pairs = row["ranking"].copy()
        require(set(pairs) == (set(RANK_METRICS) if kind == "answerable" else set()), "排名指标错配")
        for arm in plan["arms"]:
            for name, pair_value in row[arm]["metrics"].items():
                pairs[f"{arm}.{name}"] = pair_value
                if arm == "natural" and not pair_value[0]:
                    group["insufficient"].append(row["key"])
        for metric, pair_value in pairs.items():
            check_metric(metric, pair_value, 5 if metric == "precisionAt5" else 1)
            total = group["totals"].setdefault(metric, [0, 0])
            total[0] += pair_value[0]
            total[1] += pair_value[1]
    require(all(sum(r["kind"] == kind for r in rows) == count
                for kind, count in plan["expected"].items()), "预登记分类分母不符")
    return list(groups.values())


def _build(jar):
    source = Path(__file__).with_name("RagProbe.java").read_bytes().replace(b"\r\n", b"\n")
    return {"jarSha256": hashlib.sha256(jar.read_bytes()).hexdigest(),
            "probeSha256": hashlib.sha256(source).hexdigest()}


def experiment(directory, jar, output):
    """新采集允许不同构建。产物本身无权声明属于既有冻结批次。"""
    plan, data = fixtures(directory)
    rows = _jobs(plan, data)
    build = _build(jar)
    output.mkdir(parents=True, exist_ok=False)
    write(output / "jobs.json", rows)
    raw = _retrieve(jar, output)
    require(_build(jar) == build, "采集期间构建漂移")
    result = _score(plan, data, rows, raw, build)
    write(output / "pairs.json", result)
    return result


def _score(plan, data, rows, raw, build):
    rankings = json.loads(raw)
    require([r["key"] for r in rankings] == [j["key"] for j in rows], "排名错配或缺试次")
    gold = _index(data["gold"])
    pairs = [pair(job, ranking["retrieval"], gold[job["key"].split(".")[0]], plan)
             for job, ranking in zip(rows, rankings)]
    changed = {right: [r["key"] for r in pairs if r["packets"][left] != r["packets"][right]]
               for left, right in zip(plan["arms"], plan["arms"][1:])}
    result = {"mode": "offline-memory-lexical", **build,
              "planSha256": PLAN_SHA256, "changedFromPrevious": changed,
              "rankingSha256": hashlib.sha256(raw).hexdigest(),
              "strategy": plan["strategy"], "revision": plan["revision"], "planned": len(rows),
              "summary": _breakdown(pairs, plan, data, rankings), "pairs": pairs}
    return result


def replay_frozen(directory, jar, archive):
    """只读复算。先核验原始字节和独立冻结清单，再从已验排名重建三臂。"""
    plan, data = fixtures(directory)
    raw = (directory / "frozen.json").read_bytes().replace(b"\r\n", b"\n")
    require(hashlib.sha256(raw).hexdigest() == FROZEN_SHA256, "冻结清单哈希不符")
    frozen = json.loads(raw)
    build = _build(jar)
    require(frozen["planSha256"] == PLAN_SHA256 and all(frozen[k] == v for k, v in build.items()),
            "冻结计划或构建不符")

    def checked(name):
        path = archive / f"{name}.json"
        require(path.is_file(), f"冻结文件缺失 {path.name}")
        content = path.read_bytes()
        require(hashlib.sha256(content).hexdigest() == frozen[name + "Sha256"], f"{path.name} 哈希不符")
        return content

    jobs = json.loads(checked("jobs"))
    require(jobs == _jobs(plan, data) and len(jobs) == frozen["planned"], "冻结试次不符")
    result = _score(plan, data, jobs, checked("ranking"), build)
    require(result == json.loads(checked("pairs")), "冻结成绩复算不一致")
    return result
