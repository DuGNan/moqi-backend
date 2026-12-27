"""Provision the synthetic v1 corpus and build genuine product planning prerequisites."""

import argparse
import hashlib
import json
import re
import subprocess
from collections import defaultdict
from pathlib import Path

from run import Api, SMALL, bound, digest, read, route, run_lock, verify_adopted, write


def literal(value):
    return "CONVERT(X'" + value.encode("utf-8").hex() + "' USING utf8mb4)"


class FixtureDatabase:
    def __init__(self,args):
        if not re.fullmatch(r"moqi_(?:(?:issue_207|qa_207)(?:_[a-z0-9_]+)?|qa_225_[0-9a-f]{7,40})", args.database):
            raise ValueError("requires a dedicated moqi_issue_207, moqi_qa_207 or moqi_qa_225_<commit> database")
        self.command = [args.mysql]
        if args.mysql_login_path:
            self.command.append("--login-path="+args.mysql_login_path)
        self.command += ["--protocol=tcp","--host=127.0.0.1",f"--port={args.mysql_port}",
                         "--default-character-set=utf8mb4","--batch","--skip-column-names","--raw"]
        if args.mysql_user:
            self.command += ["--user="+args.mysql_user]
        self.command += [args.database]
        if self.query("SELECT DATABASE()") != args.database:
            raise ValueError("MySQL connected to a different database")

    def query(self,sql):
        result = subprocess.run(self.command,input=sql,encoding="utf-8",capture_output=True,timeout=90)
        if result.returncode:
            raise RuntimeError("fixture SQL failed: "+result.stderr[:400])
        return result.stdout.strip()

    def chapter(self,work,n):
        return int(self.query(f"SELECT id FROM chapters WHERE work_id={int(work)} AND chapter_no={int(n)}"))

    def world(self,title,sources,targets,reserved):
        existing = self.query("SELECT id FROM works WHERE deleted=0 AND title="+literal(title))
        if existing:
            work = int(existing)
            current = self.query("SELECT COUNT(*) FROM works w JOIN story_releases r "
                                 "ON r.id=w.current_story_release_id AND r.work_id=w.id "
                                 f"WHERE w.id={work} AND w.deleted=0 AND r.deleted=0 "
                                 "AND r.current_marker=1 AND r.release_status='current'")
            if current != "1":
                raise ValueError("fixture has no current release, prepare a new namespace")
            return work
        grouped = defaultdict(list)
        for src in sources:
            if src["chapter"] not in reserved:
                grouped[src["chapter"]].append(src)
        statements = ["START TRANSACTION","INSERT INTO works(title) VALUES("+literal(title)+")",
                      "SET @w=LAST_INSERT_ID()",
                      "INSERT INTO story_releases(work_id,release_no,release_status,current_marker,release_hash,"
                      "idempotency_key,confirmed_by,confirmed_at) VALUES(@w,1,'current',1,SHA2(CONCAT('fixture-',@w),256),"
                      "'baseline','qa207',NOW())","SET @rel=LAST_INSERT_ID()",
                      "UPDATE works SET current_story_release_id=@rel WHERE id=@w"]
        for n in sorted(set(grouped)|set(targets)):
            rows = grouped[n]
            published = "\n\n".join(src["text"] for src in rows if src["role"]=="published")
            content = literal(published)
            statements.extend([f"INSERT INTO chapters(work_id,title,chapter_no,content) VALUES(@w,{literal('第'+str(n)+'章')},{n},{content})",
                               "SET @ch=LAST_INSERT_ID()"])
            previous = [src for src in rows if src["role"]=="superseded"]
            for version, src in enumerate(previous,1):
                old = literal(src["text"])
                statements.append("INSERT INTO chapter_prose_revisions(work_id,chapter_id,revision_no,revision_origin,"
                                  "revision_status,content,content_hash,idempotency_key,created_by) VALUES"
                                  f"(@w,@ch,{version},'manual','superseded',{old},SHA2({old},256),'old-{version}','qa207')")
            if published:
                statements.extend(["INSERT INTO chapter_prose_revisions(work_id,chapter_id,revision_no,revision_origin,"
                    "revision_status,content,content_hash,idempotency_key,created_by) VALUES"
                    f"(@w,@ch,{1+len(previous)},'manual','published',{content},SHA2({content},256),'current','qa207')",
                    "SET @rev=LAST_INSERT_ID()","UPDATE chapters SET current_prose_revision_id=@rev WHERE id=@ch",
                    "INSERT INTO story_release_chapters(release_id,work_id,chapter_id,prose_revision_id,chapter_no,content_hash)"
                    f" VALUES(@rel,@w,@ch,@rev,{n},SHA2({content},256))"])
            statements.extend(["INSERT INTO chapter_conversations(work_id,chapter_id) VALUES(@w,@ch)","SET @cv=LAST_INSERT_ID()"])
            pairs = []
            for src in rows:
                if src["role"] == "assistant_candidate":
                    pairs.append(("你还有其他解释吗？",src["text"]))
                elif src["role"] == "author_rejected":
                    pairs.append((src["text"],"收到。"))
            confirmed = [src["text"] for src in rows if src["role"]=="author_confirmed"]
            if confirmed:
                pairs.append(("\n".join(confirmed),"收到。"))
            for user,assistant in pairs:
                statements.extend(["INSERT INTO chapter_conversation_messages(conversation_id,chapter_id,message_role,content)"
                                   f" VALUES(@cv,@ch,'user',{literal(user)})",
                                   "INSERT INTO chapter_conversation_messages(conversation_id,chapter_id,message_role,content,generation_status)"
                                   f" VALUES(@cv,@ch,'assistant',{literal(assistant)},'completed')"])
        statements.extend(["COMMIT","SELECT @w"])
        return int(self.query(";\n".join(statements)+";"))


def chapter_outline(db, api, ref, instruction, boundary):
    ch = int(ref["chapterId"])
    prefix = f"chapters/{ch}"
    before = api.request(prefix+"/content")
    bound(before,ref)
    if ref.get("outlineRevision") is not None:
        return
    # Recover a completed API write after interruption, scoped to the owned synthetic chapter.
    prior = db.query(f"SELECT id,revision FROM chapter_outlines WHERE chapter_id={ch} AND deleted=0")
    if prior:
        outline_id,revision = (int(v) for v in prior.split("\t"))
        stored = api.request(prefix+"/outline")
        if instruction not in stored["outlineContent"]:
            raise ValueError("existing outline differs from the fixture instruction")
    else:
        constraints = [boundary] if boundary else []
        brief = {"schemaVersion":1,"chapterTask":instruction,"stateChange":{"from":"承接当前资料","to":"完成本章任务"},
                 "keyPush":instruction,"readerProgress":{"payoff":"看见人物的选择","openQuestion":"选择会有什么后果"},
                 "writingBoundaries":constraints,"decisions":[],"scopeCandidates":[]}
        previous = db.query(f"SELECT id,version,brief_status FROM chapter_briefs WHERE chapter_id={ch} AND deleted=0 ORDER BY id DESC LIMIT 1")
        if previous:
            bid, version, status = previous.split("\t")
            brief_id = int(bid)
        else:
            created = api.request(prefix+"/briefs",{"conversationId":ref["conversationId"],"consensus":brief})
            brief_id, version, status = created["id"],created["version"],"draft"
        if status != "confirmed":
            api.request(prefix+f"/briefs/{brief_id}/confirm",{"baseVersion":int(version)})
        doc = {"schemaVersion":2,"chapterPurpose":instruction,"openingState":"承接前文","chapterGoal":instruction,
               "coreConflict":"人物作出当下选择","beats":[{"beatKey":"start","summary":instruction},
               {"beatKey":"end","summary":"让本章行动产生结果。"}],"turningPoint":"人物回应当前问题",
               "endingState":"本章行动告一段落","endingHook":"","constraints":constraints}
        created = api.request(prefix+"/outline",{"outlineStatus":"confirmed","outlineContent":json.dumps(doc,ensure_ascii=False),
                              "baseRevision":0,"confirmedBriefId":brief_id},method="PUT")
        outline_id,revision = int(created["id"]),int(created["revision"])
    # The manual outline API stores the body and leaves schema interpretation at its legacy DB default.
    # These are fixture provenance fields for the V2 JSON just created; reports and outcomes use the product APIs.
    db.query("UPDATE chapter_outlines SET validity_status='current',migration_review_status='not_required',"
             f"content_schema_version=2 WHERE id={outline_id} AND chapter_id={ch} AND work_id={int(ref['workId'])}")
    ref["outlineRevision"] = revision


def require_same_world(db,api,work,expected=None):
    title = db.query(f"SELECT title FROM works WHERE id={int(work)} AND deleted=0")
    if not title.startswith("QA207") or (expected is not None and title!=expected):
        raise ValueError("dedicated database does not contain the expected synthetic work identity")
    item = api.request(f"works/{int(work)}")
    if item.get("id")!=work or item.get("title")!=title:
        raise ValueError("HTTP service and dedicated database identify different synthetic works")
    return title


def natural_plan(api,ref,key,save):
    """Persist each model task immediately, including non-publishable reports."""
    prefix = f"chapters/{ref['chapterId']}"
    if ref.get("scenePlanNo") is not None:
        return
    if not ref.get("prepPlanId"):
        plan = api.request(prefix+"/scene-plan-candidates",{"baseOutlineRevision":ref["outlineRevision"],"idempotencyKey":key+"-plan"})
        ref["prepPlanId"] = plan["id"]
        save()
    plan = api.wait(prefix+f"/scene-plan-candidates/{ref['prepPlanId']}","status",{"ready","published"})
    if plan["status"] == "published":
        ref["scenePlanNo"] = plan["planNo"]
        save()
        return
    if not ref.get("prepCheckId"):
        check = api.request(prefix+f"/scene-plans/{plan['id']}/consistency-reports",
                            {"baseVersion":plan["version"],"idempotencyKey":key+"-check"})
        ref["prepCheckId"] = check["id"]
        save()
    check = api.wait(prefix+f"/scene-plan-consistency-reports/{ref['prepCheckId']}","reportStatus",{"ready"})
    ref["prepCheckConclusion"] = check["resultStatus"]
    save()
    if check["resultStatus"]=="conflict":
        raise ValueError("real consistency report conflicts; inspect and resolve the isolated plan")
    result = api.request(prefix+f"/scene-plan-candidates/{plan['id']}/publish",
                         {"baseVersion":plan["version"],"consistencyReportId":check["id"],
                          "acknowledgeUnknown":ref.get("acknowledgeUnknown",False)})
    ref["scenePlanNo"] = result["planNo"]
    save()


def run(args):
    suite = read(args.suite)
    suite_hash = digest(args.suite.read_bytes())
    mapping_file = args.mapping
    identity = {"namespace":args.namespace,"arm":args.arm,"database":args.database,"apiBase":args.api_base,
                "suiteSha256":suite_hash}
    mapping = read(mapping_file) if mapping_file.exists() else {"schemaVersion":1,**identity,"probes":{},
               "configuration":{"codeSha":args.code_sha,"fixtureVersion":"v1-current-release"}}
    if not mapping_file.exists() and args.checker_mode == "sentence":
        mapping["configuration"]["checkerMode"] = args.checker_mode
    if mapping.get("configuration", {}).get("checkerMode", "legacy") != args.checker_mode:
        raise ValueError("checker mode differs from frozen fixture mapping")
    if any(mapping.get(k)!=v for k,v in identity.items() if k!="suiteSha256") or mapping.get("suiteSha256",suite_hash)!=suite_hash:
        raise ValueError("mapping belongs to a different frozen suite, run or environment")
    previous_sha = mapping.get("configuration",{}).get("codeSha",mapping.get("head"))
    if previous_sha and not (str(previous_sha).startswith(args.code_sha) or args.code_sha.startswith(str(previous_sha))):
        raise ValueError("fixture mapping belongs to another backend revision")
    db = FixtureDatabase(args)
    api = Api(args.api_base,args.timeout)
    sources = defaultdict(list)
    for source in suite["sources"]:
        sources[source["work"]].append(source)
    prefix = "QA207-"+hashlib.sha256(f"{args.namespace}|{args.arm}|{suite_hash}".encode()).hexdigest()[:20]
    def save():
        write(mapping_file,mapping)
    if args.after_adoption:
        if not args.run_dir or not args.follow_up_plans:
            raise ValueError("after adoption requires --run-dir and --follow-up-plans")
        manifest = read(args.run_dir/"manifest.json")
        if manifest["mappingSha256"]!=digest(mapping_file.read_bytes()) or manifest["suiteSha256"]!=suite_hash:
            raise ValueError("after-adoption mapping and suite must match recorded run")
        receipts = read(args.after_adoption)
        plans_file = args.follow_up_plans
        plans = read(plans_file) if plans_file.exists() else {}
        next_instruction = next(c for c in suite["cases"] if c["id"]=="N19")["probes"][0]["followUp"]
        for key, receipt in receipts.items():
            if key.split(".r")[0]!="N19.1":
                continue
            record = read(args.run_dir/(key+".json"))
            first = mapping["probes"][key]
            require_same_world(db,api,first["workId"])
            verified = verify_adopted(api,first,record,receipt)
            intended = first["followUp"]
            if intended["workId"]!=first["workId"] or intended["chapterId"]==first["chapterId"]:
                raise ValueError("follow-up binding must identify the next chapter of this work")
            follow = plans.setdefault(key,{"workId":first["workId"],"chapterId":intended["chapterId"],
                                           "adoptedContentHash":verified["contentHash"],"targetWords":args.target_words,
                                           "acknowledgeUnknown":args.acknowledge_unknown})
            if args.capacity_decision:
                follow["capacityDecision"] = args.capacity_decision
            if (follow["adoptedContentHash"]!=verified["contentHash"] or follow["chapterId"]!=intended["chapterId"]
                    or follow["workId"]!=intended["workId"]):
                raise ValueError("follow-up plan belongs to another isolated chain")
            convo = api.request(f"chapters/{follow['chapterId']}/conversation",{})
            bound(convo,follow)
            follow["conversationId"] = convo["id"]
            chapter_outline(db,api,follow,next_instruction,"")
            write(plans_file,plans)
            natural_plan(api,follow,prefix+"-"+key+"-after-"+verified["contentHash"][:8],lambda:write(plans_file,plans))
        return
    db.world(prefix+"-lure-X",sources["X"],[],set())
    ids = set(c["id"] for c in suite["cases"])
    selected = set(args.cases.split(",")) if args.cases else (SMALL if args.mode=="small" else ids)
    if selected-ids:
        raise ValueError("unknown case IDs")
    for case in suite["cases"]:
        if case["id"] not in selected:
            continue
        for i,probe in enumerate(case["probes"],1):
            for r in range(1,(args.repeat or ((6 if case["id"]=="N20" else 3) if args.mode=="full" else 1))+1):
                key = f"{case['id']}.{i}" + (f".r{r}" if r>1 else "")
                action = route(case,i)
                if action == "checker":
                    mapping["probes"].setdefault(key,{})
                    save()
                    continue
                next_chapter = action=="continuation" or (case["id"]=="N02" and action=="generation")
                target = probe["at"] + int(next_chapter)
                target_chapters = [target,target+1] if action=="continuation" else [target]
                work = db.world(prefix+"-"+key,sources[case["work"]],target_chapters,set(target_chapters) if next_chapter else set())
                title = require_same_world(db,api,work,prefix+"-"+key)
                ch = db.chapter(work,target)
                ref = mapping["probes"].setdefault(key,{"workId":work,"chapterId":ch})
                ref["fixtureWorkTitle"] = title
                if ref["workId"]!=work or ref["chapterId"]!=ch:
                    raise ValueError("existing binding differs from isolated fixture")
                if action=="continuation" and "followUp" not in ref:
                    ref["followUp"] = {"workId":work,"chapterId":db.chapter(work,target+1)}
                convo = api.request(f"chapters/{ch}/conversation",{})
                bound(convo,ref)
                ref["conversationId"] = convo["id"]
                save()
                if action in ("plan","generation","continuation"):
                    boundary = "\n".join(s["text"] for s in sources[case["work"]] if s["role"]=="brief_confirmed")
                    chapter_outline(db,api,ref,probe["input"],boundary)
                    save()
                if action in ("generation","continuation"):
                    ref["targetWords"]=args.target_words
                    if args.capacity_decision:
                        ref["capacityDecision"]=args.capacity_decision
                    ref["acknowledgeUnknown"]=args.acknowledge_unknown
                    natural_plan(api,ref,prefix+"-"+key,save)
                print(key,work,ch,flush=True)
    save()


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    for arg in ("suite","mapping"):
        parser.add_argument("--"+arg,required=True,type=Path)
    for arg in ("namespace","arm","database","api-base","code-sha"):
        parser.add_argument("--"+arg,required=True)
    parser.add_argument("--mysql",default="mysql")
    parser.add_argument("--mysql-user")
    parser.add_argument("--mysql-port",type=int,default=3306)
    parser.add_argument("--mysql-login-path")
    parser.add_argument("--cases")
    parser.add_argument("--checker-mode", choices=("legacy", "sentence"), default="legacy",
                        help="freeze the product checker for fixed-source probes, without tool access")
    parser.add_argument("--mode",choices=("small","baseline","full"),default="baseline")
    parser.add_argument("--repeat",type=int)
    parser.add_argument("--target-words",type=int,default=1200)
    parser.add_argument("--capacity-decision",choices=("continue_long_chapter",),
                        help="record this isolated operator choice when the capacity report requires it")
    parser.add_argument("--timeout",type=int,default=600)
    parser.add_argument("--acknowledge-unknown",action="store_true",
                        help="allow the product's explicit unknown-consistency acknowledgement for synthetic fixtures")
    parser.add_argument("--after-adoption",type=Path,help="operator adoption receipts; prepare only actual follow-up chapters")
    parser.add_argument("--run-dir",type=Path)
    parser.add_argument("--follow-up-plans",type=Path)
    args=parser.parse_args()
    if not args.namespace or not args.arm or (args.repeat is not None and args.repeat<1) or args.target_words<1:
        parser.error("invalid run identity or repetition/length")
    args.mapping.parent.mkdir(parents=True,exist_ok=True)
    with run_lock(args.mapping.with_suffix(".prepare.lock")):
        run(args)


if __name__=="__main__":
    main()
