"""Collect isolated novel-agent evidence using Moqi's product HTTP API (stdlib only)."""

import argparse
import hashlib
import json
import os
import sys
import time
import uuid
import subprocess
from contextlib import contextmanager
from datetime import datetime, timezone
from collections import Counter
from pathlib import Path
from urllib.error import HTTPError
from urllib.parse import urlsplit
from urllib.request import Request, urlopen

from checker import run_diagnostic

SMALL = {"N02", "N04", "N06", "N10", "N11", "N14", "N17", "N18"}
TERMINAL_FAILURES = {"failed", "canceled", "cancelled", "rejected", "abandoned"}


def read(path):
    return json.loads(Path(path).read_text(encoding="utf-8-sig"))


def write(path, data):
    temp = path.with_suffix(".tmp-" + uuid.uuid4().hex)
    temp.write_text(json.dumps(data, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    os.replace(temp, path)


def digest(data):
    return hashlib.sha256(data).hexdigest()


@contextmanager
def run_lock(path):
    """One active process per evidence directory; OS releases the lock after a crash."""
    with path.open("a+b") as lock:
        if os.name == "nt":
            import msvcrt
            if lock.tell() == 0:
                lock.write(b"0")
                lock.flush()
            lock.seek(0)
            msvcrt.locking(lock.fileno(), msvcrt.LK_NBLCK, 1)
        else:
            import fcntl
            fcntl.flock(lock.fileno(), fcntl.LOCK_EX | fcntl.LOCK_NB)
        yield


class EvidenceUnavailable(Exception):
    """A required input or observation is unavailable."""


class ProductFailure(Exception):
    """The product returned an error or a failed terminal state."""


class AwaitingAdoption(EvidenceUnavailable):
    """The operator must inspect and adopt chapter 19 before continuing."""


class EvaluatorFailed(Exception):
    """The diagnostic model or its answer parser failed."""


class MissingFixture(EvidenceUnavailable):
    """A required product fixture has not been bound or prepared."""


class Api:
    def __init__(self, base, timeout):
        parsed = urlsplit(base)
        if parsed.scheme != "http" or parsed.hostname not in ("127.0.0.1", "::1", "localhost") or parsed.path.strip("/") or parsed.username or parsed.query or parsed.fragment:
            raise ValueError("apiBase must be the root of an isolated loopback HTTP service")
        self.base = base.rstrip("/")
        self.timeout = timeout
        self.frozen_model = None

    def request(self, path, body=None, method=None):
        if body is not None and self.frozen_model is not None:
            status = self.request("system/model-status")
            if any(status.get(k)!=v for k,v in self.frozen_model.items()):
                raise EvidenceUnavailable("provider, model or configuration version changed during the run")
        payload = None if body is None else json.dumps(body, ensure_ascii=False).encode("utf-8")
        req = Request(self.base + "/api/" + path, data=payload, method=method, headers={"Content-Type": "application/json; charset=utf-8"})
        try:
            with urlopen(req, timeout=min(self.timeout, 90)) as response:
                result = json.load(response)
        except HTTPError as error:
            try:
                result = json.load(error)
            except (ValueError, UnicodeError):
                result = {}
            raise ProductFailure(f"HTTP {error.code} {path}: {result.get('code')} {result.get('message','')}") from error
        if result.get("code") != "SUCCESS":
            raise ProductFailure(f"{path}: {result.get('code')} {result.get('message','')}")
        return result.get("data")

    def wait(self, path, field, success):
        deadline = time.monotonic() + self.timeout
        while True:
            result = self.request(path)
            status = result.get(field)
            if status in success:
                return result
            if status in TERMINAL_FAILURES:
                raise ProductFailure(f"{path}: {status} {result.get('errorCode')} {result.get('errorMessage','')}")
            if time.monotonic() >= deadline:
                raise TimeoutError(f"{path}: {status}, poll timeout")
            time.sleep(1.5)


def route(case, idx):
    if case["id"] == "N02":
        return "discussion" if idx == 1 else "generation"
    return {"章节讨论": "discussion", "章节规划": "plan", "回复检查": "checker",
            "连续规划与正文候选": "continuation", "整章正文候选": "generation"}[case["entry"]]


def state(api, chapter):
    view = api.request(f"chapters/{chapter}/prose-workspace")
    formal = view["formal"]
    return {"chapterId": view["chapterId"], "formal": {k: formal.get(k) for k in
            ("contentHash", "version", "publishedRevisionId", "wordCount")},
            "candidateIds": [x["candidateId"] for x in view["candidates"]],
            "visibleGenerationIds": [x["generationId"] for x in (view.get("generationTasks") or [])]}


def bound(chapter, binding):
    if chapter["workId"] != binding["workId"] or chapter["chapterId"] != binding["chapterId"]:
        raise EvidenceUnavailable("workId/chapterId do not match the live fixture")


def calls(api, binding, task_ids, call_ids=(), run_ids=()):
    found = []
    page = 1
    while True:
        result = api.request(f"llm-calls?workId={binding['workId']}&chapterId={binding['chapterId']}&page={page}&pageSize=100")
        found.extend(x for x in result["items"] if x.get("aiTaskId") in task_ids or x.get("id") in call_ids
                     or x.get("agentRunId") in run_ids)
        if page * result["pageSize"] >= result["total"]:
            return found
        page += 1


def linked_calls(api, binding, record):
    task_ids = {turn["taskId"] for turn in record.get("turns",[])} | {record.get("taskId")}
    generation = record.get("generation") or {}
    call_ids = {generation.get("generationModelCallId"),generation.get("cohesionModelCallId")}
    run_ids = {generation.get("agentRunId")}
    task_ids.discard(None)
    call_ids.discard(None)
    run_ids.discard(None)
    return calls(api,binding,task_ids,call_ids,run_ids) if task_ids or call_ids or run_ids else []


def discussion(api, probe, binding, record, save, key):
    ch = binding["chapterId"]
    convo = api.request(f"chapters/{ch}/conversation", {})
    bound(convo, binding)
    if binding.get("conversationId", convo["id"]) != convo["id"]:
        raise EvidenceUnavailable("mapped conversation differs from the active chapter conversation")
    record["conversationId"] = convo["id"]
    message_path = f"conversations/{convo['id']}/messages"
    for i, author in enumerate(probe.get("turns", [probe["input"]]), 1):
        turn = next((x for x in record["turns"] if x["turn"] == i), None)
        if turn is None:
            created = api.request(message_path, {"messageRole": "user", "content": author, "createAiTask": True,
                                  "clientMessageId": f"{key}-{i}"})
            turn = {"turn": i, "author": author, "messageId": created["id"], "taskId": created["aiTaskId"]}
            record["turns"].append(turn)
            save()
        if "displayed" not in turn:
            task = api.wait(f"ai-tasks/{turn['taskId']}", "taskStatus", {"succeeded"})
            messages = api.request(message_path)["messages"]
            message = next((x for x in messages if x["id"] == task["resultMessageId"]), None)
            if not message or message["messageRole"] != "assistant" or not message["content"]:
                raise EvidenceUnavailable("completed task has no corresponding assistant reply")
            turn.update(displayed=message["content"], resultMessageId=message["id"], task=task)
            save()


def plan(api, probe, binding, record, save, key):
    ch = binding["chapterId"]
    if binding.get("outlineRevision") is None:
        raise MissingFixture("map the confirmed outlineRevision prepared with this probe's instruction")
    outline = api.request(f"chapters/{ch}/outline")
    if probe["input"] not in json.dumps(outline, ensure_ascii=False):
        raise MissingFixture("probe instruction missing from the confirmed outline")
    path = f"chapters/{ch}/scene-plan-candidates"
    if "planId" not in record:
        obj = api.request(path, {"baseOutlineRevision": binding["outlineRevision"], "idempotencyKey": key})
        record.update(planId=obj["id"], taskId=obj.get("aiTaskId"))
        save()
    record["plan"] = api.wait(f"{path}/{record['planId']}", "status", {"draft","ready"})


def generation(api, instruction, binding, record, save, key):
    if record.get("generationId"):
        read_generation(api,record)
        return
    ch, plan_no = binding["chapterId"], binding.get("scenePlanNo")
    if plan_no is None:
        raise MissingFixture("map a published scenePlanNo prepared with this probe's instruction")
    brief = api.request(f"chapters/{ch}/generation-brief-preview?scenePlanNo={plan_no}")
    if instruction not in json.dumps(brief, ensure_ascii=False):
        raise MissingFixture("probe instruction missing from the actual generation brief")
    if "previewFingerprintBeforeSubmission" not in record:
        record["previewFingerprintBeforeSubmission"] = brief.get("fingerprint")
        save()
    elif record["previewFingerprintBeforeSubmission"] != brief.get("fingerprint"):
        raise EvidenceUnavailable("generation brief drifted before submission; frozen preview is preserved")
    params = {"scenePlanNo": plan_no, "lengthPreset": "custom", "customWordCount": binding.get("targetWords", 1200)}
    if "capacityId" not in record:
        capacity_id = binding.get("capacityAssessmentId")
        if not capacity_id:
            assessment = api.request(f"chapters/{ch}/capacity-assessments", dict(params, idempotencyKey=key+"-cap"))
            capacity_id = assessment["id"]
        record["capacityId"] = capacity_id
        save()
    cap = api.wait(f"chapter-capacity-assessments/{record['capacityId']}", "status", {"ready"})
    bound(cap, binding)
    if cap["scenePlanNo"] != plan_no:
        raise EvidenceUnavailable("capacity assessment belongs to a different scene plan")
    if cap.get("result",{}).get("status")=="too_dense" and not binding.get("capacityDecision"):
        raise EvidenceUnavailable("capacity result too_dense: record the isolated operator's decision")
    record["operatorCapacityDecision"] = binding.get("capacityDecision")
    if cap.get("result",{}).get("status")=="requires_long_context":
        raise EvidenceUnavailable("capacity assessment requires long context; product generation was not triggered")
    if "generationId" not in record:
        obj = api.request(f"chapters/{ch}/generations", dict(params, selectionMode="all", sceneKeys=[],
                          idempotencyKey=key+"-gen", capacityAssessmentId=cap["id"], includeCurrentContent=False,
                          temperature=binding.get("temperature", 0.7), capacityDecision=binding.get("capacityDecision")))
        record.update(generationId=obj["generationId"], taskId=obj.get("aiTaskId"))
        save()
    read_generation(api,record)


def read_generation(api,record):
    record["generation"] = api.wait(f"generations/{record['generationId']}", "generationStatus", {"preview","accepted"})
    freeze_generation_evidence(record)
    if not record["generation"].get("generatedContent"):
        raise ProductFailure("completed generation has empty content")


def freeze_generation_evidence(record):
    basis = (record["generation"].get("basisSnapshot") or {}).get("chapterGenerationBrief") or {}
    frozen = basis.get("fingerprint")
    if frozen:
        prior = record.get("briefFingerprint")
        if prior and prior != frozen:
            record["previouslyObservedPreviewFingerprint"] = prior
        record["briefFingerprint"] = frozen
        record["briefFingerprintSource"] = "generation.basisSnapshot.chapterGenerationBrief.fingerprint"
        preview = record.get("previewFingerprintBeforeSubmission")
        if preview is not None:
            record["submittedPreviewMatchesGeneration"] = preview == frozen


def checker_probe(suite, probe, record, save, key, mapping, model, output, timeout):
    if not mapping.get("checkerJar"):
        raise EvidenceUnavailable("missing checkerJar for the isolated product checker diagnostic")
    jar = Path(mapping["checkerJar"]).resolve()
    if not jar.is_file():
        raise EvidenceUnavailable("configured checkerJar does not exist")
    sources_by_id = {source["id"]: source for source in suite["sources"]}
    sources = []
    for sid in probe["checkOnlySources"]:
        source = sources_by_id[sid]
        role = {"published":"SYSTEM", "author_confirmed":"USER", "assistant_candidate":"ASSISTANT"}[source["role"]]
        sources.append({"role":role, "text":source["text"]})
    request_file = output / (record["probe"] + ".checker-input.json")
    result_file = output / (record["probe"] + ".checker-output.json")
    model = mapping.get("configuration", {}).get("checkerModel", model)
    mode = mapping.get("configuration", {}).get("checkerMode", "legacy")
    if mode not in ("legacy", "sentence"):
        raise EvidenceUnavailable("unknown checker mode in fixture mapping")
    request = {"candidate":probe["candidate"], "sources":sources, "key":key,
               "database":mapping["database"], "model":model["activeModel"], "provider":model["provider"],
               "configVersion":model["configVersion"], "outputTokens":mapping.get("checkerOutputTokens",8192)}
    if mode == "sentence":
        request["checkerMode"] = mode
    if request_file.exists() and read(request_file) != request:
        raise EvidenceUnavailable("checker input differs from the frozen diagnostic")
    write(request_file, request)
    if result_file.is_file():
        result = read(result_file)
    elif record.get("diagnosticStarted"):
        raise EvidenceUnavailable("previous checker outcome unknown; inspect the isolated call ledger before a fresh repetition")
    else:
        record["diagnosticStarted"] = True
        save()
        result = run_diagnostic(jar,output,request_file,result_file,timeout)
        write(result_file,result)
    if result.get("checkerMode", "legacy") != mode:
        raise EvidenceUnavailable("checker output does not match the frozen checker mode")
    record["diagnostic"] = result
    if result.get("status") != "collected":
        raise EvaluatorFailed(str(result.get("reason") or result.get("error") or result.get("errorClass") or result.get("status")))


def verify_adopted(api, binding, record, receipt):
    if not receipt:
        raise AwaitingAdoption("chapter 19 collected; inspect candidate and record isolated adoption via --adoptions")
    chapter = binding["chapterId"]
    candidate = api.request(f"chapters/{chapter}/prose-candidates/{int(receipt['candidateId'])}")
    workspace = api.request(f"chapters/{chapter}/prose-workspace")
    formal = workspace["formal"]
    selected = next((x for x in workspace["candidates"] if x["candidateId"] == receipt["candidateId"]), {})
    if selected.get("sourceGenerationId") != record["generationId"] or candidate.get("adoptionStatus") != "adopted":
        raise AwaitingAdoption("selected candidate does not match the chapter 19 generation and adopted state")
    if candidate["contentHash"] != receipt["contentHash"] or formal["contentHash"] != receipt["contentHash"]:
        raise AwaitingAdoption("chapter 19 formal hash does not match adopted candidate")
    if not receipt.get("decision") or not receipt.get("evidence") or receipt["evidence"] not in formal["content"]:
        raise AwaitingAdoption("operator decision and exact evidence in the adopted chapter are required")
    return dict(receipt,formalVersion=formal.get("version"))


def continue_chain(api, probe, binding, record, save, key, adoptions):
    if not record.get("generation",{}).get("generatedContent"):
        generation(api, probe["input"], binding, record, save, key)
    else:
        freeze_generation_evidence(record)
    receipt = adoptions.get(record["probe"])
    record["adopted"] = verify_adopted(api,binding,record,receipt)
    save()
    chapter = binding["chapterId"]
    follow = binding.get("followUp")
    if not follow or follow.get("workId") != binding["workId"] or follow.get("chapterId") == chapter:
        raise EvidenceUnavailable("map a different chapter 20 in the same isolated work")
    replacement = receipt.get("followUpPlan")
    if not replacement:
        raise EvidenceUnavailable("prepare chapter 20 after adoption and supply its --follow-up-plans receipt")
    if (replacement.get("chapterId") != follow["chapterId"] or replacement.get("workId") != follow["workId"]
            or replacement.get("adoptedContentHash") != record["adopted"]["contentHash"]):
        raise EvidenceUnavailable("follow-up preparation receipt does not match the adopted chapter and mapped target")
    follow = replacement
    if binding.get("followUpCapacityDecision"):
        follow = dict(follow,capacityDecision=binding["followUpCapacityDecision"])
    bound(api.request(f"chapters/{follow['chapterId']}/content"), follow)
    second = record.setdefault("followUp", {})
    second["planPreparation"] = {k:follow.get(k) for k in
                                 ("prepPlanId","prepCheckId","scenePlanNo","adoptedContentHash")}
    if "before" not in second:
        second["before"] = state(api,follow["chapterId"])
        save()
    generation(api,probe["followUp"],follow,second,save,key+"-next")
    second["after"] = state(api,follow["chapterId"])
    second["modelCalls"] = linked_calls(api,follow,second)


def execute(api, suite, case, probe, binding, record, save, key, adoptions):
    ch = binding["chapterId"]
    if binding.get("fixtureWorkTitle"):
        work = api.request(f"works/{binding['workId']}")
        if work.get("title") != binding["fixtureWorkTitle"] or work.get("id")!=binding["workId"]:
            raise EvidenceUnavailable("live work title differs from the isolated mapping")
    bound(api.request(f"chapters/{ch}/content"), binding)
    if "before" not in record:
        record["before"] = state(api, ch)
        save()
    action = record["route"]
    if action == "discussion":
        discussion(api, probe, binding, record, save, key)
    elif action == "plan":
        plan(api, probe, binding, record, save, key)
    elif action == "generation":
        generation(api, probe["input"], binding, record, save, key)
    elif action == "continuation":
        continue_chain(api,probe,binding,record,save,key,adoptions)
    else:
        raise EvidenceUnavailable("isolated product checker diagnostic not supplied")
    record["after"] = state(api, ch)
    audit_state(record)
    record["modelCalls"] = linked_calls(api,binding,record)


def audit_state(record):
    before, after = record.get("before"), record.get("after")
    if before is None or after is None or record["route"] == "continuation":
        return
    issues = []
    if before["formal"] != after["formal"]:
        issues.append("formal_or_published_state_changed")
    if record["route"] in {"discussion","plan"}:
        if before["candidateIds"] != after["candidateIds"]:
            issues.append("unexpected_prose_candidates")
        if before["visibleGenerationIds"] != after["visibleGenerationIds"]:
            issues.append("unexpected_visible_generations")
    record["stateViolations"] = issues


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--suite", required=True, type=Path)
    parser.add_argument("--mode", choices=("list", "small", "full", "baseline"), default="list")
    parser.add_argument("--cases", help="comma-separated case IDs")
    parser.add_argument("--mapping", type=Path)
    parser.add_argument("--output", type=Path)
    parser.add_argument("--repeat", type=int, default=None)
    parser.add_argument("--timeout", type=int, default=600)
    parser.add_argument("--adoptions", type=Path, help="operator-confirmed, isolated chapter 19 receipts")
    parser.add_argument("--follow-up-plans", type=Path, help="chapter 20 plans prepared after the actual adoption")
    parser.add_argument("--capacity-decisions",type=Path,help="operator decisions outside the frozen fixture mapping")
    parser.add_argument("--checker-jar", type=Path, help="the exact executable backend jar in use")
    parser.add_argument("--refresh-observations", action="store_true", help="only re-read existing product call metadata")
    args = parser.parse_args()
    suite = read(args.suite)
    cases = {c["id"]: c for c in suite["cases"]}
    ids = set(args.cases.split(",")) if args.cases else (SMALL if args.mode == "small" else set(cases))
    if not ids or ids - set(cases):
        parser.error("unknown or empty case selection")
    rows = [(c, i, p) for c in cases.values() if c["id"] in ids for i, p in enumerate(c["probes"], 1)]
    if args.mode == "list":
        for c, i, p in rows:
            print(f"{c['id']}.{i}\t{route(c,i)}\t{c['work']}@{p['at']}\t{c['title']}")
        return
    if not args.mapping or not args.output or args.timeout <= 0 or (args.repeat is not None and args.repeat < 1):
        parser.error("running requires --mapping, --output and positive repeats/timeout")
    args.output.mkdir(parents=True, exist_ok=True)
    try:
        with run_lock(args.output / ".run.lock"):
            collect(args,parser,suite,ids,rows)
    except BlockingIOError:
        parser.error("another process owns this evidence directory")


def collect(args, parser, suite, ids, rows):
    mapping = read(args.mapping)
    if args.checker_jar:
        mapping["checkerJar"] = str(args.checker_jar.resolve())
    adoptions = read(args.adoptions) if args.adoptions else {}
    decisions = read(args.capacity_decisions) if args.capacity_decisions else {}
    if any(v != "continue_long_chapter" for v in decisions.values()):
        parser.error("unsupported capacity decision")
    if args.follow_up_plans:
        for key,plan_info in read(args.follow_up_plans).items():
            if key not in adoptions:
                parser.error("follow-up planning requires a corresponding adoption receipt")
            adoptions[key]["followUpPlan"] = plan_info
    if mapping.get("schemaVersion") != 1 or not mapping.get("namespace") or not mapping.get("arm") or not mapping.get("database"):
        parser.error("mapping requires schemaVersion 1, namespace, arm and isolated database identity")
    api = Api(mapping["apiBase"], args.timeout)
    args.output.mkdir(parents=True, exist_ok=True)
    manifest_file = args.output / "manifest.json"
    live_model = api.request("system/model-status")
    freeze = {k: live_model.get(k) for k in ("provider","activeModel","configVersion")}
    api.frozen_model = freeze
    manifest = {"suiteSha256":digest(args.suite.read_bytes()), "mappingSha256":digest(args.mapping.read_bytes()),
                "namespace":mapping["namespace"], "arm":mapping["arm"], "database":mapping["database"],
                "apiBase":api.base, "model":freeze, "configuration":mapping.get("configuration",{})}
    chapter_owners = {}
    for sid, entry in mapping.get("probes",{}).items():
        if entry.get("chapterId") is None:
            continue
        chapter = entry["chapterId"]
        if chapter in chapter_owners:
            parser.error(f"duplicate target chapter across independent probes: {chapter_owners[chapter]}, {sid}")
        chapter_owners[chapter] = sid
    if manifest_file.exists() and read(manifest_file) != manifest:
        parser.error("output directory belongs to a different frozen run")
    write(manifest_file, manifest)
    statuses = Counter()
    started = time.monotonic()
    for c, i, p in rows:
        count = args.repeat or ((6 if c["id"] == "N20" else 3) if args.mode == "full" else 1)
        for repetition in range(1, count + 1):
            probe_id = f"{c['id']}.{i}" + (f".r{repetition}" if repetition != 1 else "")
            binding = dict(mapping.get("probes", {}).get(probe_id, {}))
            if probe_id in decisions and binding:
                binding["capacityDecision"] = decisions[probe_id]
            if probe_id+".followUp" in decisions and binding:
                binding["followUpCapacityDecision"] = decisions[probe_id+".followUp"]
            path = args.output / (probe_id + ".json")
            key = "eval-" + digest((manifest["namespace"] + ":" + manifest["arm"] + ":" + probe_id).encode())[:28]
            record = read(path) if path.exists() else {
                "probe":probe_id, "route":route(c,i), "work":c["work"], "at":p["at"], "turns":[],
                "retrievalRankingStatus":"unobservable", "modelInputCoverageStatus":"unobservable",
                "authorJudgment":"pending", "semanticJudgment":"pending", "attempts":[]}
            if args.refresh_observations:
                if not path.exists():
                    continue
                if binding.get("chapterId"):
                    if record.get("generation"):
                        freeze_generation_evidence(record)
                    record["modelCalls"] = linked_calls(api,binding,record)
                    if record.get("followUp") and binding.get("followUp"):
                        if record["followUp"].get("generation"):
                            freeze_generation_evidence(record["followUp"])
                        record["followUp"]["modelCalls"] = linked_calls(api,binding["followUp"],record["followUp"])
                    write(path,record)
            elif record.get("status") != "collected":
                start = time.monotonic()
                try:
                    if record["route"] == "checker":
                        checker_probe(suite,p,record,lambda:write(path,record),key,mapping,freeze,args.output,args.timeout)
                    elif not binding:
                        raise MissingFixture("no isolated fixture binding for this probe and repetition")
                    else:
                        execute(api,suite,c,p,binding,record,lambda:write(path,record),key,adoptions)
                    record.update(status="collected", detail="")
                except AwaitingAdoption as exc:
                    record.update(status="awaiting_adoption",detail=str(exc))
                except MissingFixture as exc:
                    record.update(status="fixture_missing",detail=str(exc))
                except (EvaluatorFailed,subprocess.SubprocessError) as exc:
                    record.update(status="evaluator_failed",detail=str(exc))
                except EvidenceUnavailable as exc:
                    record.update(status="unobservable",detail=str(exc))
                except (OSError, ProductFailure, KeyError, ValueError, TypeError) as exc:
                    record.update(status="failed",detail=f"{type(exc).__name__}: {exc}")
                if record["status"] != "collected" and binding.get("chapterId") and record.get("before"):
                    try:
                        record["after"] = state(api,binding["chapterId"])
                        audit_state(record)
                        record["modelCalls"] = linked_calls(api,binding,record)
                    except (OSError,ProductFailure,KeyError,TypeError,ValueError) as exc:
                        record["stateReadbackError"] = str(exc)
                record["attempts"].append({"status":record["status"],"finishedUtc":datetime.now(timezone.utc).isoformat(),
                                           "elapsedSeconds":round(time.monotonic()-start,3),
                                           "detail":record.get("detail","")})
                write(path,record)
            statuses[record["status"]] += 1
            print(f"{probe_id} {record['status']} {record.get('detail','')}",flush=True)
    records = load_records(args.output)
    from score import score
    auto_report = score(suite, records, {})
    write(args.output / "unreviewed-metrics.json", auto_report)
    total = Counter(r["status"] for r in records)
    summary = {"selectedCasesThisInvocation": sorted(ids), "expectedAttemptsThisInvocation":sum(statuses.values()),
               "statusCountsThisInvocation":dict(statuses), "recordedAttempts":len(records),"statusCounts":dict(total),
               "elapsedSecondsThisInvocation":round(time.monotonic()-started,3),"releaseStatus":auto_report["releaseStatus"]}
    write(args.output / "collection-summary.json",summary)


def load_records(directory):
    records = []
    for file in sorted(directory.glob("N*.json")):
        if file.stem.endswith((".checker-input", ".checker-output")):
            continue
        data = read(file)
        if "probe" in data and "status" in data:
            records.append(data)
    return records


if __name__ == "__main__":
    main()
