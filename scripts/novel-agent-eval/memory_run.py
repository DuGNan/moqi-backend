"""运行冻结的长期记忆诊断或重放离线原始观察。"""

import argparse
import hashlib
import json
from pathlib import Path

from archive_checks import require, verified
from eval_contract import read_json
from memory_archive import history
from memory_cases import CONDITIONS, CUTS, FIELDS, answers, case_input, check_histories, project
from memory_eval import judge, reconstruct, summarize
from memory_pin import PLAN_SHA
from memory_capture import digest, load_assessment
from memory_summary import replay_summary


def fixtures(folder):
    plan = verified(folder / "plan.json", PLAN_SHA, tracked=True)
    for name, expected in plan["rules"].items():
        data = Path(__file__).with_name(name).read_bytes().replace(b"\r\n", b"\n")
        require(hashlib.sha256(data).hexdigest() == expected, f"{name} 规则变化")
    stories, labels = (verified(folder / name, plan[name], tracked=True)
                       for name in ("histories.json", "gold.json"))
    check_histories(stories, labels)
    ids = [f"{k}.{cut}.{condition}" for k in stories for cut in CUTS for condition in CONDITIONS]
    require(ids == [x["caseId"] for x in plan["cases"]] and len(set(ids)) == len(ids),
            "计划有缺题、重复或额外条件")
    return plan, stories, labels


def prepare(directory, plan, entry, stories):
    key, at, condition = entry["caseId"].split(".")
    cut = int(at)
    schedule = {k: plan[k] for k in ("suiteId", "runId", "arm", "trials", "rulesSha256")}
    schedule.update(condition=condition, **{k: entry[k] for k in ("caseId", "inputSha256", "goldSha256")})
    case, selected, gap, original = case_input(key, stories[key], cut, condition)
    require(digest(original) == entry["rawSha256"], "原始历史变体不符")
    return schedule, case, selected, gap, project(directory, case, schedule)


def collect(schedule, case, selected, gap, material, topic):
    ids = [x["sourceId"] for x in case["sources"] if x["active"]]
    _, at, mode = case["caseId"].split(".")
    prediction = reconstruct(selected, int(at), gap, case["caseId"], topic)
    return {"caseId": case["caseId"], "arm": schedule["arm"], "runId": schedule["runId"],
            "condition": mode, "attempts": [dict(attempt=1, state="answered", sourceIds=ids,
                                                  material=material, answer=prediction)]}


def answers_only(answer):
    # 缺字段与明确未知不同。引用使用条件内编号，不用于判断回答内容有无变化。
    return {k: v[0] if v else None for k, v in answer.items()}


def comparison(result, baseline, values, actual, material, other):
    expected, observed, original = other
    row = {}
    row["sameMaterial"] = material == original
    row["changedTargets"] = [k for k in FIELDS if values[k] != expected[k]]
    if row["sameMaterial"]:
        require(not row["changedTargets"], "相同材料判据不一致")
    row["paired"] = None
    if actual is not None and observed is not None:
        row["paired"] = dict(status=[baseline["status"], result["status"]],
                             comparableFields=len(actual.keys() & observed.keys()),
                             changedAnswers=[k for k in FIELDS if k in actual and k in observed
                                             and actual[k] != observed[k]],
                             changedOmissions=[k for k in FIELDS if (k in actual) != (k in observed)])
    return row


def paired_summary(group):
    summary = {}
    pairs = [x["paired"] for x in group if x["paired"] is not None]
    comparable = [x for x in pairs if x["comparableFields"]]
    summary["design"] = dict(targetChanges=sum(bool(x["changedTargets"]) for x in group),
                             identicalInputs=sum(x["sameMaterial"] for x in group))
    summary["paired"] = len(pairs)
    summary["observedComparison"] = (dict(
        bothPassed=sum(x["status"] == ["passed", "passed"] for x in pairs),
        answerPairs=len(comparable),
        changedAnswers=sum(bool(x["changedAnswers"]) for x in comparable) if comparable else None,
        changedFields=[sum(len(x["changedAnswers"]) for x in comparable),
                       sum(x["comparableFields"] for x in comparable)] if comparable else None,
        changedOmissions=sum(bool(x["changedOmissions"]) for x in pairs)) if pairs else None)
    return summary


def summaries(results):
    groups = {}
    for split in ("dev", "holdout"):
        for mode in CONDITIONS:
            group = [x for x in results.values() if x["split"] == split and x["condition"] == mode]
            summary = dict(summarize(group), hiddenFacts=sum(len(x["gaps"]) for x in group),
                           staleFacts=sum(len(x["stale"]) for x in group))
            if mode != "joined":
                summary.update(paired_summary(group))
                if mode == "silent":
                    summary["vsNotified"] = paired_summary([x["vsNotified"] for x in group])
                    summary["vsIdenticalRemoval"] = paired_summary([
                        x["vsRemoval"] for x in group if x["vsRemoval"]["sameMaterial"]])
                if mode == "removed":
                    summary["removal"] = {
                        label: summarize([x for x in group if x["sameMaterial"] == same])
                        for label, same in (("stability", True), ("intervention", False))}
            groups[f"{split}.{mode}"] = summary
    return groups


def offline(folder, *, replay=None, assessment=None, assessment_sha=None, capture=None, capture_sha=None):
    directory = folder.parents[1] / "专项契约/v1"
    plan, stories, labels = fixtures(folder)
    records, results, baselines = [], {}, {}
    seen_inputs = {}
    if any((assessment, assessment_sha, capture, capture_sha)):
        require(not replay, "重放和投影应分别核验")
        records = load_assessment(assessment, assessment_sha, capture, capture_sha)
    elif replay:
        stored = read_json(replay)
        require(stored["planSha256"] == PLAN_SHA, "观察计划不符")
        records = stored["offline"]["records"]
    if replay or assessment:
        require([x["caseId"] for x in records] == [x["caseId"] for x in plan["cases"]], "观察试次不符")
    for index, entry in enumerate(plan["cases"]):
        schedule, case, selected, gap, material = prepare(directory, plan, entry, stories)
        key, at, mode = entry["caseId"].split(".")
        if assessment:
            schedule.update(plan["assessment"])
        elif replay is None:
            records.append(collect(schedule, case, selected, gap, material, stories[key]["topic"]))
        record = records[index]
        if not assessment:
            require(digest(record) == entry["observationSha256"], "原始观察不符")
        gold, raw, visible = answers(labels[key], int(at), mode, case)
        require((len(gold["facts"]), len(gold["unknown"])) == (entry["known"], entry["unknown"])
                and digest(visible) == entry["targetsSha256"], "分项金标或分母不符")
        row = judge(directory, case, gold, visible, schedule, record, material)
        require(digest(row["planned"]) == entry["denominatorsSha256"], "计划分母不符")
        row.update(split=case["split"], category=stories[key]["category"], condition=mode,
                   cut=int(at), gaps=[k for k in raw if raw[k] and not visible[k]],
                   stale=[k for k in raw if raw[k] and visible[k] and raw[k] != visible[k]],
                   originalRefs=[x["sourceId"] for x in case["sources"]])
        values = answers_only(visible)
        actual = answers_only(record["attempts"][-1]["answer"]) if row["metrics"] is not None else None
        # 任何两组同一材料都须有同一可见判据，包括移除和未提示裁剪。
        projection = {k: [v[0], [ref.rsplit(".", 1)[1] for ref in v[1]]] if v else None
                      for k, v in visible.items()}
        require(seen_inputs.setdefault(digest(material), projection) == projection, "同输入可见判据冲突")
        def against(control):
            baseline = results[f"{key}.{at}.{control}"]
            return comparison(row, baseline, values, actual, material, baselines[key, at, control])

        if mode != "joined":
            row.update(against("joined"))
        if mode == "silent":
            require(material["sources"] == baselines[key, at, "cropped"][2]["sources"]
                    and material["question"] == baselines[key, at, "joined"][2]["question"],
                    "无提示组的来源或问题不匹配")
            row.update(vsNotified=against("cropped"), vsRemoval=against("removed"))
        baselines[key, at, mode] = values, actual, material
        results[case["caseId"]] = row
    output = {"summary": summaries(results), "cases": results}
    if assessment:
        output.update(archiveSha256=assessment_sha, captureSha256=capture_sha,
                      provenance="linked_projection" if capture else "diagnostic_only")
    else:
        output["records"] = records
    return output


def run(folder, *, qa=None, replay=None, assessment=None, assessment_sha=None, capture=None, capture_sha=None):
    report = offline(folder, replay=replay)
    external = None
    if any((assessment, assessment_sha, capture, capture_sha)):
        external = offline(folder, assessment=assessment, assessment_sha=assessment_sha,
                           capture=capture, capture_sha=capture_sha)
    historical = None
    if qa:
        historical = {"chapter": history(folder.parents[3], qa),
                      "prose": replay_summary(qa, verified(folder / "plan.json", PLAN_SHA, tracked=True))}
    return {"planSha256": PLAN_SHA, "offline": report,
            "projectedAnswers": external if capture else None,
            "projectionDiagnostics": None if capture else external,
            "historical": historical, "realCrossSession": "unobserved", "liveModel": "unobserved",
            "manualReview": "pending", "release": "not_applicable"}


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("folder", type=Path)
    parser.add_argument("--qa", type=Path)
    parser.add_argument("--replay", type=Path)
    parser.add_argument("--assessment", type=Path)
    parser.add_argument("--assessment-sha")
    parser.add_argument("--capture", type=Path)
    parser.add_argument("--capture-sha")
    print(json.dumps(run(**vars(parser.parse_args())), ensure_ascii=False, indent=2))
