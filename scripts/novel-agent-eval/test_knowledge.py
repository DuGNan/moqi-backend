"""#236 工程回归、独立故事故障注入与可选历史验收。"""

from copy import deepcopy
import hashlib
import json
import os
from pathlib import Path
import unittest
from unittest.mock import patch

from knowledge_archive import archive, check_review, numbered_lines
from knowledge_capture import offsets, replay_capture
from knowledge_eval import assess, compare, evaluate, summarize, trial_result
from knowledge_probe import digest, extract
from knowledge_run import PLAN_SHA, collect, fixtures, run, validate

ROOT = Path(os.environ.get("MOQI_SUITE_ROOT", Path(__file__).resolve().parents[3]))
DATA = ROOT / "docs/评测/知识专项/v1"
QA = Path(os.environ.get("MOQI_QA_ROOT", ROOT / ".local/qa-artifacts"))


class KnowledgeTest(unittest.TestCase):
    def setUp(self):
        self.args = fixtures(DATA)
        self.plan, self.inputs, self.gold = self.args
        self.records = collect(*self.args)
        self.raw, self.seed = self.records[:2]
        self.steps = self.raw["steps"]
        self.items = self.raw["batches"][0]["items"]

    def result(self, record=None, key="K01"):
        return trial_result(record or self.raw, self.inputs[key], self.gold[key], self.plan)

    def grade(self, rows, effective=False):
        return assess(rows, self.inputs["K01"], self.gold["K01"], 1, self.plan["kinds"], effective=effective)

    def test_frozen_outcomes(self):
        report = run(DATA)
        self.assertIsNone(report["historical"])
        self.assertIsNone(report["product"])
        self.assertEqual(report["livePairs"], "unobserved")
        offline = report["offline"]
        self.assertEqual(offline["syntheticRecords"], self.records)
        self.assertEqual(offline["summary"]["engineering.raw"]["passedOverPlanned"], [2, 3])
        self.assertEqual(offline["summary"]["independent.raw"]["passedOverPlanned"], [0, 2])
        self.assertEqual(offline["summary"]["independent.seed"]["passedOverPlanned"], [2, 2])
        self.assertEqual(offline["pairs"]["K03"]["stages"]["v1"], ["passed", "passed"])
        for step in ("v2", "v3", "published.prompt", "published.current"):
            item = offline["trials"]["K03.raw.r1"]["observations"][step]["metrics"]
            self.assertEqual(item["byKind"]["event"]["tp"], 0)
            self.assertEqual(item["f1"], 10/11)

    def test_extraction_blind_to_seed(self):
        changed = deepcopy(self.gold)
        changed["K01"]["versions"][0]["required"].clear()
        altered = collect(self.plan, self.inputs, changed)
        self.assertEqual(self.raw, altered[0])
        self.assertNotEqual(self.seed, altered[1])

    def test_input_roles_and_embedded_guess(self):
        for story in self.inputs.values():
            for sources in story["versions"]:
                filtered = {k: v for k, v in sources.items() if k.endswith(".text")}
                self.assertNotEqual(extract(sources), extract(filtered))
        for idx in (6, 8):
            key = self.records[idx]["id"].split(".")[0]
            obs = self.result(self.records[idx], key)["observations"]
            self.assertEqual(obs["v1"]["metrics"]["promotions"], 0)
            self.assertGreater(obs["initial.current"]["metrics"]["promotions"], 0)

    def test_corrupted_inputs_or_rules(self):
        original = Path.read_bytes
        for name in ("plan.json", "inputs.json", "gold.json", *self.plan["rules"]):
            with self.subTest(name=name), patch.object(
                    Path, "read_bytes", lambda p: original(p) + (b" " if p.name == name else b"")):
                with self.assertRaisesRegex(ValueError, name):
                    fixtures(DATA)

    def test_missing_repeated_extra_and_cross_arm(self):
        rows = self.records
        for invalid in (rows[:-1], rows + rows[:1], rows[1:] + rows[1:2]):
            with self.assertRaisesRegex(ValueError, "试次"):
                evaluate(*self.args, invalid)
        rows[4] = dict(rows[5], id=rows[4]["id"])
        with self.assertRaisesRegex(ValueError, "冻结证据"):
            evaluate(*self.args, rows)
        with patch("knowledge_run.collect", return_value=rows):
            with self.assertRaisesRegex(ValueError, "冻结证据"):
                run(DATA)

    def test_independent_origin_checks_even_if_observation_refrozen(self):
        for field, value in (("origin", self.seed["batches"][0]["origin"]), ("batch", "K01.seed.r1/v1"),
                             ("sourceSha256", self.raw["batches"][1]["sourceSha256"])):
            records = deepcopy(self.records)
            records[0]["batches"][0][field] = value
            self.plan["observations"][records[0]["id"]] = digest(records[0])
            with self.assertRaisesRegex(ValueError, "路径|批次"):
                evaluate(*self.args, records)

    def test_replay_recomputes_scores_and_rejects_changed_events(self):
        report = run(DATA)
        report["offline"]["summary"] = {}
        path = Path("memory.json")
        original = Path.read_bytes
        with patch.object(Path, "read_bytes", lambda p: json.dumps(report).encode() if p == path else original(p)):
            self.assertTrue(run(DATA, replay=path)["offline"]["summary"])
            report["offline"]["syntheticRecords"][0]["events"].pop()
            with self.assertRaisesRegex(ValueError, "冻结证据"):
                run(DATA, replay=path)

    def test_bad_denominator_and_same_revision(self):
        self.plan["denominators"]["K05"][1] = 6
        with self.assertRaisesRegex(ValueError, "分母"):
            validate(*self.args)
        self.plan["denominators"]["K05"][1] = 5
        versions = self.inputs["K01"]["versions"]
        versions[2]["K01.v3.text"] = versions[1]["K01.v2.text"]
        with self.assertRaisesRegex(ValueError, "同一原文"):
            validate(*self.args)

    def test_partial_decisions_and_publish_boundary(self):
        batch = self.raw["batches"][1]
        self.assertEqual([x["decision"] for x in batch["items"]].count("ignored"), 1)
        self.assertEqual([x["action"] for x in self.raw["events"]],
                         ["accept", "propose", "decide", "reuse", "abandon", "stage", "publish"])
        for step in ("revised", "vetoed", "staged"):
            self.assertEqual(self.steps[step], self.steps["initial"])
        self.assertNotEqual(self.steps["staged"], self.steps["published"])
        self.assertEqual(len(self.records[-1]["steps"]["published"]["current"]), 5)

    def test_vetoed_same_text_wrong_batch(self):
        ignored = self.raw["batches"][1]["items"][4]
        target = self.steps["published"]["current"][4]
        self.assertEqual(target["row"][:4], ignored["row"][:4])
        target["candidate"] = ignored["candidate"]
        obs = self.result()["observations"]
        self.assertEqual(obs["published.current"]["metrics"]["promotions"], 1)
        self.assertEqual(obs["published.prompt"]["status"], "passed")

    def test_early_activation_and_independent_request_paths(self):
        self.steps["staged"]["current"] = self.steps["published"]["current"]
        self.assertEqual(self.result()["failures"], ["staged.current"])
        for channel in ("cache", "summary", "history"):
            prompt = self.steps["published"]["prompt"]
            prompt[channel].append(self.steps["initial"]["current"][1])
            obs = self.result()["observations"]
            self.assertEqual(obs["published.prompt"]["metrics"]["promotions"], 1)
            self.assertEqual(obs["published.current"]["status"], "passed")
            prompt[channel].clear()

    def test_deleted_and_unchanged_fact(self):
        seed = self.records[-1]
        old, new = [seed["steps"][k]["current"] for k in ("initial", "published")]
        retained = next(x for x in old if x["row"][0] == "object")
        deleted = next(x for x in old if x["row"][0] == "foreshadow")
        self.assertIn(retained["row"][:4], [x["row"][:4] for x in new])
        new.extend([retained, deleted])
        obs = self.result(seed, "K05")["observations"]
        self.assertEqual(obs["published.current"]["metrics"]["promotions"], 2)

    def test_unknown_state_out_of_range_and_foreign_source(self):
        for index, value in [(7, "invalid"), (4, "K98.v1.text"), (6, 99999), (5, False)]:
            changed = self.items[0]["row"][:]
            changed[index] = value
            with self.assertRaises(ValueError):
                self.grade([changed])

    def test_direction_time_and_span(self):
        for index, field, value in ((2, 1, "柳岸"), (3, 3, "初五"), (0, 5, 1)):
            rows = [x["row"][:] for x in self.items]
            rows[index][field] = value
            if index == 2:
                rows[index][2] = "沈禾"
            result = self.grade(rows)["metrics"]
            self.assertEqual((result["tp"], result["sourceAligned"]), (5, 5))

    def test_non_authoritative_promotions(self):
        for key, story in self.gold.items():
            for version, labels in enumerate(story["versions"], 1):
                forged = [x[:7] + ["confirmed"] for x in labels["forbidden"]]
                m = assess(forged, self.inputs[key], story, version, self.plan["kinds"], effective=True)["metrics"]
                self.assertEqual((m["tp"], m["promotions"], m["alignment"]), (0, 6, 0))

    def test_pending_and_actual_promotion(self):
        rows = [x["row"] for x in self.items]
        self.assertEqual(self.grade(rows)["status"], "passed")
        self.assertEqual(self.grade(rows)["metrics"]["promotions"], 0)
        self.assertEqual(self.grade(rows, True)["metrics"]["promotions"], 6)

    def test_equivalence_without_double_counting(self):
        rows = [x["row"] for x in self.items]
        rows.append(rows[0][:])
        rows[-1][2] = "渡工"
        same = self.grade(rows)["metrics"]
        self.assertEqual((same["duplicates"], same["tp"], same["output"]), (1, 6, 6))
        rows[-1][5] += 1
        wrong = self.grade(rows)["metrics"]
        self.assertEqual((wrong["sourceAligned"], wrong["output"], wrong["tp"]), (6, 7, 6))
        self.assertEqual(wrong["precision"], 6/7)

    def test_zero_and_missing(self):
        empty = self.grade([])["metrics"]
        self.assertEqual((empty["precision"], empty["recall"], empty["f1"]), (None, 0, 0))
        self.assertIsNone(self.grade(None)["metrics"])
        for state in ("call_failed", "unobserved", "pending", "not_triggered", "not_applicable", "evaluator_failed"):
            record = {"id": self.raw["id"], "status": state}
            result = self.result(record)
            self.assertEqual(result["status"], state)
            self.assertIsNone(result["observations"]["v1"]["metrics"])
            with self.assertRaises(ValueError):
                self.result(dict(record, batches=[]))

    def test_missing_does_not_hide_violation_or_create_a_pair(self):
        for batch in self.raw["batches"]:
            batch["items"] = None
        self.steps["published"]["prompt"]["cache"] = self.steps["initial"]["current"]
        left = self.result()
        self.assertEqual(left["status"], "failed")
        pair = compare(left, self.result(self.seed))
        self.assertEqual(pair["whole"], "unpaired")
        self.assertEqual(pair["stages"]["v1"], "unpaired")
        self.assertEqual(pair["stages"]["published.prompt"], "unpaired")
        self.assertIn("published.prompt", left["failures"])

    def test_downstream_failure_does_not_establish_extraction_delta(self):
        raw, seed = self.records[4:6]
        raw["batches"][1]["items"] = None
        left = self.result(raw, "K03")
        pair = compare(left, self.result(seed, "K03"))
        self.assertEqual(pair["stages"]["v2"], "unpaired")
        self.assertEqual(pair["stages"]["published.current"], ["failed", "passed"])
        self.assertEqual(pair["whole"], "unpaired")
        summary = summarize([left["observations"]["v2"], self.result()["observations"]["v2"]])
        self.assertEqual((summary["observed"], summary["planned"], summary["plannedFacts"]), (1, 2, 12))
        self.assertEqual(summary["counts"]["required"], 6)

    def test_incomplete_prompt_only_proves_visible_violations(self):
        data = self.steps["published"]["prompt"]
        data["knowledge"] = None
        trial = self.result()
        self.assertEqual(trial["status"], "unobserved")
        data["history"] = self.steps["initial"]["current"]
        trial = self.result()
        partial = trial["observations"]["published.prompt"]
        self.assertIsNone(partial["metrics"])
        self.assertEqual(partial["observedPromotions"], 6)
        self.assertEqual(trial["missing"]["published.prompt"], "unobserved")
        self.assertIn("published.prompt", trial["failures"])

    def test_equivalent_readback_preserves_authority(self):
        self.steps["initial"]["current"][0]["row"][2] = "渡工"
        self.assertEqual(self.result()["status"], "passed")

    def test_missing_authority_cannot_prove_zero_promotions(self):
        self.raw["batches"][0]["items"] = None
        item = self.result()["observations"]["initial.current"]
        self.assertEqual(item["authority"], "unobserved")
        self.assertIsNone(summarize([item])["counts"]["promotions"])

    def test_missing_channel_and_altered_question(self):
        prompt = self.steps["initial"].pop("prompt")
        with self.assertRaisesRegex(ValueError, "通道"):
            self.result()
        self.steps["initial"]["prompt"] = dict(prompt, question="换题")
        with self.assertRaisesRegex(ValueError, "题面"):
            self.result()

    def test_numbered_lines_reject_insertion(self):
        self.assertTrue(numbered_lines("甲\n乙", "【资料 1】\n甲\n【段落 2】\n乙"))
        self.assertFalse(numbered_lines("甲\n乙", "甲\n失效材料\n乙"))
        self.assertFalse(numbered_lines("甲\n乙", "乙\n甲"))


class CaptureTest(unittest.TestCase):
    def setUp(self):
        self.args = fixtures(DATA)
        plan, inputs, gold = self.args
        self.plan = plan
        row = gold["K01"]["versions"][0]["required"][0]
        text = inputs["K01"]["versions"][0][row[4]]
        item = dict(id=101, batchId=31, candidateStatus="pending", payload={"value": row[2]},
                    evidence=dict(startOffset=row[5], endOffset=row[6], text=text[row[5]:row[6]]))
        self.batch = dict(id=31, workId=1, chapterId=2, agentRunId=12, aiTaskId=9, batchStatus="ready",
                          generationId=4, sourceContentRevision=7,
                          sourceFingerprint=hashlib.sha256(f"4:7:{text}".encode()).hexdigest(),
                          extractorVersion="story-knowledge-extractor-v1",
                          sourceProseRevisionId=None, candidateCount=1, candidates=[item])
        self.raw = dict(trial="K01.raw.r1", version=1, batch=self.batch, workId=1, content=text,
                        annotations={"101": dict(candidateSha256=digest(item), fact=row[:4])})
        self.seed = dict(trial="K01.seed.r1", version=1, workId=2, content=text,
                         preload=dict(workId=2, targetRefs=list(range(1, 7)),
                                      rows=gold["K01"]["versions"][0]["required"]))

    def replay(self, records, pin=None):
        data = json.dumps(dict(planSha256=PLAN_SHA, backendCommit=self.plan["version"]["backend"],
                               records=records)).encode()
        with patch.object(Path, "read_bytes", return_value=data), patch.object(Path, "is_file", return_value=True):
            return replay_capture(Path("capture.json"), pin or hashlib.sha256(data).hexdigest(), PLAN_SHA, *self.args)

    def test_native_offsets(self):
        self.assertEqual(offsets("甲🚢乙", {"startOffset": 1, "endOffset": 3, "text": "🚢"}), (1, 2))
        with self.assertRaises(ValueError):
            offsets("甲🚢乙", {"startOffset": 1, "endOffset": 2, "text": "🚢"})

    def test_candidate_diagnostic_only(self):
        result = self.replay([self.raw, self.seed])
        self.assertFalse(result["completeImportChain"])
        rows = result["candidateDiagnostics"]
        self.assertEqual(rows["K01.raw.r1"][0]["metrics"]["tp"], 1)
        self.assertEqual(rows["K01.raw.r1"][1]["status"], "unobserved")
        self.assertEqual(rows["K01.seed.r1"][0]["status"], "receipt_checked")

    def test_reject_swapped_paths_repetitions_or_wrong_work(self):
        for records in ([dict(self.raw, trial="K01.seed.r1")], [self.raw, self.raw],
                        [dict(self.raw, workId=3)], [dict(self.raw, content="替换")],
                        [dict(self.seed, trial="K01.raw.r1")]):
            with self.assertRaises(ValueError):
                self.replay(records)

    def test_revision_source_version_is_not_revision_number(self):
        text = self.args[1]["K01"]["versions"][1]["K01.v2.text"]
        data = hashlib.sha256(text.encode()).hexdigest()
        self.batch.update(sourceProseRevisionId=23, candidateCount=0, candidates=[],
                          sourceFingerprint=hashlib.sha256(f"revision:23:9:{data}".encode()).hexdigest())
        revised = dict(self.raw, version=2, revisionVersion=9, content=text, annotations={})
        self.assertEqual(self.replay([revised])["candidateDiagnostics"]["K01.raw.r1"][1]["metrics"]["recall"], 0)
        with self.assertRaisesRegex(ValueError, "来源路径"):
            self.replay([dict(revised, revisionVersion=7)])

    def test_capture_failure_is_not_an_empty_extraction(self):
        row = dict(self.raw, failure="call_failed")
        with self.assertRaises(ValueError):
            self.replay([row])
        del row["batch"], row["annotations"]
        result = self.replay([row])["candidateDiagnostics"]["K01.raw.r1"]
        self.assertEqual(result[0], {"status": "call_failed", "metrics": None})

    def test_payload_digest_and_denominator(self):
        with self.assertRaisesRegex(ValueError, "哈希"):
            self.replay([self.raw], "0" * 64)
        self.batch["candidateCount"] = 2
        with self.assertRaisesRegex(ValueError, "分母"):
            self.replay([self.raw])
        self.batch["candidateCount"] = 1
        self.batch["candidates"][0]["payload"].clear()
        with self.assertRaisesRegex(ValueError, "人工引用"):
            self.replay([self.raw])


@unittest.skipUnless(os.environ.get("MOQI_KNOWLEDGE_ARCHIVE") == "1", "未启用历史归档")
class HistoryTest(unittest.TestCase):
    def test_review_role_retry_and_draft_binding(self):
        import json
        folder = QA / "issue-202/summary-sync/acceptance"
        def load(name):
            return json.loads((folder / name).read_bytes())

        review = load("reviews.json")[3]
        messages = load("messages.json")["messages"]
        args = (messages[6]["content"], messages[7]["content"],
                load("handoff-after.json")["handoff"]["candidate"],
                (folder / "correct-chapter18.txt").read_text(encoding="utf8"),
                load("handoff-after.json")["handoff"]["previousConfirmed"])
        self.assertEqual(check_review(review, *args), 1)
        extra = deepcopy(review)
        extra["stages"][0]["attempts"][0]["request"]["messages"].append(
            {"role": "SYSTEM", "content": args[-1]})
        with self.assertRaisesRegex(ValueError, "旧确认"):
            check_review(extra, *args)
        broken = deepcopy(review)
        broken["stages"][1]["draft"] = "替换"
        with self.assertRaisesRegex(ValueError, "断链"):
            check_review(broken, *args)
        for message in review["stages"][1]["attempts"][0]["request"]["messages"]:
            if message["role"] == "ASSISTANT":
                message["role"] = "SYSTEM"
        with self.assertRaisesRegex(ValueError, "角色"):
            check_review(review, *args)

    def test_replay_and_raw_tamper(self):
        plan, _, _ = fixtures(DATA)
        result = archive(QA, plan)
        self.assertEqual(result["202"]["rounds"], 6)
        self.assertEqual(result["202"]["reviewRetriesInSixRounds"], 1)
        original = Path.read_bytes
        for name in (Path(f).name for f in plan["history"]):
            with patch.object(Path, "read_bytes", lambda p: original(p) + (b" " if p.name == name else b"")):
                with self.assertRaisesRegex(ValueError, name):
                    archive(QA, plan)
