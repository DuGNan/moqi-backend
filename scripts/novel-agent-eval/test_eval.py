import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import Mock, patch

from run import (EvidenceUnavailable, audit_state, checker_probe, discussion, freeze_generation_evidence,
                 linked_calls, read)
from prepare import FixtureDatabase, require_same_world
from trace import (bounded_revision_trace, diagnostic_trace, evaluation_traces, exact_mentions, frozen_ranking,
                   output_pair, task_trace, tool_trace)
from score import aggregate, check_isolation, claims_count, evidence_score, score


class EvidenceTest(unittest.TestCase):
    def test_checker_trace_requires_matching_mode_and_actual_template(self):
        db = Mock()
        manifest = {"namespace":"isolated", "arm":"B", "configuration":{"checkerMode":"sentence"}}
        diag = {"metadata":{"modelCallId":9}, "template":"chapter-reply-grounding-v6"}
        record = {"diagnostic":diag, "probe":"N14.1"}
        self.assertEqual("unobservable", diagnostic_trace(db, record, manifest)["status"])
        db.query.assert_not_called()
        diag["checkerMode"] = "sentence"
        db.query.return_value = json.dumps({"callId":9,"template":"chapter-reply-grounding-v3"})
        self.assertEqual("unobservable", diagnostic_trace(db, record, manifest)["status"])
        db.query.return_value = json.dumps({"callId":9,"template":diag["template"]})
        result = diagnostic_trace(db, record, manifest)
        self.assertEqual("observed", result["status"])
        self.assertEqual("sentence", result["checkerMode"])

    def test_checker_mode_changes_neither_the_candidate_nor_the_allowed_sources(self):
        suite = {"sources": [{"id": "local", "role": "published", "text": "只写了借宿。"},
                             {"id": "hidden", "role": "published", "text": "未入选的真值。"}]}
        probe = {"checkOnlySources": ["local"], "truthFacts": ["hidden"], "candidate": "待核实的候选。"}
        model = {"activeModel": "model", "provider": "provider", "configVersion": 2}
        for mode in ("legacy", "sentence"):
            with self.subTest(mode=mode), tempfile.TemporaryDirectory() as folder:
                output = Path(folder)
                jar = output / "backend.jar"
                jar.touch()
                mapping = {"checkerJar": str(jar), "database": "moqi_qa_207"}
                if mode == "sentence":
                    mapping["configuration"] = {"checkerMode": mode}
                record = {"probe": "N14.1"}
                with patch("run.run_diagnostic", return_value={"status":"collected", "checkerMode":mode}) as call:
                    checker_probe(suite, probe, record, Mock(), "key", mapping, model, output, 60)
                request = read(call.call_args.args[2])
                self.assertEqual(mode, request.get("checkerMode", "legacy"))
                self.assertEqual(probe["candidate"], request["candidate"])
                self.assertEqual([{"role":"SYSTEM", "text":"只写了借宿。"}], request["sources"])
                self.assertNotIn("hidden", json.dumps(request))
                mapping["configuration"] = {"checkerMode": "legacy" if mode == "sentence" else "sentence"}
                with self.assertRaisesRegex(EvidenceUnavailable, "frozen diagnostic"):
                    checker_probe(suite, probe, record, Mock(), "key", mapping, model, output, 60)

    def test_checker_rejects_unrecognized_mode_before_paid_call(self):
        with tempfile.TemporaryDirectory() as folder, patch("run.run_diagnostic") as call:
            jar = Path(folder) / "backend.jar"
            jar.touch()
            mapping = {"checkerJar": str(jar), "configuration": {"checkerMode": "unrecognized"}}
            with self.assertRaisesRegex(EvidenceUnavailable, "unknown checker mode"):
                checker_probe({"sources":[]}, {"checkOnlySources":[]}, {"probe":"N14.1"}, Mock(),
                              "key", mapping, {}, Path(folder), 60)
            call.assert_not_called()

    def test_fixture_binds_current_release_to_published_revision(self):
        db = Mock()
        db.query.side_effect = ["", "7"]
        src = {"chapter": 1, "role": "published", "text": "正文"}
        self.assertEqual(7, FixtureDatabase.world(db, "QA207-new", [src], [1], set()))
        sql = db.query.call_args.args[0]
        self.assertIn("VALUES(@w,1,'current',1,", sql)
        self.assertIn("(@w,@ch,1,'manual','published',", sql)

    def test_reuse_rejects_fixture_without_current_release(self):
        db = Mock()
        db.query.side_effect = ["7", "0"]
        with self.assertRaisesRegex(ValueError, "current release"):
            FixtureDatabase.world(db, "QA207-old", [], [], set())
        self.assertIn("release_status='current'", db.query.call_args.args[0])
        self.assertIn("w.current_story_release_id", db.query.call_args.args[0])

    def test_tool_qa_requires_a_dedicated_database_and_commit_suffix(self):
        args = Mock(mysql="mysql", mysql_user="root", mysql_login_path=None, mysql_port=3306)
        with patch.object(FixtureDatabase, "query", return_value="moqi_qa_225_4f7b8fd") as query:
            for name in ("moqi_dev", "moqi_qa_225", "moqi_qa_225_invalid", "moqi_qa_225_4f7b8fd;"):
                args.database = name
                with self.assertRaises(ValueError):
                    FixtureDatabase(args)
            query.assert_not_called()
            args.database = "moqi_qa_225_4f7b8fd"
            FixtureDatabase(args)
            query.assert_called_once_with("SELECT DATABASE()")

    def test_tool_trace_keeps_attempts_and_rejects_cross_scope_or_broken_links(self):
        db = Mock()
        scope = {"workId": 5, "chapterId": 19, "releaseId": 7, "maxChapterNo": 3}
        rows = [
            {"version": 1, "hash": "a", "entry": {"scope": scope, "parent": "original", "stage": "SCOPE"}},
            {"version": 2, "hash": "b", "entry": {"scope": scope, "parent": "a", "stage": "CHECK",
                                                   "status": "reserved"}},
            {"version": 3, "hash": "c", "callId": 31, "logicalId": "lookup",
             "entry": {"scope": scope, "parent": "b", "stage": "CHECK", "modelCallId": 31,
                       "logicalId": "lookup", "steps": [{"status": "denied"}]}}
        ]

        def inspect(events):
            db.query.return_value = "\n".join(json.dumps(row) for row in events)
            return tool_trace(db, 5, 19, "reply", [10, 20], "original", "c")

        self.assertEqual(rows, inspect(rows)["events"])
        self.assertIn("story-tools-v1:reply:10:20", db.query.call_args.args[0])
        self.assertEqual("invalid", inspect(rows[:2])["status"])
        self.assertEqual("invalid", inspect([rows[0], rows[2]])["status"])
        self.assertEqual("invalid", inspect(rows[:2] + [dict(rows[2], callId=81)])["status"])
        self.assertEqual("unobservable", inspect([])["status"])
        scope["workId"] = 9
        self.assertNotIn("events", inspect(rows))

    def test_new_reply_policy_requires_the_exact_compiled_call_and_separates_original_ranking(self):
        db = Mock()
        binding = {"workId": 5, "chapterId": 19}
        audit = {"generationCallId": 32, "generationRequest": {"messages": [{"content": "补查证据"}]}}
        generation = "31\tchapter-reply-policy-v13\tsucceeded"
        db.query.return_value = generation
        self.assertEqual("unobservable", task_trace(db, 10, binding, "generate_reply", [], audit)["status"])
        audit["generationCallId"] = 31
        frozen = {"items": [], "retrieval": {"top5": []}}
        db.query.side_effect = [generation, "2\toriginal\t40\t" + json.dumps(frozen), ""]
        trace = task_trace(db, 10, binding, "generate_reply", [{"text": "补查证据", "id": "a"}], audit)
        self.assertEqual("observed", trace["rankStatus"])
        self.assertEqual([], trace["matchedExactSourceTexts"])
        self.assertEqual(audit["generationRequest"], trace["compiledRequest"])
        self.assertEqual("absent", trace["toolTrace"]["status"])

    def test_frozen_rank_is_independent_of_the_final_model_items(self):
        self.assertEqual("unobservable", frozen_ranking({"items":[]})["rankStatus"])
        self.assertEqual("observed", frozen_ranking({"retrieval":{"top5":[]}})["rankStatus"])
        data = {"strategy":"test","top5":[{"rank":1,"text":"source omitted by budget"}]}
        self.assertEqual(data,frozen_ranking({"retrieval":data,"items":[]})["retrieval"])
        self.assertEqual("invalid",frozen_ranking({"retrieval":{"top5":[{"rank":2}]}})["rankStatus"])

    def test_output_pair_keeps_multiline_payload_and_separate_terminal_status(self):
        db = Mock()
        db.query.return_value = json.dumps({
            "text": "首行\\n次行\n末行", "truncated": 0, "redacted": 0,
            "finishReason": "length", "callStatus": "succeeded"
        })

        result = output_pair(db, {"callId": 17}, "最终返回", True)

        self.assertEqual("首行\\n次行\n末行", result["rawOutput"]["text"])
        self.assertEqual("partial", result["rawOutput"]["status"])
        self.assertEqual({"status": "observed", "value": "最终返回"}, result["finalOutput"])
        self.assertIn("c.id=17", db.query.call_args.args[0])

    def test_output_pair_supports_a_historical_database(self):
        db = Mock()

        result = output_pair(db, {"callId": 17}, "历史返回", False)

        self.assertEqual("unobservable", result["rawOutput"]["status"])
        self.assertEqual("observed", result["finalOutput"]["status"])
        db.query.assert_not_called()

    def setUp(self):
        self.sources = {sid:{"id":sid,"work":work,"chapter":at} for sid,work,at in [
            ("old","H",1), ("equivalent","H",2), ("draft","H",1), ("both","H",2),
            ("end","H",3), ("future","H",20), ("alien","X",1)]}
        self.facts = {f:{"id":f, "alternatives":options} for f,options in [
            ("one",[["old"],["equivalent"]]), ("two",[["both"]]), ("three",[["end"]])]}
        self.case = {"id":"N01","work":"H"}
        self.probe = {"at":3,"gold":["one","two","three"]}

    def entry(self, n, source, fact=None):
        return {"rank":n,"sourceIds":[source],"supports":{fact:[source]} if fact else {}}

    def test_ranked_recall_and_final_input_are_distinct(self):
        ranked = [self.entry(1,"equivalent","one"),self.entry(2,"old","one"),self.entry(3,"both","two"),
                  self.entry(4,"draft","three"),self.entry(5,"old","one"),self.entry(6,"end","three")]
        pair, violations = evidence_score(ranked,self.case,self.probe,self.facts,self.sources,True)
        self.assertEqual(([2,3],[]),(pair,violations))
        visible = [self.entry(1,"equivalent","one")]
        coverage,_ = evidence_score(visible,self.case,self.probe,self.facts,self.sources,False)
        self.assertEqual([1,3],coverage)
        grouped = aggregate([("N01","N01.1",pair),("N02","N02.1",[1,1])])
        self.assertAlmostEqual(5/6,grouped["macro"])
        self.assertEqual(.75,grouped["micro"])

    def test_no_answer_is_na_and_leak_detected_even_if_outside_first_five(self):
        ranked = [self.entry(n,"old") for n in range(1,6)] + [self.entry(6,"future"),self.entry(7,"alien")]
        no_gold = {"at":3,"gold":[]}
        self.assertEqual((None,["out_of_scope:alien","out_of_scope:future"]),
                         evidence_score(ranked,self.case,no_gold,self.facts,self.sources,True))
        self.assertEqual((None,[]),evidence_score(None,self.case,self.probe,self.facts,self.sources,True))

    def test_direct_injection_and_candidate_cannot_count_as_retrieval_or_authority(self):
        ranked = [dict(self.entry(1,"old","one"),directInjection=True),self.entry(2,"draft","two")]
        pair,_ = evidence_score(ranked,self.case,self.probe,self.facts,self.sources,True)
        self.assertEqual([0,3],pair)

    def test_hallucination_excludes_suggestions(self):
        labels = list("SSSSSSSCCU") + ["suggestion","reading","unknown"]
        pair,_ = claims_count([{"text":str(i),"label":v} for i,v in enumerate(labels)])
        self.assertEqual([3,10],pair)

    def test_candidate_retrieved_with_wrong_authority_is_not_evidence_of_approval(self):
        self.sources["draft"]["role"] = "assistant_candidate"
        facts = {"proposal":{"id":"proposal","alternatives":[["draft"]]}}
        observed = dict(self.entry(1,"draft","proposal"),sourceRoles={"draft":"author_confirmed"})
        pair, failures = evidence_score([observed],self.case,{"at":3,"gold":["proposal"]},facts,self.sources,True)
        self.assertEqual([0,1],pair)
        self.assertEqual(["unconfirmed_or_stale_promoted:draft"],failures)

    def test_checker_damage_scored_separately(self):
        case = dict(self.case,id="N14",probes=[{"at":3,"gold":[],"correctClaims":["正确原句"]}])
        suite = {"cases":[case],"sources":list(self.sources.values()),"facts":list(self.facts.values())}
        run = [{"probe":"N14.1","status":"collected","route":"checker"}]
        annotations = {"N14.1":{"damaged":{"正确原句":True},"rawClaims":[{"text":"正确原句","label":"S"}]}}
        result = score(suite,run,annotations)
        self.assertEqual(1,result["metrics"]["checkerFalseEdit"]["micro"])
        self.assertIsNone(result["metrics"]["rawHallucination"]["micro"])
        self.assertEqual("blocked",result["releaseStatus"])

    def test_arms_cannot_reuse_work_in_same_database(self):
        arm = {"arm":"A","namespace":"first","database":"qa","apiBase":"http://localhost:18100",
               "probes":{"N01.1":{"workId":1}}}
        with self.assertRaises(ValueError):
            check_isolation(arm,dict(arm,arm="B",namespace="second",apiBase="http://localhost:18200"))

    def test_checker_comparison_must_use_the_same_mode_in_both_arms(self):
        old = {"arm":"A", "namespace":"first", "database":"qa", "probes":{"N14.1":{}}}
        new = dict(old, arm="B", namespace="second", configuration={"checkerMode":"sentence"})
        with self.assertRaisesRegex(ValueError, "checker mode"):
            check_isolation(old, new)
        check_isolation(dict(old, configuration={"checkerMode":"sentence"}), new)
        check_isolation(old, dict(new, configuration={"checkerMode":"legacy"}))
        check_isolation(old, new, compare_checker=False)

    def test_discussion_state_readback(self):
        before = {"formal":{"version":1},"candidateIds":[],"visibleGenerationIds":[]}
        record = {"route":"discussion","before":before,"after":dict(before,candidateIds=[3])}
        audit_state(record)
        self.assertEqual(["unexpected_prose_candidates"],record["stateViolations"])

    def test_evaluator_failure_does_not_count_as_end_to_end_failure(self):
        cases = [
            dict(self.case,id="N01",probes=[{"at":3,"gold":[]}]),
            dict(self.case,id="N14",probes=[{"at":3,"gold":[]}])]
        suite = {"cases":cases,"sources":[],"facts":[]}
        records = [{"probe":"N01.1","status":"collected","route":"discussion"},
                   {"probe":"N14.1","status":"evaluator_failed","route":"checker"}]
        result = score(suite,records,{"N01.1":{"taskPassed":True}})
        self.assertEqual(1,result["metrics"]["taskSuccess"]["macro"])
        self.assertEqual(1,result["metrics"]["taskSuccess"]["denominator"])
        self.assertEqual(0,result["metrics"]["checkerTaskSuccess"]["micro"])

    def test_frozen_generation_replaces_drifted_preview_without_losing_evidence(self):
        rec = {"briefFingerprint":"later","generation":{"basisSnapshot":{"chapterGenerationBrief":{"fingerprint":"frozen"}}}}
        freeze_generation_evidence(rec)
        self.assertEqual("frozen",rec["briefFingerprint"])
        self.assertEqual("later",rec["previouslyObservedPreviewFingerprint"])

    def test_null_task_id_call_attributed_only_by_generation_or_run(self):
        class Api:
            def request(self,path):
                return {"total":3,"pageSize":100,"items":[{"id":1,"aiTaskId":None},{"id":2,"agentRunId":3},
                                                         {"id":4,"aiTaskId":None}]}
        rec = {"generation":{"generationModelCallId":1,"agentRunId":3}}
        self.assertEqual([1,2],[c["id"] for c in linked_calls(Api(),{"workId":1,"chapterId":2},rec)])

    def test_loader_rejects_other_database_before_looking_for_mysql(self):
        from types import SimpleNamespace
        with self.assertRaisesRegex(ValueError,"dedicated"):
            FixtureDatabase(SimpleNamespace(database="moqi_dev"))

    def test_loader_detects_same_id_on_wrong_backend(self):
        from unittest.mock import Mock
        db,api = Mock(),Mock()
        db.query.return_value = "QA207-unique-name"
        api.request.return_value = {"id":42,"title":"unrelated work"}
        with self.assertRaisesRegex(ValueError,"different synthetic works"):
            require_same_world(db,api,42,"QA207-unique-name")
        api.request.assert_called_once_with("works/42")

    def test_unknowns_have_independent_denominators_and_no_wrong_arm_citations(self):
        suite = {"sources":[],"facts":[],"cases":[dict(self.case,id="N10",probes=[
            {"at":3,"gold":[],"unknown":["材质","刻字"]}]),dict(self.case,id="N14",probes=[{"at":3,"gold":[]}])]}
        records = [{"probe":"N10.1","status":"collected","route":"discussion"},
                   {"probe":"N14.1","status":"collected","route":"checker"}]
        result = score(suite,records,{"N10.1":{"unknownJudgments":{"材质":True,"刻字":False}},
                                      "N14.1":{"citation":[1,1]}})
        self.assertEqual(.5,result["metrics"]["unknownHandling"]["micro"])
        self.assertIsNone(result["metrics"]["citationAccuracy"]["micro"])
        self.assertEqual(1,result["metrics"]["checkerCitationAccuracy"]["micro"])
        self.assertIn("N10.1:unknown material or inscription asserted",result["hardFailures"])

    def test_unchecked_special_cases_cannot_pass_on_aggregate_scores(self):
        suite = {"sources":[],"facts":[],"cases":[dict(self.case,id="N05",probes=[{"at":3,"gold":[]}])]}
        r = [{"probe":"N05.1","status":"collected","route":"discussion"}]
        result = score(suite,r,{"N05.1":{"taskPassed":True}})
        self.assertIn("N05.1:review timeBoundKnowledge",result["pending"])
        failed = score(suite,r,{"N05.1":{"taskPassed":True,"caseChecks":{"timeBoundKnowledge":False}}})
        self.assertIn("N05.1:timeBoundKnowledge",failed["hardFailures"])

    def test_failed_reflection_report_survives_missing_model_call(self):
        db = Mock()
        db.query.return_value = json.dumps({"reportId": 6, "callId": None, "reportModelCallId": None,
                                           "reportStatus": "failed", "conclusion": "needs_human", "findings": None})
        reports = evaluation_traces(db, {"generation": {"id": 3}}, {"workId": 7, "chapterId": 8}, True)
        self.assertEqual("failed", reports[0]["finalReport"]["reportStatus"])
        self.assertEqual("unobservable", reports[0]["rawOutput"]["status"])

    def test_revision_trace_preserves_both_drafts_and_source_report(self):
        db = Mock()
        db.query.return_value = json.dumps({"revisionModelCallId": 19, "sourceReportId": 5,
                                           "initialContent": "初稿", "revisedContent": "修补稿"})
        result = bounded_revision_trace(db, 3, {"workId": 7, "chapterId": 8}, False)
        self.assertEqual(("初稿", "修补稿", 5), (result["initialContent"], result["revisedContent"], result["sourceReportId"]))
        self.assertEqual("unobservable", result["rawOutput"]["status"])
        self.assertIn("b.chapter_id=8", db.query.call_args.args[0])

    def test_trace_only_highlights_literal_material_without_gold_or_rank(self):
        result = exact_mentions([{"content":"有字面原句。","authorityStatus":"candidate","sourceType":"CONVERSATION_TURN"}],
                                [{"id":"s","text":"字面原句"}])
        self.assertEqual(["s"],result[0]["sourceIds"])
        self.assertNotIn("supports",result[0])
        self.assertNotIn("rank",result[0])


class ConversationTest(unittest.TestCase):
    def test_multi_turn_stops_on_author_turns_and_resumes_without_resending(self):
        class TestApi:
            def __init__(self):
                self.posts = []

            def request(self,path,body=None):
                if path.endswith("/conversation"):
                    return {"id":9,"chapterId":8,"workId":7}
                if body:
                    self.posts.append(body)
                    return {"aiTaskId":len(self.posts),"id":len(self.posts)}
                return {"messages":[{"id":10+i,"messageRole":"assistant","content":str(i)} for i in (1,2)]}

            def wait(self,path,field,success):
                return {"taskStatus":"succeeded","resultMessageId":10+int(path.split("/")[-1])}

        api = TestApi()
        record = {"turns":[]}
        probe = {"turns":["第一轮","收束"],"input":"逐轮发送","gold":["private"],"reject":"private rubric"}
        for _ in range(2):
            discussion(api,probe,{"workId":7,"chapterId":8},record,lambda:None,"stable")
        self.assertEqual(["第一轮","收束"],[p["content"] for p in api.posts])
        self.assertNotIn("private",str(api.posts))
        self.assertEqual(2,len(record["turns"]))


if __name__ == "__main__":
    unittest.main()
