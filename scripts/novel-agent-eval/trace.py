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


def task_trace(db, task_id, binding, operation, sources):
    task = int(task_id)
    work, chapter = int(binding["workId"]),int(binding["chapterId"])
    lines=db.query("SELECT id,COALESCE(policy_version,''),call_status FROM llm_model_calls WHERE deleted=0 "
                   f"AND work_id={work} AND chapter_id={chapter} AND ai_task_id={task} "
                   f"AND operation_type='{operation}' ORDER BY id")
    calls=[row.split("\t") for row in lines.splitlines()]
    successes=[c for c in calls if c[2]=="succeeded"]
    result={"taskId":task,"attempts":[{"callId":int(c[0]),"policyVersion":c[1],"status":c[2]} for c in calls]}
    if len(successes)!=1 or operation=="generate_reply" and successes[0][1]!="chapter-reply-policy-v5":
        return dict(result,status="unobservable",reason="requires exactly one successful V5 reply or scene planning call")
    row=db.query("SELECT s.id,s.snapshot_json FROM ai_tasks a JOIN story_context_snapshots s ON s.id=a.context_snapshot_id "
                 f"WHERE a.id={task} AND a.work_id={work} AND a.chapter_id={chapter} AND s.work_id={work} AND s.chapter_id={chapter}")
    if not row:
        return dict(result,status="unobservable",reason="no scope-matching frozen context")
    sid,raw=row.split("\t",1)
    snapshot=json.loads(raw)
    items=snapshot["items"]
    return dict(result,status="observed",kind="source_snapshot_for_verified_request_path",callId=int(successes[0][0]),
                operation=operation,snapshotId=int(sid),items=items,decisions=snapshot.get("decisions",[]),
                matchedExactSourceTexts=exact_mentions(items,sources), **frozen_ranking(snapshot))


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


def diagnostic_trace(db,record):
    diag=record.get("diagnostic",{})
    meta=diag.get("metadata") or {}
    if meta.get("modelCallId") is None:
        return {"status":"unobservable","reason":"no observed diagnostic call ID"}
    cid=int(meta["modelCallId"])
    row=db.query("SELECT JSON_OBJECT('callId',id,'callStatus',call_status,'totalTokens',total_tokens,"
                 "'elapsedMillis',elapsed_millis,'estimatedCost',estimated_cost,'currency',currency,'costStatus',cost_status) "
                 f"FROM llm_model_calls WHERE id={cid} AND workflow_type='novel_agent_eval' AND operation_type='review_reply' AND deleted=0")
    if not row:
        return {"status":"unobservable","reason":"diagnostic ledger ownership or operation mismatch"}
    return {"status":"observed","kind":"isolated_checker","call":json.loads(row),"diagnosticStatus":diag.get("status")}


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
    sources=read(args.suite)["sources"]
    if args.run.resolve()==args.output.resolve():
        p.error("write traces to a separate evidence directory")
    args.output.mkdir(parents=True,exist_ok=True)
    index={}
    for r in load_records(args.run):
        key,action=r["probe"],r["route"]
        binding=mapping["probes"].get(key,{})
        evidence=[]
        try:
            if action=="discussion":
                for t in r["turns"]:
                    item=task_trace(db,t["taskId"],binding,"generate_reply",sources)
                    evidence.append(dict(item,turn=t["turn"]))
            elif action=="plan" and r.get("taskId"):
                evidence.append(task_trace(db,r["taskId"],binding,"generate_candidate",sources))
            elif action in ("generation","continuation"):
                evidence.append(generation_trace(db,r,binding,sources))
                if r.get("followUp"):
                    evidence.append(generation_trace(db,r["followUp"],binding["followUp"],sources))
            elif action=="checker":
                evidence.append(diagnostic_trace(db,r))
        except (ValueError,KeyError,RuntimeError) as error:
            evidence.append({"status":"unobservable","reason":str(error)})
        if not evidence:
            evidence.append({"status":"unobservable","reason":"no completed matching product call"})
        statuses = {v.get("rankStatus","unobservable") for v in evidence}
        rank_status = statuses.pop() if len(statuses)==1 else "partial"
        write(args.output/(key+".trace.json"),{"probe":key,"route":action,"retrievalRank":rank_status,"evidence":evidence})
        index[key]=[v["status"] for v in evidence]
    write(args.output/"index.json",{"manifest":manifest,"statusByProbe":index})


if __name__=="__main__":
    main()
