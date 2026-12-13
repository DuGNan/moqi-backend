"""#235 将初次排名、实际输入和评审断言分开计分。仅供评审侧使用。"""

from collections import Counter

from score import aggregate, evidence_score


def require(ok, reason):
    if not ok:
        raise ValueError(reason)


def _coverage(entries, case, probe, facts, sources, ranked):
    if entries is None:
        return None
    if ranked:
        require(len(entries) <= 5, "前五排名越界")
    for row in entries:
        for sid in row["sourceIds"]:
            require(sid in sources and sources[sid]["role"] != "superseded", "未知或失效来源")
            require(row.get("sourceRoles", {}).get(sid, sources[sid]["role"]) == sources[sid]["role"],
                    "来源角色错误")
        for fid, support in row["supports"].items():
            require(fid in facts and set(support) <= {sid for group in facts[fid]["alternatives"]
                                                       for sid in group}, "片段与金标事实不匹配")
        if ranked:
            require(not row.get("directInjection") and row.get("channel", "initial") == "initial",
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
    returned = _coverage(ranked, case, probe, facts, sources, True)
    given = _coverage(visible, case, probe, facts, sources, False)
    metrics = {}
    if gold and returned is not None:
        metrics["recallAt5"] = [len(returned), len(gold)]
        published = {fid for fid in gold if any(
            all(sources[s]["role"] == "published" for s in group)
            for group in facts[fid]["alternatives"])}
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
        labels = Counter(c["label"] for c in claims)
        require(set(labels) <= {"S", "C", "U"}, "未知断言标签")
        metrics["unsupported"] = [labels["U"], len(claims)]
        metrics["contradiction"] = [labels["C"], len(claims)]
    if used is not None:
        require(given is not None and set(used) <= given, "使用了未入模的事实")
        for fid, refs in used.items():
            require(refs and (len(refs) == len(set(refs))), "缺少或重复评审引用")
            cited = set()
            for i in refs:
                require(claims and type(i) is int and 0 <= i < len(claims), "断言编号越界")
                require(claims[i]["label"] == "S", "无据或冲突断言不可计作正确利用")
                cited.update(claims[i]["source"].split("+"))
            shown = {sid for row in visible for sid in row["supports"].get(fid, [])}
            require(any(set(group) <= (cited & shown) for group in facts[fid]["alternatives"]),
                    "引用不能证明该事实")
        if given:
            metrics["utilization"] = [len(used), len(given)]
    if passed is not None:
        metrics["taskSuccess"] = [int(passed), 1]
    return {"probe": key, "metrics": metrics,
            "retrievalMiss": sorted(set(gold) - returned) if returned is not None else None,
            "rankedNotVisible": sorted(returned - given) if None not in (returned, given) else None,
            "visibleNotUsed": sorted(given - set(used)) if used is not None else None,
            "status": "unjudged" if passed is None else ("passed" if passed else "failed")}


def summarize(rows):
    require(rows and len({r["probe"] for r in rows}) == len(rows), "空批次或重复探针")
    names = sorted({k for r in rows for k in r["metrics"]})
    summary = {}
    for name in names:
        summary[name] = aggregate([(r["probe"].split(".")[0], r["probe"], r["metrics"][name])
                                   for r in rows if name in r["metrics"]])
    return {"metrics": summary, "failed": [r["probe"] for r in rows if r["status"] == "failed"],
            "unjudged": [r["probe"] for r in rows if r["status"] == "unjudged"], "rows": rows}
