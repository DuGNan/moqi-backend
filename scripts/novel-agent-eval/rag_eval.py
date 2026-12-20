"""#235 将初次排名、实际输入和评审断言分开计分。仅供评审侧使用。"""

from collections import Counter
import hashlib
import json
import math

from score import aggregate, evidence_score

PLAN_SHA256 = "a93e569badcd70aaaec4089773cc5bea839e8007eebaa132f3d48a649b09636b"
RANK_METRICS = ("recallAt5", "publishedRecallAt5", "precisionAt5", "reciprocalRank")
CLAIM_METRICS = ("unsupported", "contradiction")
METRICS = (*RANK_METRICS, "modelInputCoverage", "utilization", *CLAIM_METRICS, "taskSuccess")


def require(ok, reason):
    if not ok:
        raise ValueError(reason)


def fixtures(directory):
    """只对 Git 管理的输入兼容 CRLF，不从待测目录接受新的计划摘要。"""
    def load(name, digest):
        path = directory / f"{name}.json"
        require(path.is_file(), f"缺少冻结文件 {path.name}")
        data = path.read_bytes().replace(b"\r\n", b"\n")
        require(hashlib.sha256(data).hexdigest() == digest, f"{path.name} 哈希不符")
        return json.loads(data)

    plan = load("plan", PLAN_SHA256)
    return plan, {name: load(name, digest) for name, digest in plan["fixtures"].items()}


def _coverage(entries, case, probe, facts, sources, ranked):
    if entries is None:
        return None
    require(isinstance(entries, list), "观测必须为有序列表")
    if ranked:
        require(len(entries) <= 5, "前五排名越界")
    for row in entries:
        ids = row["sourceIds"]
        require(isinstance(ids, list) and ids and len(ids) == len(set(ids))
                and row.get("sourceRoles", {}).keys() <= set(ids), "来源缺失、重复或角色错配")
        for sid in ids:
            require(sid in sources and sources[sid]["role"] != "superseded", "未知或失效来源")
            require(row.get("sourceRoles", {}).get(sid, sources[sid]["role"]) == sources[sid]["role"],
                    "来源角色错误")
        for fid, support in row["supports"].items():
            require(isinstance(support, list) and support and fid in facts, "无效事实或片段")
            allowed = {sid for group in facts[fid]["alternatives"] for sid in group}
            require(set(support) <= allowed and len(set(support)) == len(support), "片段与金标事实不匹配")
        if ranked:
            require(type(row["rank"]) is int and not row.get("directInjection")
                    and row.get("channel", "initial") == "initial",
                    "初次排名混入直接材料或补查")
            require(all(sources[sid]["role"] == "published" for sid in row["sourceIds"]),
                    "初次正文排名含非正文来源")
    _, errors = evidence_score(entries, case, probe, facts, sources, ranked)
    require(not errors, f"来源越界 {errors}")
    found = set()
    for key in probe["gold"]:
        single = dict(probe, gold=[key])
        pair, _ = evidence_score(entries, case, single, facts, sources, ranked)
        if pair[0]:
            found.add(key)
    return found


def measure(key, case, probe, facts, sources, ranked, visible, *, used=None, claims=None, passed=None):
    gold = probe["gold"]
    require(len(gold) == len(set(gold)), "重复事实")
    require(passed is None or type(passed) is bool, "任务裁决必须是布尔值或缺测")
    for fid in gold:
        groups = facts[fid]["alternatives"]
        require(groups and all(group and len(set(group)) == len(group) and
                               all(sid in sources for sid in group) for group in groups), "无效证据组")
    published = {fid for fid in gold if any(
        all(sources[s]["role"] == "published" and sources[s]["work"] == case["work"]
            and sources[s]["chapter"] <= probe["at"] for s in group)
        for group in facts[fid]["alternatives"])}
    returned = _coverage(ranked, case, probe, facts, sources, True)
    given = _coverage(visible, case, probe, facts, sources, False)
    metrics = {}
    if gold and returned is not None:
        metrics["recallAt5"] = [len(returned), len(gold)]
        if published:
            metrics["publishedRecallAt5"] = [len(published & returned), len(published)]
        relevant = {sid for fid in gold for group in facts[fid]["alternatives"] for sid in group}
        counted = set()
        positions = []
        for row in ranked:
            support = {sid for fid, ids in row["supports"].items() if fid in gold for sid in ids}
            if (support & relevant) - counted:
                positions.append(row["rank"])
                counted.update(support & relevant)
        metrics["precisionAt5"] = [len(positions), 5]
        metrics["reciprocalRank"] = [1 / positions[0] if positions else 0, 1]
    if gold and given is not None:
        metrics["modelInputCoverage"] = [len(given), len(gold)]
    if claims is not None:
        require(isinstance(claims, list), "断言必须是列表")
    if claims:
        labels = Counter(c["label"] for c in claims)
        require(set(labels) <= {"S", "C", "U"}, "未知断言标签")
        metrics["unsupported"] = [labels["U"], len(claims)]
        metrics["contradiction"] = [labels["C"], len(claims)]
    if used is not None:
        require(isinstance(used, dict) and given is not None and set(used) <= given, "使用了未入模的事实")
        for fid, refs in used.items():
            require(isinstance(refs, list) and refs and (len(refs) == len(set(refs))), "缺少或重复评审引用")
            cited = set()
            for i in refs:
                require(claims and type(i) is int and 0 <= i < len(claims), "断言编号越界")
                require(claims[i]["label"] == "S", "无据或冲突断言不可计作正确利用")
                source = claims[i].get("source")
                require(isinstance(source, str) and source, "缺少断言来源")
                cited.update(source.split("+"))
            shown = {sid for row in visible for sid in row["supports"].get(fid, [])}
            require(cited <= shown and any(set(group) <= cited for group in facts[fid]["alternatives"]),
                    "引用不能证明该事实")
        if given:
            metrics["utilization"] = [len(used), len(given)]
    if passed is not None:
        metrics["taskSuccess"] = [int(passed), 1]
    na = set()
    if not gold:
        na.update((*RANK_METRICS, "modelInputCoverage", "utilization"))
    if not published:
        na.add("publishedRecallAt5")
    if given == set():
        na.add("utilization")
    if claims == []:
        na.update(CLAIM_METRICS)
    states = {name: ("observed" if name in metrics else
                     "not_applicable" if name in na else "missing") for name in METRICS}
    return {"probe": key, "metrics": metrics, "metricStatus": states,
            "retrievalMiss": sorted(set(gold) - returned) if returned is not None else None,
            "rankedNotVisible": sorted(returned - given) if None not in (returned, given) else None,
            "visibleNotUsed": sorted(given - set(used)) if used is not None else None,
            "status": "unjudged" if passed is None else ("passed" if passed else "failed")}


def check_metric(name, pair, denominator):
    require(isinstance(pair, list) and len(pair) == 2, f"{name} 缺少分子分母")
    n, d = pair
    require(type(d) is int and d == denominator and d > 0, f"{name} 分母不符")
    require((type(n) is int or (name == "reciprocalRank" and type(n) is float))
            and math.isfinite(n) and 0 <= n <= d, f"{name} 分子越界")


def _check_row(row, expected):
    facts = expected["facts"]
    counts = dict(recallAt5=facts, publishedRecallAt5=expected["published"],
                  precisionAt5=5 if facts else 0, reciprocalRank=int(bool(facts)),
                  modelInputCoverage=facts, utilization=expected["visible"],
                  unsupported=expected["claims"], contradiction=expected["claims"],
                  taskSuccess=expected["task"])
    metrics = row["metrics"]
    require(set(metrics) == {k for k, v in counts.items() if v}
            and set(row["metricStatus"]) == set(counts), "评分项与预登记不符")
    for name, den in counts.items():
        status = "observed" if den else ("missing" if name == "taskSuccess" else "not_applicable")
        require(row["metricStatus"][name] == status, f"{name} 观测状态不符")
        if den:
            check_metric(name, metrics[name], den)
    require(metrics.get("modelInputCoverage", [0])[0] == expected["visible"], "已给事实分母不符")
    if expected["claims"]:
        require(sum(metrics[k][0] for k in CLAIM_METRICS) <= expected["claims"], "互斥断言计数越界")
    task = metrics.get("taskSuccess")
    require(row["status"] == ("unjudged" if not task else "passed" if task[0] else "failed"),
            "任务状态与计分不一致")


def summarize(rows, expected):
    """历史单轮固定批次。缺文件或少行阻断复算，已登记的缺测保留状态。"""
    require(rows and len(rows) == len(expected) and {r["probe"] for r in rows} == set(expected),
            "预登记试次缺失、重复或多余")
    for row in rows:
        _check_row(row, expected[row["probe"]])
    summary = {}
    for name in METRICS:
        items = [(r["probe"].split(".")[0], r["probe"], r["metrics"][name])
                 for r in rows if name in r["metrics"]]
        summary[name] = aggregate(items) | dict(
            planned=len(expected), missing=[r["probe"] for r in rows if r["metricStatus"][name] == "missing"],
            notApplicable=[r["probe"] for r in rows if r["metricStatus"][name] == "not_applicable"])
    return {"metrics": summary, "failed": [r["probe"] for r in rows if r["status"] == "failed"],
            "unjudged": [r["probe"] for r in rows if r["status"] == "unjudged"], "rows": rows}
