"""生成同一条件下的自然词法材料包与完整有效依据包。全程离线。"""

import hashlib
import os
from pathlib import Path
import subprocess
import zipfile

from rag_eval import measure, require
from run import read, write
from trace import frozen_ranking


def _index(rows):
    index = {row["id"]: row for row in rows}
    require(len(index) == len(rows), "重复样本")
    return index


def jobs(directory):
    plan = read(directory / "plan.json")
    inputs = _index(read(directory / "inputs.json"))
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
    return read(output / "ranking.json")


def pair(job, retrieval, gold):
    pool = _index(job["passages"])
    key = job["key"]
    require(key.split(".")[0] == gold["id"], "证据跨题")
    require(frozen_ranking({"retrieval": retrieval})["rankStatus"] == "observed"
            and retrieval["query"] == job["question"], "缺失排名或问题不符")
    by_chapter = {p["chapter"]: p for p in pool.values()}
    ids = []
    for hit in retrieval["top5"]:
        item = by_chapter[hit["chapterNo"]]
        require(hit["workId"] == hit["releaseId"] == hit["revisionNo"] == 1
                and hit["text"] == item["text"] and hit["revisionId"] == item["chapter"],
                "排序来源漂移")
        ids.append(item["id"])
    require(len(set(ids)) == len(ids), "重复命中")
    targets = gold["required"]
    conflict = set(gold["contradiction"]) & pool.keys()
    answerable = bool(targets) and set(targets) <= pool.keys() and not conflict
    kind = "answerable" if answerable else ("conflict" if conflict else "unknown")
    proof = [sid for sid in targets if sid in pool] + sorted(conflict)
    sources = {sid: dict(work=gold["id"], chapter=p["chapter"], role="published") for sid, p in pool.items()}
    facts = {"conclusion": {"alternatives": [targets]}}
    probe = {"at": job["at"], "gold": ["conclusion"] if answerable else []}

    def material(sid):
        return {"sourceIds": [sid], "supports": {"conclusion": [sid]} if sid in targets else {}}

    ranked = [dict(material(sid), rank=i) for i, sid in enumerate(ids, 1)]
    result = {"key": key, "kind": kind, "packets": {}}
    for arm, chosen in (("natural", ids), ("complete", proof)):
        packet = {"question": job["question"], "passages": [pool[sid] for sid in chosen]}
        result["packets"][arm] = packet
        result[arm] = measure(key, {"work": gold["id"]}, probe, facts, sources, ranked,
                              [material(sid) for sid in chosen])
        metrics = result[arm]["metrics"]
        if "modelInputCoverage" in metrics:
            metrics["packetCoverage"] = metrics.pop("modelInputCoverage")
        if conflict:
            result[arm]["conflictComplete"] = set(proof) <= set(chosen)
    return result


def breakdown(rows):
    groups = {}
    for row in rows:
        key = (row["split"], row["key"].split(".")[1], row["kind"])
        group = groups.setdefault(key, {"split": key[0], "condition": key[1], "kind": key[2],
                                        "trials": 0, "totals": {}, "insufficient": []})
        group["trials"] += 1
        if row["kind"] == "unknown":
            continue
        if row["kind"] == "answerable":
            pairs = dict(row["natural"]["metrics"])
            pairs["completePacketCoverage"] = row["complete"]["metrics"]["packetCoverage"]
            sufficient = pairs["packetCoverage"][0] == 1
        else:
            sufficient = row["natural"]["conflictComplete"]
            pairs = {"conflictComplete": [int(sufficient), 1]}
        if not sufficient:
            group["insufficient"].append(row["key"])
        for metric, (n, d) in pairs.items():
            total = group["totals"].setdefault(metric, [0, 0])
            total[0] += n
            total[1] += d
    return list(groups.values())


def experiment(directory, jar, output):
    output.mkdir(parents=True, exist_ok=False)
    rows = jobs(directory)
    write(output / "jobs.json", rows)
    rankings = _retrieve(jar, output)
    require([r["key"] for r in rankings] == [j["key"] for j in rows], "排名错配或缺试次")
    gold = _index(read(directory / "gold.json"))
    inputs = _index(read(directory / "inputs.json"))
    require(gold.keys() == inputs.keys(), "金标题号不符")
    pairs = []
    for job, ranking in zip(rows, rankings):
        key = job["key"].split(".")[0]
        row = pair(job, ranking["retrieval"], gold[key])
        row["split"] = inputs[key]["split"]
        pairs.append(row)
    result = {"mode": "offline-memory-lexical", "jarSha256": hashlib.sha256(jar.read_bytes()).hexdigest(),
              "strategy": sorted({r["retrieval"]["strategy"] for r in rankings}),
              "summary": breakdown(pairs), "pairs": pairs}
    write(output / "pairs.json", result)
    return result
