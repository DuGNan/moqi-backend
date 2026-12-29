"""事实与承诺专项。冻结回放、外部离线观察、历史证据与产品解析探针分表。"""

import argparse
import hashlib
import json
from pathlib import Path

from archive_checks import require, verified
from eval_contract import read_json
from narrative_archive import history
from narrative_chains import evaluate as chains
from narrative_checks import evaluate as checks
from narrative_pairs import CATEGORIES, SPLITS, annotated, check_pairs, grade, material, summarize
from narrative_pin import PLAN_SHA
from narrative_probe import experiment


def digest(value):
    text = json.dumps(value, sort_keys=True, ensure_ascii=False, separators=(",", ":"), allow_nan=False)
    return hashlib.sha256(text.encode()).hexdigest()


def fixtures(folder):
    plan = verified(folder / "plan.json", PLAN_SHA, tracked=True)
    for name, expected in plan["rules"].items():
        data = Path(__file__).with_name(name).read_bytes().replace(b"\r\n", b"\n")
        require(hashlib.sha256(data).hexdigest() == expected, f"{name} 规则变化")
    data = {name: verified(folder / (name + ".json"), sha, tracked=True) for name, sha in plan["files"].items()}
    check_pairs(data["pairs"])
    extra = data["challenge"]
    check_pairs(extra["pairs"], splits=("holdout",))
    combined = data["pairs"] + data["checks"]["stories"] + extra["pairs"] + extra["checks"]["stories"]
    families = [p["family"] for p in combined]
    require(len({p["id"] for p in combined}) == len(combined), "题号跨组重复")
    require([j["caseId"] for j in plan["independent"]["cases"]] ==
            [p["id"] + "." + str(i) for p in extra["pairs"] for i in (1, 2)], "独立预登记错配")
    families.extend(x["family"] for x in data["chains"]["plan"]["stories"].values())
    require(len(families) == len(set(families)), "故事族跨任务重复")
    require([j["caseId"] for j in plan["cases"]] ==
            [p["id"] + "." + str(i) for p in data["pairs"] for i in (1, 2)], "预登记单条与整对错配")
    require(plan["revision"] == 2 and plan["configuration"]["groups"] == list(SPLITS), "修订或分组不符")
    controls = plan["configuration"]
    chain_plan = data["chains"]["plan"]
    chain_counts = controls["chainsPerSplit"]
    require(chain_plan["arms"] == chain_counts["arms"] and chain_plan["rounds"] == chain_counts["chapters"],
            "承诺链配置不符")
    for split in SPLITS:
        stories = {x["id"] for x in data["checks"]["stories"] if x["split"] == split}
        for entry, expected in controls["checksPerSplit"].items():
            actual = sum(job["entry"] == entry and job["story"] in stories for job in data["checks"]["plan"])
            require(actual == expected, "预登记送检分母不符")
        require(sum(x["split"] == split for x in chain_plan["stories"].values()) == chain_counts["stories"],
                "分组故事数错误")
    return plan, data


def pair_inputs(folder, plan, data):
    directory = folder.parents[1] / "专项契约/v1"
    for n, schedule in enumerate(plan["cases"]):
        pair = data["pairs"][n // 2]
        yield directory, pair, n % 2, schedule


def collect(folder, plan, data):
    rows = []
    for args in pair_inputs(folder, plan, data):
        _, pair, index, schedule = args
        prompt = material(*args)[2]
        rows.append(dict(caseId=schedule["caseId"], attempts=annotated(pair, index, prompt)))
    return dict(pairs=rows, checks=data["observations"], chains=data["chains"]["records"])


def score(folder, plan, data, records):
    require(set(records) == {"pairs", "checks", "chains"}
            and {k: len(v) for k, v in records.items()} == plan["counts"], "预定试次分母不符")
    singles = []
    for args, row in zip(pair_inputs(folder, plan, data), records["pairs"], strict=True):
        require(set(row) == {"caseId", "attempts"} and row["caseId"] == args[-1]["caseId"], "真假题错批或乱序")
        singles.append(grade(*args, row["attempts"]))
    pairs = {"rows": singles, "all": summarize(singles)}
    for split in SPLITS:
        part = [s for s in singles if s["split"] == split]
        pairs[split] = dict(summary=summarize(part), categories={
            c: summarize([s for s in part if s["category"] == c]) for c in CATEGORIES})
    return dict(factPairs=pairs, checking=checks(data["checks"], records["checks"]),
                commitments=chains(data["chains"]["plan"], records["chains"]))


def independent(folder, frozen, sample):
    """独立作者给出的观察与预期。判定后再对照预期，不用断言槽位合成回答。"""
    answers = sample["answers"]
    require(len(answers) == len(frozen["cases"]) == 12 and len(sample["observations"]) == 9,
            "独立试次分母不符")
    singles = []
    for args, answer in zip(pair_inputs(folder, frozen, sample), answers, strict=True):
        require(set(answer) == {"caseId", "label", "quote", "expected"}
                and answer["caseId"] == args[-1]["caseId"]
                and answer["expected"] in {"passed", "failed"}, "独立回答错批")
        raw = json.dumps({k: answer[k] for k in ("label", "quote")}, ensure_ascii=False)
        prompt = material(*args)[2]
        singles.append(grade(*args, [dict(attempt=1, request=prompt, state="answered", raw=raw)]))
    results = checks(sample["checks"], sample["observations"])
    mismatches = [row["caseId"] for row, expected in zip(singles, answers, strict=True)
                  if row["status"] != expected["expected"]]
    require(set(sample["expected"]) == {"fixed", "natural"}, "独立对照类型缺失")
    for entry, expected in sample["expected"].items():
        subset = [r for r in results["rows"] if r["entry"] == entry]
        require(len(subset) == frozen["checksPerEntry"][entry]
                and set(expected) == {"corrected", "deleted", "damaged", "addedError", "lostReading"},
                "独立对照预期或分组错配")
        for key, count in expected.items():
            require(type(count) is int and count >= 0, "独立对照预期须为非负整数")
            if (any(r["changes"] is None for r in subset)
                    or sum(r["changes"].get(key, 0) for r in subset) != count):
                mismatches.append(entry + "." + key)
    return dict(factPairs=dict(rows=singles, all=summarize(singles)), checking=results,
                expectedMismatches=mismatches)


def run(folder, *, qa=None, replay=None, batch=None, batch_sha=None, jar=None, output=None):
    require((batch is None) == (batch_sha is None) and (jar is None) == (output is None), "缺少配套参数")
    plan, data = fixtures(folder)
    if replay:
        old = read_json(replay)
        require(old["planSha256"] == PLAN_SHA, "重放计划不匹配")
        records = old["offline"]["records"]
    else:
        records = collect(folder, plan, data)
    require(digest(records) == plan["recordsSha256"], "冻结观察已改变")
    offline = dict(records=records, **score(folder, plan, data, records))
    challenge = independent(folder, plan["independent"], data["challenge"])
    diagnostic = None
    if batch:
        obj = verified(batch, batch_sha)
        require(obj == read_json(batch) and set(obj) == {"planSha256", "records"}
                and obj["planSha256"] == PLAN_SHA, "外部诊断错批")
        diagnostic = dict(batchSha256=batch_sha, **score(folder, plan, data, obj["records"]))
    historical = history(folder.parents[3], qa, data["archives"]) if qa else None
    parser = experiment(jar, output, records["checks"], plan["probe"]) if jar else None
    return dict(planSha256=PLAN_SHA, offline=offline, independent=challenge,
                externalDiagnostics=diagnostic,
                historical=historical, productParser=parser, currentModel="unobserved",
                actualAdoption="unobserved", manualReview="pending", release="not_applicable")


if __name__ == "__main__":
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("folder", type=Path)
    for flag in ("qa", "replay", "batch", "jar", "output"):
        cli.add_argument("--" + flag, type=Path)
    cli.add_argument("--batch-sha")
    print(json.dumps(run(**vars(cli.parse_args())), ensure_ascii=False, indent=2))
