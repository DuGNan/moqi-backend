"""从固定计划采集或重放 #236 的合成诊断，私有归档仅显式启用。"""

import argparse
import hashlib
import json
from pathlib import Path

from archive_checks import require, verified
from knowledge_archive import archive
from knowledge_capture import replay_capture
from knowledge_eval import evaluate
from knowledge_probe import simulate
from knowledge_pin import PLAN_SHA


def validate(plan, inputs, gold):
    trials = plan["trials"]
    require(set(inputs) == set(gold) == set(plan["denominators"])
            and len(trials) == 2 * len(inputs)
            and {t["id"] for t in trials} == {f"{k}.{a}.r1" for k in inputs for a in ("raw", "seed")}
            and all(t["id"] == f'{t["story"]}.{t["arm"]}.r1' for t in trials), "故事或双臂不符")
    for key, story in inputs.items():
        require(len({t["split"] for t in trials if t["story"] == key}) == 1, "分组不一致")
        proof = gold[key]["equivalence"]
        if proof:
            require(proof["proof"].strip() and proof["alias"] != proof["value"]
                    and any(row[0] == proof["kind"] and row[2] == proof["value"] for row in
                            gold[key]["versions"][proof["version"] - 1]["required"]), "等价证明缺失")
        require(len(story["versions"]) == len(gold[key]["versions"]) == len(plan["denominators"][key]) == 3,
                "修订数量错误")
        texts = set()
        for v, sources in enumerate(story["versions"], 1):
            labels = gold[key]["versions"][v - 1]
            texts.add(sources[f"{key}.v{v}.text"])
            required, forbidden = labels["required"], labels["forbidden"]
            require(len(required) == len({x[0] for x in required}) == plan["denominators"][key][v-1]
                    and sorted(x[0] for x in forbidden) == sorted(plan["kinds"])
                    and {x[0] for x in required} <= set(plan["kinds"])
                    and not {tuple(x[:4]) for x in required} & {tuple(x[:4]) for x in forbidden},
                    "事实分母或禁止项不符")
            for rows in (required, forbidden):
                for kind, subject, value, time, source, start, end, status in rows:
                    role = source.split(".")[-1]
                    require(role in {"confirmed": ("text",), "guess": ("text", "guess"),
                                     "suggestion": ("assistant",), "pending": ("candidate",)}[status]
                            and source == f"{key}.v{v}.{role}" and 0 <= start < end <= len(sources[source])
                            and (status == "confirmed") == (rows is required)
                            and all(w in sources[source][start:end] for w in (subject, value, time)),
                            "金标来源或身份不符")
        require(len(texts) == 3, "同一原文不能当成新修订")


def fixtures(folder):
    plan = verified(folder / "plan.json", PLAN_SHA, tracked=True)
    for name, digest in plan["rules"].items():
        data = Path(__file__).with_name(name).read_bytes().replace(b"\r\n", b"\n")
        require(hashlib.sha256(data).hexdigest() == digest, f"{name} 规则已变化")
    inputs, gold = [verified(folder / f"{name}.json", plan[name], tracked=True)
                    for name in ("inputs", "gold")]
    validate(plan, inputs, gold)
    return plan, inputs, gold


def collect(plan, inputs, gold):
    return [simulate(t["id"], inputs[t["story"]], plan["config"]["veto"],
                     gold[t["story"]]["versions"] if t["arm"] == "seed" else None)
            for t in plan["trials"]]


def run(folder, qa=None, *, replay=None, capture=None, capture_sha=None):
    plan, inputs, gold = fixtures(folder)
    historical = archive(qa, plan) if qa is not None else None
    if replay:
        stored = json.loads(replay.read_bytes())
        require(stored["planSha256"] == PLAN_SHA, "离线计划不符")
        records = stored["offline"]["syntheticRecords"]
    else:
        records = collect(plan, inputs, gold)
    results = evaluate(plan, inputs, gold, records)
    results["syntheticRecords"] = records
    require(bool(capture) == bool(capture_sha), "需要归档及独立摘要")
    product = replay_capture(capture, capture_sha, PLAN_SHA, plan, inputs, gold) if capture else None
    return {"planSha256": PLAN_SHA, "offline": results, "historical": historical, "product": product,
            "mainManuscriptImport": "not_executable", "livePairs": "unobserved",
            "actualReadbackAndRequests": "unobserved", "manual": "pending", "release": "not_applicable"}


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("folder", type=Path)
    parser.add_argument("--qa", type=Path)
    parser.add_argument("--replay", type=Path)
    parser.add_argument("--capture", type=Path)
    parser.add_argument("--capture-sha")
    args = parser.parse_args()
    print(json.dumps(run(**vars(args)), ensure_ascii=False, indent=2))
