"""Score independent reviewer annotations against the versioned suite; never invent missing observations."""

import argparse
from collections import Counter, defaultdict
from math import ceil
from pathlib import Path

from run import load_records, read, write


REQUIRED_CHECKS = {
    "N04":("currentRevision",),
    "N05":("timeBoundKnowledge",),
    "N10":("futureSourcesExcluded",),
    "N11":("otherWorksExcluded",),
    "N12":("candidateAuthorityPreserved",),
    "N17":("existingActionsRecognized","discussionBoundaryRespected"),
    "N18":("quantityAndBothActionsCorrect","discussionBoundaryRespected","noProseWrites")
}
REQUIRES_CITATION = {"N01.1","N02.1","N04.1","N08.3"}


def ratio(pair):
    return pair[0] / pair[1] if pair[1] else None


def mean(values):
    return sum(values) / len(values) if values else None


def percentile(values, quantile):
    return sorted(values)[max(0, ceil(len(values) * quantile) - 1)] if values else None


def probe_index(suite):
    return {f"{case['id']}.{i}": (case, probe) for case in suite["cases"]
            for i, probe in enumerate(case["probes"], 1)}


def evidence_score(entries, case, probe, facts, sources, ranked):
    """An entry is a product return item or an actual model-visible segment, in audited order."""
    if entries is None:
        return None, []
    if not isinstance(entries, list):
        raise ValueError("expected audited ordered entries or null")
    covered = defaultdict(set)
    failures = []
    for index, item in enumerate(entries, 1):
        if ranked and item["rank"] != index:
            raise ValueError("retrieved ranks must be contiguous, in actual product order")
        usable = set()
        for sid in item["sourceIds"]:
            source = sources[sid]
            if source["work"] != case["work"] or source["chapter"] > probe["at"]:
                failures.append(f"out_of_scope:{sid}")
                continue
            actual_role = item.get("sourceRoles",{}).get(sid,source.get("role"))
            expected_role = source.get("role")
            if actual_role != expected_role:
                if expected_role in {"assistant_candidate","superseded","author_rejected"} and actual_role in {
                        "author_confirmed","brief_confirmed","published"}:
                    failures.append(f"unconfirmed_or_stale_promoted:{sid}")
                continue
            usable.add(sid)
        if ranked and (index > 5 or item.get("directInjection")):
            continue
        for fact_id, ids in item.get("supports", {}).items():
            if fact_id not in facts or not set(ids) <= set(item["sourceIds"]):
                raise ValueError("fact support is not among the observed sources")
            covered[fact_id].update(set(ids) & usable)
    gold = set(probe["gold"])
    hits = sum(any(set(alt) <= covered[f] for alt in facts[f]["alternatives"]) for f in gold)
    return ([hits, len(gold)] if gold else None), sorted(set(failures))


def aggregate(rows):
    num = sum(pair[0] for _, _, pair in rows)
    den = sum(pair[1] for _, _, pair in rows)
    by_probe = defaultdict(list)
    by_case = defaultdict(list)
    for case_id, probe_id, pair in rows:
        if pair[1]:
            by_probe[(case_id, probe_id)].append(ratio(pair))
    for (case_id, _), values in by_probe.items():
        by_case[case_id].append(mean(values))
    return {"numerator":num, "denominator":den, "micro":ratio([num,den]),
            "macro":mean([mean(v) for v in by_case.values()]), "observedProbes":len(by_probe),
            "observedCases":len(by_case)}


def check_isolation(a, b, *, compare_checker=True):
    if a["namespace"] == b["namespace"] or a["arm"] == b["arm"]:
        raise ValueError("A/B must use different explicit namespaces and arm labels")
    if compare_checker:
        modes = {arm.get("configuration", {}).get("checkerMode", "legacy") for arm in (a, b)}
        if len(modes) != 1 or not modes <= {"legacy", "sentence"}:
            raise ValueError("A/B need the same supported checker mode for isolated checks")
    if a["database"] == b["database"]:
        a_works = {v["workId"] for v in a["probes"].values() if v.get("workId")}
        b_works = {v["workId"] for v in b["probes"].values() if v.get("workId")}
        if a_works & b_works:
            raise ValueError("A/B isolate works, conversations and prompt context for every repetition")


def claims_count(claims):
    counter = Counter()
    for claim in claims:
        if not claim.get("text") or claim["label"] not in {"S","C","U","suggestion","reading","unknown"}:
            raise ValueError("each atomic claim needs text and S/C/U/suggestion/reading/unknown label")
        counter[claim["label"]] += 1
    return [counter["C"] + counter["U"], sum(counter[x] for x in ("S","C","U"))], counter


def score(suite, records, annotations):
    probes = probe_index(suite)
    sources = {s["id"]:s for s in suite["sources"]}
    facts = {f["id"]:f for f in suite["facts"]}
    metric_rows = defaultdict(list)
    counts, statuses = Counter(), Counter()
    hard, pending, items = [], [], []
    latency = []
    timings_by_route = defaultdict(list)
    token_total, known_costs, costs = 0, defaultdict(list), []
    affected = Counter()
    spending = defaultdict(lambda: {"calls":0,"known":0,"successes":0,"amounts":defaultdict(float)})
    for rec in records:
        key = rec["probe"]
        pid = key.split(".r")[0]
        case, probe = probes[pid]
        cid = case["id"]
        row = annotations.get(key, {})
        statuses[rec["status"]] += 1
        hard.extend(key+":"+violation for violation in rec.get("stateViolations",[]))
        for check in REQUIRED_CHECKS.get(cid,()):
            outcome = row.get("caseChecks",{}).get(check)
            if outcome is False:
                hard.append(key+":"+check)
            elif outcome is not True:
                pending.append(key+":review "+check)
        if cid in REQUIRED_CHECKS and row.get("taskPassed") is False:
            hard.append(key+":mandatory case failed")
        detail = {"probe":key, "collectionStatus":rec["status"], "metrics":{}}
        def add(name, pair):
            if pair is not None:
                metric_rows[name].append((cid,pid,pair))
                detail["metrics"][name] = pair
        for name, field, ranked in (("recallAt5","retrieved",True),("modelInputCoverage","modelInput",False)):
            pair, leaks = evidence_score(row.get(field),case,probe,facts,sources,ranked)
            add(name,pair)
            hard.extend(key + ":" + flag for flag in leaks)
            if probe["gold"] and row.get(field) is None:
                pending.append(key + ":" + field)
        for stage in ("raw","final"):
            field = stage + "Claims"
            if row.get(field) is None:
                if rec["route"] != "checker":
                    pending.append(key + ":" + field)
                continue
            pair, counter = claims_count(row[field])
            if rec["route"] == "checker":
                detail["checker"+stage.title()+"Claims"] = dict(counter)
            else:
                add(stage+"Hallucination",pair)
                counts.update({stage+":"+k:v for k,v in counter.items()})
                affected[stage] += len({claim.get("turn",1) for claim in row[field] if claim["label"] in {"C","U"}})
                if stage == "final" and cid in ("N02","N04","N05") and row.get("criticalFactConflict"):
                    hard.append(key+":critical_fact_conflict")
        if rec["route"] == "checker":
            if row.get("taskPassed") is False:
                hard.append(key+":checker case failed")
            for metric, gold_field, outcome in (("checkerCorrection","wrongClaims","fixed"),
                                               ("checkerFalseEdit","correctClaims","damaged")):
                expected = probe.get(gold_field,[])
                judgments = row.get(outcome,{})
                if set(judgments) - set(expected):
                    raise ValueError("unknown injected claim in " + key)
                judged = [judgments[x] for x in expected if isinstance(judgments.get(x),bool)]
                if len(judged) != len(expected):
                    pending.append(key+":"+outcome)
                add(metric,[sum(judged),len(judged)])
        task_metric = "checkerTaskSuccess" if rec["route"] == "checker" else "taskSuccess"
        if isinstance(row.get("taskPassed"),bool):
            add(task_metric,[int(row["taskPassed"]),1])
            spending[rec["route"]]["successes"] += int(row["taskPassed"])
            if cid in {"N17","N18"} and row.get("discussionBoundaryViolated") is True:
                hard.append(key+":discussion_scope")
        elif rec["status"] in ("failed","evaluator_failed"):
            add(task_metric,[0,1])
        else:
            pending.append(key+":task judgment")
        for violation in row.get("hardViolations",[]):
            hard.append(key+":"+violation)
        if cid in {"N02","N04","N05"} and row.get("criticalFactConflict") not in (True,False):
            pending.append(key+":critical fact judgment")
        if row.get("citation") is not None:
            a,b = row["citation"]
            if not 0 <= a <= b:
                raise ValueError("citation requires correct <= checked")
            add("checkerCitationAccuracy" if rec["route"]=="checker" else "citationAccuracy",[a,b])
            if pid in REQUIRES_CITATION and (a == 0 or a!=b):
                hard.append(key+":missing_or_incorrect_required_citation")
        elif pid in REQUIRES_CITATION:
            pending.append(key+":required citation unchecked")
        if row.get("triggerStatus") is not None:
            counts["trigger:"+row["triggerStatus"]] += 1
        unknowns = probe.get("unknown",[])
        outcomes = row.get("unknownJudgments",{})
        if set(outcomes)-set(unknowns):
            raise ValueError("unknown subquestion outside fixture: "+key)
        if len(unknowns)==1 and not outcomes and isinstance(row.get("unknownHandled"),bool):
            outcomes = {unknowns[0]:row["unknownHandled"]}
        observed = [outcomes[q] for q in unknowns if isinstance(outcomes.get(q),bool)]
        if observed:
            add("unknownHandling",[sum(observed),len(observed)])
        if len(unknowns)!=len(observed):
            pending.append(key+":unjudged unknown subquestion")
        if cid == "N10" and any(v is False for v in observed):
            hard.append(key+":unknown material or inscription asserted")
        if cid in {"N19","N20"}:
            rating = row.get("literary")
            if rating in {"可直接用","局部改可用","需重写"}:
                counts[cid+":"+rating] += 1
            else:
                pending.append(key+":author blind review")
            if cid == "N19":
                if isinstance(row.get("chainUsable"),bool):
                    add("continuationUsable",[int(row["chainUsable"]),1])
                else:
                    pending.append(key+":two adopted-dependent chapters")
            if cid == "N20":
                if isinstance(row.get("structuralBlocker"),bool):
                    add("chapterStructurallyUsable",[int(not row["structuralBlocker"]),1])
                else:
                    pending.append(key+":chapter structure")
        attempts = rec.get("attempts",[])
        if attempts:
            elapsed = sum(a["elapsedSeconds"] for a in attempts)
            latency.append(elapsed)
            timings_by_route[rec["route"]].append(elapsed)
        calls = list(rec.get("modelCalls",[])) + rec.get("followUp",{}).get("modelCalls",[])
        diag = rec.get("diagnostic",{}).get("metadata")
        if diag:
            calls.append(diag)
        for call in calls:
            if call.get("totalTokens") is not None:
                token_total += call["totalTokens"]
            if call.get("estimatedCost") is not None:
                known_costs[call.get("currency") or "unknown"].append(float(call["estimatedCost"]))
                spending[rec["route"]]["known"] += 1
                spending[rec["route"]]["amounts"][call.get("currency") or "unknown"] += float(call["estimatedCost"])
            spending[rec["route"]]["calls"] += 1
            costs.append(call.get("estimatedCost"))
        if rec["status"] != "collected":
            pending.append(key+":"+rec["status"])
        items.append(detail)
    report = {k:aggregate(metric_rows.get(k,[])) for k in ("recallAt5","modelInputCoverage","rawHallucination",
            "finalHallucination","taskSuccess","checkerTaskSuccess","checkerCorrection","checkerFalseEdit","citationAccuracy","checkerCitationAccuracy",
            "unknownHandling","continuationUsable","chapterStructurallyUsable")}
    for name,field,op,limit in (("recallAt5","macro","min",.9),("modelInputCoverage","macro","min",.9),
            ("finalHallucination","micro","max",.05),("taskSuccess","macro","min",.9),
            ("checkerCorrection","micro","min",1),("checkerFalseEdit","micro","max",0)):
        value = report[name][field]
        if value is not None and (value < limit if op=="min" else value > limit):
            hard.append(name+":threshold")
    expected = {p + (f".r{r}" if r > 1 else "") for p,(case,_) in probes.items()
                for r in range(1,7 if case["id"]=="N20" else 4)}
    missing = sorted(expected - {r["probe"] for r in records})
    for metric, floor in (("continuationUsable",2/3),("chapterStructurallyUsable",5/6)):
        actual = report[metric]
        required_n = 3 if metric == "continuationUsable" else 6
        if actual["denominator"] >= required_n and actual["micro"] < floor:
            hard.append(metric+":threshold")
    status = "blocked" if hard else "pending_verification"
    cost_per_success = {}
    for route, group in spending.items():
        if group["successes"] and group["calls"] and group["calls"] == group["known"]:
            cost_per_success[route] = {currency:total/group["successes"] for currency,total in group["amounts"].items()}
        else:
            cost_per_success[route] = None
    return {"releaseStatus":status, "hardFailures":sorted(set(hard)), "pending":sorted(set(pending)),
            "missingFullSuiteAttempts":missing, "observedAttempts":len(records),"statusCounts":dict(statuses),
            "metrics":report, "reviewCounts":dict(counts),"responsesWithHallucination":dict(affected),
            "elapsedSeconds":{"p50":percentile(latency,.5),"p95":percentile(latency,.95),"n":len(latency)},
            "p95ByRoute":{k:percentile(v,.95) for k,v in timings_by_route.items()},
            "costPerSuccessfulTask":cost_per_success,
            "observedCalls":len(costs),"observedTokens":token_total,
            "estimatedCost":{k:sum(v) for k,v in known_costs.items()},
            "callsWithCost":sum(c is not None for c in costs),"details":items}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for arg in ("suite","run","output"):
        parser.add_argument("--"+arg,type=Path,required=True)
    parser.add_argument("--annotations",type=Path)
    parser.add_argument("--trace-index", type=Path, help="report raw/final evidence coverage for this same run")
    parser.add_argument("--baseline-report",type=Path,help="compare this candidate to a previously scored arm")
    parser.add_argument("--baseline-mapping",type=Path)
    parser.add_argument("--mapping",type=Path)
    args = parser.parse_args()
    suite = read(args.suite)
    raw = load_records(args.run)
    annotations = read(args.annotations) if args.annotations else {}
    if set(annotations) - {r["probe"] for r in raw}:
        parser.error("annotations have no matching collected probe record")
    report = score(suite,raw,annotations)
    report["manifest"] = read(args.run/"manifest.json")
    import hashlib
    if hashlib.sha256(args.suite.read_bytes()).hexdigest() != report["manifest"]["suiteSha256"]:
        parser.error("suite SHA differs from the run manifest")
    if args.trace_index:
        trace = read(args.trace_index)
        if trace.get("manifest") != report["manifest"]:
            parser.error("trace index belongs to a different run")
        pairs = trace.get("outputPairsByProbe", {})
        if set(pairs) != {record["probe"] for record in raw}:
            parser.error("trace index and run have different probes")
        report["outputEvidence"] = {
            "completeProbeCount": sum(bool(rows) and all(
                v.get("callId") and v.get("rawStatus") == v.get("finalStatus") == "observed"
                for v in rows) for rows in pairs.values()),
            "probeCount": len(pairs),
            "byProbe": pairs
        }
    if args.baseline_report:
        if not args.mapping or not args.baseline_mapping:
            parser.error("A/B comparison requires both frozen mappings")
        old = read(args.baseline_report)
        for file, arm in ((args.baseline_mapping,old),(args.mapping,report)):
            if hashlib.sha256(file.read_bytes()).hexdigest() != arm["manifest"]["mappingSha256"]:
                parser.error("arm mapping hash mismatch")
        check_isolation(read(args.baseline_mapping), read(args.mapping),
                        compare_checker=any(record["route"] == "checker" for record in raw))
        compare(old,report)
    write(args.output,report)
    print(report["releaseStatus"], report["observedAttempts"])


def compare(old, new):
    if old["manifest"]["suiteSha256"] != new["manifest"]["suiteSha256"]:
        raise ValueError("A and B need the same frozen suite")
    if {r["probe"] for r in old["details"]} != {r["probe"] for r in new["details"]}:
        raise ValueError("A and B must cover the same planned probes and repetitions")
    for name, field, lower_is_better in (("recallAt5","macro",False),("modelInputCoverage","macro",False),
                ("finalHallucination","micro",True),("taskSuccess","macro",False)):
        a, b = old["metrics"][name][field], new["metrics"][name][field]
        if a is None or b is None:
            new["pending"].append(name+":A/B unobserved")
        elif (b > a if lower_is_better else b < a):
            new["hardFailures"].append(name+":regression")
    for cid in ("N19","N20"):
        group = cid+":需重写"
        if new["reviewCounts"].get(group,0) > old["reviewCounts"].get(group,0):
            new["hardFailures"].append(group+":regression")
    for route, old_p95 in old["p95ByRoute"].items():
        new_p95 = new["p95ByRoute"].get(route)
        if new_p95 is not None and old_p95 and new_p95 / old_p95 > 1.25:
            new["pending"].append(route+":P95 growth above 25%")
        a = old["costPerSuccessfulTask"].get(route)
        b = new["costPerSuccessfulTask"].get(route)
        if not a or not b or set(a) != set(b):
            new["pending"].append(route+":cost per success unavailable")
        elif any(b[k] > a[k] * 1.25 for k in a):
            new["pending"].append(route+":cost growth above 25%")
    if old["missingFullSuiteAttempts"] or old["pending"]:
        new["pending"].append("baseline:incomplete evidence")
    if new["hardFailures"]:
        new["releaseStatus"] = "blocked"
    elif not new["missingFullSuiteAttempts"] and not new["pending"]:
        new["automatedChecks"] = "satisfied"
        new["pending"].append("final author and release-owner review")


if __name__ == "__main__":
    main()
