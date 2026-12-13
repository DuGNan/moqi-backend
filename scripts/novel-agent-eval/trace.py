"""Read existing, scope-bound product trace evidence. No model invocation or SQL mutation."""

import argparse
import json
from pathlib import Path

from prepare import FixtureDatabase
from run import digest, load_records, read, write


def exact_mentions(items, sources):
    matches=[]
    for item in items:
        text=item.get("content") or ""
        found=[s["id"] for s in sources if s["text"] in text]
        if found:
            matches.append({"sourceType":item.get("sourceType"),"sourceId":item.get("sourceId"),
                            "messageRole":item.get("messageRole"),"authorityStatus":item.get("authorityStatus"),
                            "contentVersion":item.get("contentVersion"),"sourceIds":found})
    return matches


def frozen_ranking(container):
    """Keep the producer's pre-budget order, including an observed empty result."""
    retrieval = container.get("retrieval")
    if retrieval is None:
        return {"rankStatus": "unobservable"}
    top = retrieval.get("top5") if isinstance(retrieval,dict) else None
    if not isinstance(top,list) or len(top)>5 or any(
            not isinstance(hit,dict) or hit.get("rank")!=i for i,hit in enumerate(top,1)):
        return {"rankStatus": "invalid", "retrieval": retrieval}
    return {"rankStatus": "observed", "retrieval": retrieval}


def raw_output(db, call_id, has_output_table):
    if not has_output_table:
        return {"status": "unobservable", "reason": "capture table absent"}
    row = db.query(
        "SELECT JSON_OBJECT('text',e.output_text,'truncated',e.truncated,'redacted',e.redacted,"
        "'finishReason',c.finish_reason,'callStatus',c.call_status) FROM llm_eval_output_evidence e "
        f"JOIN llm_model_calls c ON c.id=e.call_id WHERE c.deleted=0 AND c.id={int(call_id)}"
    )
    if not row:
        return {"status": "unobservable", "reason": "no capture for this call"}
    output = json.loads(row)
    complete = (output["callStatus"] == "succeeded" and not output["truncated"]
                and not output["redacted"]
                and (output["finishReason"] or "").lower() not in {"length", "max_tokens"})
    return dict(output, status="observed" if complete else "partial")


def output_pair(db, item, final, has_output_table):
    item["rawOutput"] = raw_output(db, item["callId"], has_output_table) if item.get("callId") else {
        "status": "unobservable", "reason": "no unique linked call"
    }
    item["finalOutput"] = {"status": "unobservable"} if final is None else {
        "status": "observed", "value": final
    }
    return item


def tool_trace(db, work, chapter, kind, ids, parent, expected=None):
    """Export only this frozen task's scope, preserving rejected calls and partial attempts."""
    if kind not in ("reply", "evaluation"):
        raise ValueError("unknown story tool scope")
    key = "story-tools-v1:" + kind + ":" + ":".join(str(int(value)) for value in ids)
    rows = db.query(
        "SELECT JSON_OBJECT('snapshotId',s.id,'version',s.snapshot_version,'hash',s.content_hash,"
        "'entry',s.snapshot_json->'$.toolTrace','callId',c.id,'operation',c.operation_type,"
        "'logicalId',c.logical_call_id,'callStatus',c.call_status) "
        "FROM story_context_snapshots s LEFT JOIN llm_model_calls c ON "
        "c.id=s.snapshot_json->'$.toolTrace.modelCallId' AND c.work_id=s.work_id AND c.chapter_id=s.chapter_id "
        "AND c.ai_task_id=s.snapshot_json->'$.toolTrace.taskId' AND c.deleted=0 "
        f"WHERE s.work_id={int(work)} AND s.chapter_id={int(chapter)} AND s.scope_key='{key}' AND s.deleted=0 "
        "ORDER BY s.snapshot_version"
    )
    events = [json.loads(row) for row in rows.splitlines()]
    if not events:
        return {"status": "unobservable" if expected else "absent"}
    scope = (events[0].get("entry") or {}).get("scope") or {}
    if (scope.get("workId"), scope.get("chapterId")) != (work, chapter):
        return {"status": "invalid", "reason": "tool scope mismatch"}
    for version, event in enumerate(events, 1):
        entry = event.get("entry") or {}
        if (event.get("version") != version or entry.get("scope") != scope or not event.get("hash")
                or entry.get("parent") != parent or (version == 1) != (entry.get("stage") == "SCOPE")):
            return {"status": "invalid", "reason": "tool snapshot chain mismatch"}
        if entry.get("modelCallId") is not None and (
                event.get("callId") != entry["modelCallId"] or event.get("logicalId") != entry.get("logicalId")):
            return {"status": "invalid", "reason": "tool call mismatch"}
        parent = event["hash"]
    if expected and expected != parent:
        return {"status": "invalid", "reason": "tool audit fingerprint mismatch"}
    return {"status": "observed", "events": events}


def reply_reviews(db, task_id, call_id, binding, sources, has_output_table, audit):
    task, work, chapter = int(task_id), int(binding["workId"]), int(binding["chapterId"])
    calls = db.query(f"SELECT id FROM llm_model_calls WHERE ai_task_id={task} AND work_id={work} "
                     f"AND chapter_id={chapter} AND workflow_type='conversation_reply' "
                     "AND operation_type='review_reply' AND deleted=0 ORDER BY id")
    by_id = {int(call): {"callId": int(call), "rawOutput": raw_output(db, call, has_output_table)}
             for call in calls.splitlines()}
    for stage in audit.get("stages", []):
        attempts = stage.get("attempts", [])
        for attempt in attempts:
            linked = by_id.get(attempt.get("callId"))
            if linked:
                linked["phase"] = stage.get("phase")
                linked["validation"] = "invalid" if "error" in attempt else stage.get("status")
        if attempts and stage.get("status") == "validated":
            linked = by_id.get(attempts[-1].get("callId"))
            if linked:
                linked["appliedOutput"] = stage.get("content")
    request = audit.get("generationRequest") or {}
    messages = request.get("messages")
    input_matches = None if not call_id or audit.get("generationCallId") != call_id or not isinstance(messages, list) else [
        {"messageIndex": index, "role": message.get("role"), "sourceIds": [
            source["id"] for source in sources if source["text"] in (message.get("content") or "")
        ]} for index, message in enumerate(messages)
    ]
    return list(by_id.values()), input_matches


def evaluation_traces(db, record, binding, has_output_table):
    gen = record.get("generation") or {}
    if not gen.get("id") or not binding:
        return []
    work, chapter, generation = int(binding["workId"]), int(binding["chapterId"]), int(gen["id"])
    rows = db.query(
        "SELECT JSON_OBJECT('reportId',r.id,'callId',c.id,'reportStatus',r.report_status,"
        "'conclusion',r.conclusion,'findings',r.findings_json,'operation',c.operation_type,"
        "'sourceSnapshotId',r.context_snapshot_id,'sourceFingerprint',r.input_fingerprint,'runId',r.agent_run_id,"
        "'reportModelCallId',r.model_call_id) "
        "FROM chapter_generation_evaluation_reports r LEFT JOIN llm_model_calls c "
        "ON c.ai_task_id=r.ai_task_id AND c.work_id=r.work_id AND c.chapter_id=r.chapter_id "
        "AND c.workflow_type='chapter_generation_evaluation_v1' "
        "AND (r.agent_run_id IS NOT NULL OR r.evaluator_version<>'whole-chapter-evaluator-v4' OR c.id=r.model_call_id) "
        "AND c.operation_type IN ('semantic_evaluate','re_evaluate') AND c.deleted=0 "
        f"WHERE r.generation_id={generation} AND r.work_id={work} AND r.chapter_id={chapter} AND r.deleted=0 "
        "ORDER BY r.id,c.id"
    )
    reports = [json.loads(row) for row in rows.splitlines()]
    for report in reports:
        if report.get("runId"):
            report["toolTrace"] = tool_trace(db, work, chapter, "evaluation", [report["reportId"]],
                                             report["sourceFingerprint"])
        report["rawOutput"] = (raw_output(db, report["callId"], has_output_table) if report["callId"]
                               else {"status": "unobservable", "reason": "no matching evaluator call"})
        # The report is the workflow's final aggregate, not the parsed result of every attempt.
        final = {key: report.pop(key) for key in ("reportStatus", "conclusion", "findings")}
        if report["reportModelCallId"] == report["callId"]:
            report["finalReport"] = final
    return reports


def task_trace(db, task_id, binding, operation, sources, audit=None):
    task = int(task_id)
    work, chapter = int(binding["workId"]),int(binding["chapterId"])
    lines=db.query("SELECT id,COALESCE(policy_version,''),call_status FROM llm_model_calls WHERE deleted=0 "
                   f"AND work_id={work} AND chapter_id={chapter} AND ai_task_id={task} "
                   f"AND operation_type='{operation}' ORDER BY id")
    calls=[row.split("\t") for row in lines.splitlines()]
    successes=[c for c in calls if c[2]=="succeeded"]
    result={"taskId":task,"attempts":[{"callId":int(c[0]),"policyVersion":c[1],"status":c[2]} for c in calls]}
    if len(successes) != 1:
        return dict(result, status="unobservable", reason="requires exactly one successful product call")
    result["callId"] = int(successes[0][0])
    kind = "source_snapshot_for_verified_request_path"
    if operation == "generate_reply" and successes[0][1] != "chapter-reply-policy-v5":
        request = (audit or {}).get("generationRequest") or {}
        if ((audit or {}).get("generationCallId") != result["callId"]
                or not isinstance(request.get("messages"), list) or not request["messages"]):
            return dict(result, status="unobservable", reason="no matching compiled request for reply policy")
        kind = "frozen_snapshot_with_compiled_request"
        result["compiledRequest"] = request
    row=db.query("SELECT s.id,s.content_hash,COALESCE(a.task_input_json->>'$.messageId',''),s.snapshot_json "
                 "FROM ai_tasks a JOIN story_context_snapshots s ON s.id=a.context_snapshot_id "
                 f"WHERE a.id={task} AND a.work_id={work} AND a.chapter_id={chapter} AND s.work_id={work} "
                 f"AND s.chapter_id={chapter} AND a.deleted=0 AND s.deleted=0")
    if not row:
        return dict(result,status="unobservable",reason="no scope-matching frozen context")
    sid,parent,message,raw=row.split("\t",3)
    if operation == "generate_reply" and message.isdigit():
        result["toolTrace"] = tool_trace(db, work, chapter, "reply", [sid, message], parent,
                                         (audit or {}).get("toolTraceHash"))
    snapshot=json.loads(raw)
    items=snapshot["items"]
    return dict(result,status="observed",kind=kind,
                operation=operation,snapshotId=int(sid),items=items,decisions=snapshot.get("decisions",[]),
                matchedExactSourceTexts=exact_mentions(items,sources), **frozen_ranking(snapshot))


def bounded_revision_trace(db, generation, binding, capture):
    row = db.query(
        "SELECT JSON_OBJECT('triggerMode',b.trigger_mode,'revisionStatus',b.revision_status,"
        "'stopReason',b.stop_reason,'findingKeys',b.finding_keys_json,'sourceReportId',b.source_report_id,"
        "'resultReportId',b.result_report_id,'revisionModelCallId',b.revision_model_call_id,"
        "'initialContent',b.initial_content,'revisedContent',b.revised_content) "
        f"FROM bounded_chapter_revisions b WHERE b.source_generation_id={int(generation)} "
        f"AND b.work_id={int(binding['workId'])} AND b.chapter_id={int(binding['chapterId'])} AND b.deleted=0"
    )
    if not row:
        return None
    revision = json.loads(row)
    call_id = revision["revisionModelCallId"]
    revision["rawOutput"] = raw_output(db, call_id, capture) if call_id else {"status": "unobservable"}
    return revision


def generation_trace(db,record,binding,sources):
    gen=record.get("generation") or {}
    if gen.get("generationModelCallId") is None:
        return {"status":"unobservable","reason":"no frozen generation call"}
    work,chapter=int(binding["workId"]),int(binding["chapterId"])
    gid,cid=int(gen["id"]),int(gen["generationModelCallId"])
    row=db.query("SELECT g.basis_snapshot_json FROM chapter_generations g JOIN llm_model_calls c "
                 f"ON c.id={cid} AND g.generation_model_call_id=c.id WHERE g.id={gid} AND g.work_id={work} "
                 f"AND g.chapter_id={chapter} AND c.work_id={work} AND c.chapter_id={chapter} "
                 "AND c.operation_type='generate_chapter' AND c.call_status='succeeded' AND c.deleted=0")
    if not row:
        return {"status":"unobservable","reason":"no matching generate_chapter call and frozen generation"}
    basis=json.loads(row)
    brief=basis["chapterGenerationBrief"]
    api_brief=gen.get("basisSnapshot",{}).get("chapterGenerationBrief",{})
    if not brief.get("fingerprint") or api_brief.get("fingerprint")!=brief["fingerprint"]:
        return {"status":"unobservable","reason":"generation API and stored brief fingerprints differ"}
    items=[{"sourceType":"FROZEN_GENERATION_BRIEF","sourceId":brief["fingerprint"],"content":brief["content"]}]
    return {"status":"observed","kind":"frozen_generation_basis","callId":cid,"generationId":gid,
            "fingerprint":brief["fingerprint"],"basis":basis,"matchedExactSourceTexts":exact_mentions(items,sources),
            **frozen_ranking(brief)}


def diagnostic_trace(db, record, manifest):
    diag=record.get("diagnostic",{})
    mode = manifest.get("configuration", {}).get("checkerMode", "legacy")
    if mode not in ("legacy", "sentence") or diag.get("checkerMode", "legacy") != mode:
        return {"status":"unobservable", "reason":"diagnostic checker mode mismatch"}
    meta=diag.get("metadata") or {}
    if meta.get("modelCallId") is None:
        return {"status":"unobservable","reason":"no observed diagnostic call ID"}
    cid=int(meta["modelCallId"])
    key = "eval-" + digest((manifest["namespace"] + ":" + manifest["arm"] + ":" + record["probe"]).encode())[:28]
    row=db.query("SELECT JSON_OBJECT('callId',id,'callStatus',call_status,'totalTokens',total_tokens,"
                 "'template',prompt_template_version,"
                 "'elapsedMillis',elapsed_millis,'estimatedCost',estimated_cost,'currency',currency,'costStatus',cost_status) "
                 f"FROM llm_model_calls WHERE id={cid} AND workflow_type='novel_agent_eval' AND operation_type='review_reply' "
                 f"AND logical_call_id='{key}' AND deleted=0")
    if not row:
        return {"status":"unobservable","reason":"diagnostic ledger ownership or operation mismatch"}
    call = json.loads(row)
    if not diag.get("template") or call.get("template") != diag["template"]:
        return {"status":"unobservable","reason":"diagnostic template differs from call ledger"}
    return {"status":"observed","kind":"isolated_checker","call":call,"checkerMode":mode,
            "diagnosticStatus":diag.get("status")}


def main():
    p=argparse.ArgumentParser(description=__doc__)
    for field in ("suite","run","mapping","output"):
        p.add_argument("--"+field,required=True,type=Path)
    p.add_argument("--mysql",default="mysql")
    p.add_argument("--mysql-port",type=int,default=3306)
    p.add_argument("--mysql-user")
    p.add_argument("--mysql-login-path")
    args=p.parse_args()
    manifest=read(args.run/"manifest.json")
    mapping=read(args.mapping)
    if manifest["mappingSha256"]!=digest(args.mapping.read_bytes()) or manifest["suiteSha256"]!=digest(args.suite.read_bytes()):
        p.error("frozen suite/mapping fingerprints differ")
    args.database=mapping["database"]
    db=FixtureDatabase(args)
    has_output_table = db.query(
        "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() "
        "AND table_name='llm_eval_output_evidence'"
    ) == "1"
    has_revision_audit = db.query(
        "SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() "
        "AND table_name='bounded_chapter_revisions' AND column_name='trigger_mode'"
    ) == "1"
    sources=read(args.suite)["sources"]
    if args.run.resolve()==args.output.resolve():
        p.error("write traces to a separate evidence directory")
    args.output.mkdir(parents=True,exist_ok=True)
    index = {}
    pairs = {}
    for r in load_records(args.run):
        key,action=r["probe"],r["route"]
        binding=mapping["probes"].get(key,{})
        evidence=[]
        try:
            if action=="discussion":
                for t in r["turns"]:
                    row = db.query(f"SELECT reply_review_json FROM ai_tasks WHERE id={int(t['taskId'])} "
                                   f"AND work_id={int(binding['workId'])} AND chapter_id={int(binding['chapterId'])} "
                                   "AND deleted=0 AND reply_review_json IS NOT NULL")
                    audit = json.loads(row) if row else {}
                    item=task_trace(db,t["taskId"],binding,"generate_reply",sources,audit)
                    item["reviews"], matches = reply_reviews(
                        db, t["taskId"], item.get("callId"), binding, sources, has_output_table, audit)
                    if matches is not None and item.get("callId"):
                        item["compiledRequestExactSourceMatches"] = matches
                    item["resultMessageId"] = t.get("resultMessageId")
                    evidence.append(output_pair(db, dict(item, turn=t["turn"]),
                                                t.get("displayed"), has_output_table))
            elif action=="plan" and r.get("taskId"):
                item = task_trace(db, r["taskId"], binding, "generate_candidate", sources)
                evidence.append(output_pair(db, item, r.get("plan"), has_output_table))
            elif action in ("generation","continuation"):
                runs = [(r, binding)]
                if r.get("followUp"):
                    runs.append((r["followUp"], binding["followUp"]))
                for generation, scope in runs:
                    item = generation_trace(db, generation, scope, sources)
                    item["evaluations"] = evaluation_traces(db, generation, scope, has_output_table)
                    if has_revision_audit and item.get("generationId"):
                        revision = bounded_revision_trace(db, item["generationId"], scope, has_output_table)
                        if revision:
                            item["boundedRevision"] = revision
                    final = (generation.get("generation") or {}).get("generatedContent")
                    evidence.append(output_pair(db, item, final, has_output_table))
            elif action=="checker":
                item = diagnostic_trace(db, r, manifest)
                item["callId"] = item.get("call", {}).get("callId")
                evidence.append(output_pair(db, item, r.get("diagnostic", {}).get("displayed"), has_output_table))
        except (ValueError,KeyError,RuntimeError) as error:
            evidence.append({"status":"unobservable","reason":str(error)})
        if not evidence:
            evidence.append({"status":"unobservable","reason":"no completed matching product call"})
        statuses = {v.get("rankStatus","unobservable") for v in evidence}
        rank_status = statuses.pop() if len(statuses)==1 else "partial"
        write(args.output/(key+".trace.json"),{"probe":key,"route":action,"retrievalRank":rank_status,"evidence":evidence})
        index[key]=[v["status"] for v in evidence]
        pairs[key] = [{
            "callId": v.get("callId"),
            "rawStatus": v.get("rawOutput", {}).get("status", "unobservable"),
            "finalStatus": v.get("finalOutput", {}).get("status", "unobservable"),
            "rankStatus": v.get("rankStatus", "unobservable")
        } for v in evidence]
    write(args.output/"index.json", {"manifest": manifest, "statusByProbe": index, "outputPairsByProbe": pairs})


if __name__=="__main__":
    main()
