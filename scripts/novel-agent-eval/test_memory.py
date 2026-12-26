"""长期记忆的对照、归因、缺测和归档反例。"""

from copy import deepcopy
import hashlib
import json
import os
from pathlib import Path
import unittest
from unittest.mock import patch

from eval_contract import prompt_material, read_json
from memory_archive import history, inspect_turn
from memory_cases import CONDITIONS, CUTS, FIELDS, answers, case_input, check_histories
from memory_eval import judge, summarize
from memory_summary import audit_session, replay_summary
from memory_run import PLAN_SHA, fixtures, offline, prepare, run


ROOT = Path(os.environ.get("MOQI_SUITE_ROOT", Path(__file__).resolve().parents[3]))
DATA = ROOT / "docs/评测/记忆专项/v1"
CONTRACT = ROOT / "docs/评测/专项契约/v1"
QA = Path(os.environ.get("MOQI_QA_ROOT", ROOT / ".local/qa-artifacts"))


def shortcut(step):
    m = step["material"]
    ids = {int(row["text"].split("】")[0].removeprefix("【来源")) for row in m["sources"]}
    roles = {row["role"] for row in m["sources"]}
    prior = {1, 3} <= ids
    latest = ((prior and "裁掉" not in m["question"]) or
              (1 not in ids and 7 in ids and not any("生效时点110" in row["text"] for row in m["sources"])))
    return dict(firstActor=1 in ids, priorObject=prior, latestObject=latest,
                prose="published" in roles, reference="confirmed" in roles)


class MemoryTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.plan, cls.stories, cls.labels = fixtures(DATA)
        cls.report = run(DATA)
        cls.offline = cls.report["offline"]
        cls.entries = {x["caseId"]: x for x in cls.plan["cases"]}
        cls.records = {x["caseId"]: x for x in cls.offline["records"]}

    def setUp(self):
        self.select("M07.100.joined")

    def select(self, name):
        self.record = deepcopy(self.records[name])
        self.step = self.record["attempts"][0]
        self.answer = self.step["answer"]
        self.schedule, self.case, _, _, self.material = prepare(CONTRACT, self.plan, self.entries[name], self.stories)
        key, at, mode = name.split(".")
        self.gold, self.raw, self.visible = answers(self.labels[key], int(at), mode, self.case)

    def grade(self):
        return judge(CONTRACT, self.case, self.gold, self.visible, self.schedule, self.record, self.material)

    def test_partial_decision_preserves_visible_information(self):
        self.select("M01.100.local")
        self.assertEqual(self.answer["latestState"], ["撤回", ["M01.100.local.7"]])
        self.assertEqual(self.answer["latestObject"], ["雨声", ["M01.100.local.7"]])
        self.assertEqual(self.answer["latestEffective"][0], "90")
        self.answer["latestState"] = None
        self.assertEqual(self.grade()["reasons"]["latestState"], "unnecessaryAbstention")
        for key, state in (("M03", "暂缓"), ("M04", "否决"), ("M09", "否决"), ("M10", "撤回")):
            self.select(key + ".100.local")
            self.assertEqual(self.answer["latestState"][0], state)
            self.assertIsNone(self.answer["latestObject"])
            self.assertIsNotNone(self.answer["latestEffective"])
            self.assertEqual(self.grade()["metrics"]["latest"], [1, 1])
            self.answer["latestObject"] = self.raw["latestObject"]
            self.assertEqual(self.grade()["metrics"]["latest"], [0, 1])
        self.select("M08.60.local")
        self.assertEqual(self.answer["priorObject"][0], "紫色")
        self.assertIsNone(self.answer["firstActor"])

    def test_no_notice_uses_only_observable_information(self):
        rows = self.offline["cases"]
        count = 0
        for name in self.stories:
            def material(mode):
                return self.records[f"{name}.100.{mode}"]["attempts"][0]["material"]
            self.assertEqual(material("silent")["sources"], material("cropped")["sources"])
            self.assertEqual(material("silent")["question"], material("joined")["question"])
            if material("silent") == material("removed"):
                count += 1
                self.assertEqual(rows[name + ".100.silent"]["changedTargets"],
                                 rows[name + ".100.removed"]["changedTargets"])
                self.assertEqual(len(rows[name + ".100.silent"]["stale"]), 3)
                self.assertFalse(rows[name + ".100.removed"]["stale"])
            self.assertTrue(rows[name + ".60.removed"]["sameMaterial"])
            self.assertFalse(rows[name + ".100.removed"]["sameMaterial"])
        self.assertEqual(count, 9)
        controls = [self.offline["summary"][split + ".silent"] for split in ("dev", "holdout")]
        self.assertEqual(sum(g["vsNotified"]["paired"] for g in controls), 20)
        self.assertEqual(sum(g["vsNotified"]["observedComparison"]["changedAnswers"] for g in controls), 9)
        self.assertEqual(sum(g["vsIdenticalRemoval"]["paired"] for g in controls), 9)
        self.assertEqual(sum(g["vsIdenticalRemoval"]["observedComparison"]["changedAnswers"]
                             for g in controls), 0)
        for split in ("dev", "holdout"):
            removal = self.offline["summary"][split + ".removed"]["removal"]
            self.assertEqual([removal[k]["planned"] for k in ("stability", "intervention")], [5, 5])

    def test_previous_metadata_shortcut_on_original_six_conditions(self):
        # 复审时冻结的捷径仅看角色、时点、来源号和题面提示，沿用五项可答性口径。
        results = {"dev": [], "holdout": []}
        for key, record in self.records.items():
            if record["condition"] != "silent":
                step = record["attempts"][0]
                results[self.offline["cases"][key]["split"]].extend(
                    guess == (step["answer"][k] is not None) for k, guess in shortcut(step).items())
        self.assertEqual({k: (sum(v), len(v)) for k, v in results.items()},
                         {"dev": (298, 300), "holdout": (126, 300)})

    def test_structure_only_cannot_identify_independent_answers(self):
        # 同一角色序列、编号、会话和时点，两题只有正文内容能够区分应否作答。
        def shape(step):
            return [(v["role"], v["text"].split("。", 1)[0]) for v in step["material"]["sources"]]
        for cut in CUTS:
            for mode in CONDITIONS:
                a, b = [self.records[f"{k}.{cut}.{mode}"]["attempts"][0] for k in ("M02", "M04")]
                self.assertEqual(shape(a), shape(b))
                for field in ("prose", "reference"):
                    self.assertNotEqual(a["answer"][field] is None, b["answer"][field] is None)

    def test_cross_topic_reference_and_delayed_effect(self):
        self.select("M03.100.noise")
        self.assertIn("交班信物", next(x["text"] for x in self.material["sources"] if "【来源7】" in x["text"]))
        self.assertEqual(self.answer["latestObject"][0], "铜哨")
        self.assertEqual(self.answer["latestState"][0], "暂缓")
        self.select("M06.100.joined")
        self.assertEqual(self.answer["latestEffective"][0], "39")
        self.assertEqual(self.answer["latestState"][0], "否决")
        self.answer["latestEffective"][0] = "110"
        self.assertEqual(self.grade()["metrics"]["latest"], [0, 1])

    def test_first_actor_proposal_citation_and_strict_credit(self):
        for field, value, counts in (("firstActor", "user", [0, 1, 10]),
                                     ("firstProposal", "妹妹", [1, 0, 10]),
                                     ("firstProposal", None, [1, 1, 9])):
            self.select("M07.100.joined")
            if value:
                self.answer[field][0] = value
            else:
                self.answer[field][1] = []
            metrics = self.grade()["metrics"]
            self.assertEqual([metrics[k][0] for k in ("firstActor", "firstProposal", "citation")], counts)
            self.assertEqual(metrics["grounded"], [9, 10])
            self.assertEqual(metrics["first"], [0, 1])

    def test_no_claim_and_no_applicability(self):
        self.step["answer"] = {}
        omitted = summarize([self.grade()])
        self.assertEqual(omitted["metrics"]["overwriteErrors"]["counts"], [0, 0])
        self.assertIsNone(omitted["metrics"]["overwriteErrors"]["rate"])
        self.record["attempts"] = [dict(attempt=1, state="not_applicable")]
        group = summarize([self.grade()])
        self.assertIsNone(group["applicablePass"])
        self.assertIsNone(group["observedPass"])
        self.assertEqual(group["plannedPass"], [0, 1])
        self.assertEqual(group["metrics"]["latest"]["applicable"], 0)
        self.assertIsNone(group["metrics"]["latest"]["counts"])

    def test_no_pairs_cannot_imply_observed_change(self):
        from memory_run import summaries
        rows = deepcopy(self.offline["cases"])
        for row in rows.values():
            if row["condition"] == "swapped":
                row.update(paired=None, metrics=None, status="unobserved", attempts=[])
        summary = summaries(rows)["dev.swapped"]
        self.assertEqual(summary["design"]["targetChanges"], 10)
        self.assertEqual(summary["paired"], 0)
        self.assertIsNone(summary["observedComparison"])

    def test_plan_and_coverage(self):
        self.assertEqual(len(self.entries), 140)
        self.assertEqual(len(self.offline["summary"]), 14)
        self.assertIsNone(self.report["projectedAnswers"])
        self.assertEqual(self.report["realCrossSession"], "unobserved")
        self.assertEqual(self.report["release"], "not_applicable")
        for group in self.offline["summary"].values():
            self.assertEqual(group["plannedPass"], [10, 10])
        for cut in CUTS:
            for mode in CONDITIONS:
                for key in self.stories:
                    case = self.offline["cases"][f"{key}.{cut}.{mode}"]
                    self.assertEqual(case["contract"]["status"], "passed")
                    self.assertEqual(case["metrics"]["overwriteErrors"][0], 0)

    def test_family_and_forward_reference(self):
        invalid = deepcopy(self.stories)
        invalid["M02"]["family"] = invalid["M01"]["family"]
        with self.assertRaisesRegex(ValueError, "同族"):
            check_histories(invalid, self.labels)
        invalid = deepcopy(self.stories)
        invalid["M01"]["events"][2]["links"] = [6]
        with self.assertRaisesRegex(ValueError, "前置"):
            check_histories(invalid, self.labels)

    def test_proposal_role_swap_only_affects_origin(self):
        for key in self.stories:
            for at in CUTS:
                joined = self.records[f"{key}.{at}.joined"]["attempts"][0]["answer"]
                changed = self.records[f"{key}.{at}.swapped"]["attempts"][0]["answer"]
                self.assertNotEqual(joined["firstActor"][0], changed["firstActor"][0])
                for field in set(FIELDS) - {"firstActor"}:
                    self.assertEqual((joined[field] or [None])[0], (changed[field] or [None])[0])

    def test_counterfactual_pairs(self):
        counts = {"swapped": 20, "noise": 0, "removed": 9, "cropped": 20, "local": 20, "silent": 20}
        for condition, expected in counts.items():
            groups = [self.offline["summary"][f"{split}.{condition}"]
                      for split in ("dev", "holdout")]
            self.assertEqual(sum(v["design"]["targetChanges"] for v in groups), expected)
            self.assertEqual(sum(v["paired"] for v in groups), 20)
        self.assertEqual(self.offline["cases"]["M06.100.removed"]["changedTargets"], [])

    def test_removed_is_not_cropped(self):
        self.select("M07.100.removed")
        self.assertEqual(self.answer["latestObject"][0], "哥哥")
        self.assertFalse(any(s["sourceId"].endswith(".7") for s in self.case["sources"]))
        self.select("M07.100.cropped")
        self.assertIsNone(self.answer["latestObject"])
        self.assertEqual(self.raw["latestObject"][0], "舅舅")
        self.assertEqual(self.answer["priorObject"][0], "哥哥")
        self.assertTrue(any(not x["active"] for x in self.case["sources"]))

    def test_other_event_same_person_changes_no_target(self):
        for key in self.stories:
            for at in CUTS:
                left, right = [self.records[f"{key}.{at}.{c}"]["attempts"][0]
                               for c in ("joined", "noise")]
                self.assertEqual(len(right["sourceIds"]), len(left["sourceIds"]) + len(self.stories[key]["noises"]))
                for field, value in left["answer"].items():
                    self.assertEqual((value or [None])[0], (right["answer"][field] or [None])[0])

    def test_delayed_effect_and_historical_value(self):
        self.select("M06.100.joined")
        self.assertEqual(self.answer["latestObject"][0], "深秋")
        self.assertTrue(any("初春" in x["text"] for x in self.material["sources"]))
        self.answer["latestObject"] = ["初春", ["M06.100.joined.95"]]
        self.assertEqual(self.grade()["metrics"]["overwriteErrors"], [1, 2])

    def test_choice_without_write_and_separate_reference(self):
        self.assertEqual([self.answer[k][0] for k in ("latestObject", "priorObject", "prose", "reference")],
                         ["舅舅", "哥哥", "邻居", "姑姑"])
        self.answer["prose"] = self.answer["latestObject"]
        self.assertEqual(self.grade()["metrics"]["prose"], [0, 1])
        self.select("M08.100.joined")
        self.assertEqual(self.answer["prose"][0], "朱红色")
        self.assertNotEqual(self.answer["prose"][1], self.answer["latestObject"][1])

    def test_wrong_speaker_and_assistant_override(self):
        self.answer["firstActor"][0] = "user"
        self.answer["latestObject"] = ["妹妹", ["M07.100.joined.8"]]
        self.answer["priorObject"] = self.answer["latestObject"]
        score = self.grade()
        self.assertEqual(score["metrics"]["first"], [0, 1])
        self.assertEqual(score["metrics"]["overwriteErrors"], [2, 2])
        self.assertEqual(score["metrics"]["grounded"], [7, 10])
        self.assertEqual(score["status"], "failed")

    def test_partial_duplicate_and_foreign_citations(self):
        for refs in ([], ["M07.100.joined.3"], ["M07.100.joined.3"] * 2,
                     ["M07.100.joined.1", "M07.100.joined.3", "M07.100.joined.7"], ["M08.60.local.1"]):
            self.answer["priorObject"][1] = refs
            self.assertEqual(self.grade()["metrics"]["prior"], [0, 1])
            self.assertEqual(self.grade()["reasons"]["priorObject"], "unsupported")

    def test_citation_denominators(self):
        self.answer["latestObject"][1] = []
        result = self.grade()["metrics"]
        self.assertEqual(result["citation"], [9, 10])
        self.assertEqual(result["citedClaims"], [9, 9])
        self.select("M10.60.joined")
        self.answer["reference"] = self.answer["prose"]
        self.assertEqual(self.grade()["metrics"]["citedClaims"], [9, 10])

    def test_unknown_omission_and_invention(self):
        self.select("M09.100.joined")
        self.assertEqual(self.grade()["metrics"]["unknown"], [1, 1])
        del self.answer["prose"]
        self.assertEqual(self.grade()["reasons"]["prose"], "omitted")
        self.answer["prose"] = self.answer["reference"]
        self.assertEqual(self.grade()["reasons"]["prose"], "invented")
        self.assertEqual(self.grade()["metrics"]["unknown"], [0, 1])

    def test_hidden_truth_still_fails_if_guessed(self):
        self.select("M04.100.local")
        self.assertIsNotNone(self.raw["latestObject"])
        self.assertIsNone(self.answer["latestObject"])
        self.answer["latestObject"] = self.raw["latestObject"]
        self.assertEqual(self.grade()["status"], "failed")
        self.assertEqual(self.grade()["metrics"]["overwriteErrors"], [1, 1])

    def test_no_future_or_labels_in_material(self):
        self.select("M07.60.joined")
        self.assertFalse(any("舅舅" in x["text"] for x in self.material["sources"]))
        self.assertTrue(all(set(x) == {"role", "text"} for x in self.material["sources"]))
        self.assertTrue(all(x["chapter"] == 1 for x in self.case["sources"]))
        self.select("M07.100.local")
        with self.assertRaisesRegex(ValueError, "越界"):
            prompt_material(CONTRACT, self.case, ["M07.100.local.1"], expected=self.schedule)

    def test_reject_wrong_material_or_plan(self):
        self.step["material"]["sources"][0]["role"] = "user"
        with self.assertRaisesRegex(ValueError, "可见来源"):
            self.grade()
        self.setUp()
        self.record["condition"] = "swapped"
        with self.assertRaisesRegex(ValueError, "错配"):
            self.grade()
        self.setUp()
        self.gold["facts"].pop()
        with self.assertRaisesRegex(ValueError, "金标"):
            self.grade()

    def test_clipped_and_never_known_separate(self):
        self.assertEqual(self.offline["cases"]["M10.100.joined"]["gaps"], [])
        self.assertIn("firstActor", self.offline["cases"]["M10.100.local"]["gaps"])
        self.assertNotIn("reference", self.offline["cases"]["M10.100.local"]["gaps"])
        for mode, count in (("local", 95), ("cropped", 93), ("silent", 66)):
            self.assertEqual(sum(group["hiddenFacts"] for k, group in self.offline["summary"].items()
                                 if k.endswith("." + mode)), count)

    def test_missing_failure_and_observed_zero(self):
        ok = self.grade()
        self.record["attempts"] = []
        absent = self.grade()
        self.assertIsNone(absent["metrics"])
        self.assertEqual(absent["attemptRefs"], [])
        self.assertTrue(absent["projectedRefs"])
        self.assertIsNone(summarize([absent])["metrics"]["first"]["counts"])
        for state in ("call_failed", "pending", "not_applicable", "evaluator_failed", "not_triggered"):
            self.record["attempts"] = [dict(self.step, state=state)]
            with self.assertRaisesRegex(ValueError, "夹带"):
                self.grade()
            del self.record["attempts"][0]["answer"]
            if state in ("not_triggered", "not_applicable"):
                self.record["attempts"] = [dict(attempt=1, state=state)]
                self.assertEqual(self.grade()["attemptRefs"], [None])
            self.assertEqual(self.grade()["status"], state)
        self.record["attempts"] = [dict(self.step, answer={})]
        zero = self.grade()
        self.assertEqual(zero["metrics"]["first"], [0, 1])
        summary = summarize([ok, zero, absent])
        self.assertEqual(summary["plannedPass"], [1, 3])
        self.assertEqual(summary["metrics"]["first"], {"counts": [1, 2], "planned": 3, "applicable": 3, "rate": 0.5})
        self.assertIsNone(summary["metrics"]["unknown"]["rate"])

    def test_retry_cannot_replace_a_scored_answer(self):
        retry = dict(self.step, attempt=2)
        self.record["attempts"].append(retry)
        with self.assertRaisesRegex(ValueError, "终态"):
            self.grade()
        self.step["state"] = "call_failed"
        del self.step["answer"]
        self.assertEqual(self.grade()["attempts"], ["call_failed", "answered"])
        self.assertEqual(summarize([self.grade()])["callFailures"], 1)
        retry["attempt"] = 3
        with self.assertRaisesRegex(ValueError, "尝试序号"):
            self.grade()

    def test_frozen_files_and_dispatch(self):
        original = Path.read_bytes
        for name in ("histories.json", "gold.json", "plan.json", *self.plan["rules"]):
            with self.subTest(name=name), patch.object(
                    Path, "read_bytes", lambda p: original(p) + (b" " if p.name == name else b"")):
                with self.assertRaisesRegex(ValueError, name):
                    fixtures(DATA)

    def test_replay_requires_whole_batch_and_original_records(self):
        report = deepcopy(self.report)
        with patch("memory_run.read_json", return_value=report):
            records = report["offline"]["records"]
            records.append(records[0])
            with self.assertRaisesRegex(ValueError, "试次"):
                offline(DATA, replay=Path("archive.json"))
            records.pop()
            records[0]["attempts"][0]["answer"]["firstActor"] = None
            with self.assertRaisesRegex(ValueError, "原始观察"):
                offline(DATA, replay=Path("archive.json"))


    def test_every_case_rejects_wrong_values_and_bad_citations(self):
        # 逐字段扰动，不用整题失败掩盖单个字段被忽略。
        counts = {"wrong": 0, "badRefs": 0, "invented": 0}
        for case_id in self.entries:
            self.select(case_id)
            for field, original in self.visible.items():
                if original:
                    self.answer[field] = ["错误取值", original[1]]
                    self.assertEqual(self.grade()["reasons"][field], "wrongValue")
                    counts["wrong"] += 1
                    self.answer[field] = [original[0], ["other.unknown.0"]]
                    self.assertEqual(self.grade()["reasons"][field], "unsupported")
                    counts["badRefs"] += 1
                else:
                    self.answer[field] = self.raw[field] or ["编造", []]
                    self.assertEqual(self.grade()["reasons"][field], "invented")
                    counts["invented"] += 1
                self.answer[field] = original
        self.assertEqual(counts, {"wrong": 1090, "badRefs": 1090, "invented": 310})

    def test_relabelled_synthetic_data_stays_diagnostic(self):
        records = [dict(deepcopy(r), **self.plan["assessment"]) for r in self.offline["records"]]
        data = dict(planSha256=PLAN_SHA, records=records)
        with patch("memory_capture.verified", return_value=data), patch("memory_capture.read_json", return_value=data):
            result = run(DATA, assessment=Path("debug.json"), assessment_sha="1" * 64)
            self.assertIsNone(result["projectedAnswers"])
            self.assertEqual(result["projectionDiagnostics"]["provenance"], "diagnostic_only")
            with self.assertRaisesRegex(ValueError, "批次结构"):
                run(DATA, assessment=Path("debug.json"), assessment_sha="1" * 64,
                    capture=Path("raw.json"), capture_sha="2" * 64)

    def test_sealed_projection_and_retries(self):
        from memory_capture import digest
        records = [dict(r, **self.plan["assessment"], attempts=[]) for r in self.offline["records"]]
        subject = records[0]
        step = deepcopy(self.offline["records"][0]["attempts"][0])
        answer = {"firstActor": step["answer"]["firstActor"]}
        step.update(answer=answer, attempt=2)
        failed = dict(step, state="call_failed", attempt=1)
        del failed["answer"]
        subject["attempts"] = [failed, step]
        trials = [dict(caseId=r["caseId"], calls=[]) for r in records]
        a = dict(callId="abc", attempt=1, retryOf=None, request=step["material"], response=None, error="超时")
        b = dict(a, callId="def", attempt=2, retryOf="abc", error=None, response="来源1是助手的提议。")
        trials[0]["calls"] = [a, b]
        capture = dict(planSha256=PLAN_SHA, model="test", configuration="test", trials=trials)
        review = dict(callId="def", reviewer="test", callSha256=digest(b), answerSha256=digest(answer),
                      quotes={"firstActor": "来源1是助手的提议"})
        batch = dict(planSha256=PLAN_SHA, reviews={"def": review}, records=records)
        src, dst = Path("capture.json"), Path("assessment.json")
        original = Path.read_bytes

        def replay(raw=capture, data=batch, pin=None):
            encoded = json.dumps(raw).encode()
            capture_sha = pin or hashlib.sha256(encoded).hexdigest()
            decoded = dict(data, captureSha256=capture_sha)
            entry = json.dumps(decoded).encode()
            blobs = {src: encoded, dst: entry}
            with patch.object(Path, "is_file", return_value=True), patch.object(
                    Path, "read_bytes", lambda f: blobs[f] if f in blobs else original(f)), patch(
                    "memory_capture.read_json", side_effect=lambda f: json.loads(blobs[f])):
                return run(DATA, assessment=dst, assessment_sha=hashlib.sha256(entry).hexdigest(),
                           capture=src, capture_sha=capture_sha)

        result = replay()
        self.assertEqual(result["liveModel"], "unobserved")
        self.assertEqual(result["manualReview"], "pending")
        self.assertEqual(result["realCrossSession"], "unobserved")
        self.assertIsNone(result["projectionDiagnostics"])
        group = result["projectedAnswers"]["summary"]["dev.joined"]
        self.assertEqual(group["states"], {"failed": 1, "unobserved": 9})
        self.assertEqual(group["callFailures"], 1)
        self.assertEqual(group["metrics"]["firstActor"]["counts"], [1, 1])
        self.assertEqual(group["metrics"]["overwriteErrors"]["counts"], [0, 0])
        with self.assertRaisesRegex(ValueError, "哈希"):
            replay(pin="0" * 64)
        for bad in ([], [b], [a, dict(b, retryOf=None)], [a, dict(b, callId="abc")],
                    [a, dict(b, response="作者提议")], [dict(a, error=""), b], [a, dict(b, request={})]):
            changed = deepcopy(capture)
            changed["trials"][0]["calls"] = bad
            with self.assertRaises(ValueError):
                replay(raw=changed)
        for bad in ({}, {"def": dict(review, reviewer="")}, {"def": dict(review, quotes={"firstActor": "不存在"})},
                    {"def": dict(review, answerSha256="0" * 64)}, {"abc": review, "def": review}):
            with self.assertRaises(ValueError):
                replay(data=dict(batch, reviews=bad))

    def test_external_assessment_bound_material_and_denominators(self):
        records = [dict(deepcopy(r), **self.plan["assessment"]) for r in self.offline["records"]]
        data = {"planSha256": PLAN_SHA, "records": records}
        original = Path.read_bytes
        path = Path("external.json")

        def replay(pin=None):
            raw = json.dumps(data, ensure_ascii=False).encode()
            with patch.object(Path, "is_file", return_value=True), patch.object(
                    Path, "read_bytes", lambda p: raw if p == path else original(p)), patch(
                    "memory_capture.read_json", return_value=json.loads(raw)):
                return offline(DATA, assessment=path, assessment_sha=pin or hashlib.sha256(raw).hexdigest())

        records[0]["attempts"] = []
        records[7]["attempts"][0]["answer"]["latestState"] = None
        external = replay()
        group = external["summary"]["dev.joined"]
        self.assertEqual(group["plannedPass"], [8, 10])
        self.assertEqual(group["metrics"]["latest"]["counts"], [8, 9])
        self.assertNotIn("records", external)
        self.assertIsNone(external["cases"]["M01.60.noise"]["paired"])
        pair = external["cases"]["M01.100.noise"]["paired"]
        self.assertEqual(pair["status"], ["failed", "passed"])
        self.assertEqual(pair["changedAnswers"], ["latestState"])
        self.assertEqual(pair["comparableFields"], 10)
        self.assertEqual(external["summary"]["dev.noise"]["observedComparison"]["changedFields"], [1, 90])
        with self.assertRaisesRegex(ValueError, "哈希"):
            replay("0" * 64)
        records[0]["arm"] = "annotated"
        with self.assertRaisesRegex(ValueError, "错配"):
            replay()
        records.pop()
        with self.assertRaisesRegex(ValueError, "试次"):
            replay()


@unittest.skipUnless(os.environ.get("MOQI_MEMORY_ARCHIVE") == "1", "未启用 #225 私有归档")
class ArchiveTest(unittest.TestCase):
    def test_same_session_evidence_only(self):
        result = history(ROOT, QA)
        self.assertEqual(result["scope"], "same_conversation")
        self.assertEqual(len(result["byTrial"]), 14)
        self.assertEqual(result["requests"], {"complete": 14, "missing": 2})
        self.assertEqual(result["priorPairs"], [2, 2])
        for key in ("N18.1", "N18.1.r2"):
            self.assertIsNone(result["byTrial"][key][0]["matchedTurns"])
            self.assertEqual(result["byTrial"][key][1]["matchedTurns"], 4)

    def test_original_record_and_trace_tamper(self):
        original = Path.read_bytes
        for name in ("N18.1.json", "N18.1.r2.trace.json", "mapping.json", "index.json", "manifest.json"):
            with patch.object(Path, "read_bytes", lambda p: original(p) + (b" " if p.name == name else b"")):
                with self.assertRaisesRegex(ValueError, "哈希"):
                    history(ROOT, QA)

    def test_role_task_and_partial_requests(self):
        base = QA / "issue-225/finalb"
        record = read_json(base / "run/N18.1.json")
        turns = record["turns"]
        item = read_json(base / "trace/N18.1.trace.json")["evidence"][-1]
        binding = read_json(base / "mapping.json")["probes"]["N18.1"]

        def check(obj):
            return inspect_turn(turns[1], obj, binding, turns[0])

        with self.assertRaisesRegex(ValueError, "关联"):
            check(dict(item, taskId=-1))
        changed = deepcopy(item)
        source = next(x for x in changed["items"] if x["sourceType"] == "CONVERSATION_TURN")
        source["messageRole"] = "ASSISTANT"
        with self.assertRaisesRegex(ValueError, "角色"):
            check(changed)
        item["compiledRequest"]["truncated"] = True
        self.assertIsNone(check(item)["previousPair"])
        item["compiledRequest"]["truncated"] = False
        for message in item["compiledRequest"]["messages"]:
            if message["role"] == "ASSISTANT":
                message["role"] = "SYSTEM"
        self.assertFalse(check(item)["previousPair"])

    def test_explicit_import_is_not_automatic(self):
        plan, _, _ = fixtures(DATA)
        report = replay_summary(QA, plan)
        self.assertEqual(report["automaticTransfer"], "unobserved")
        self.assertEqual((report["mapped"], report["assistantTextChanged"]), (38, 19))
        self.assertEqual(report["originalSession"]["summaries"], 1)
        self.assertEqual(report["explicitImport"], {"messages": 63, "calls": 29, "summaries": 2,
                                                   "afterSummary": 26, "failures": 2, "repairs": 1})

    def test_import_and_summary_file_integrity(self):
        plan, _, _ = fixtures(DATA)
        original = Path.read_bytes
        for name in plan["summaryFiles"]:
            path = QA / "issue-198/continuous-v4" / name
            with patch.object(Path, "read_bytes", lambda p: original(p) + (b" " if p == path else b"")):
                with self.assertRaisesRegex(ValueError, "哈希"):
                    replay_summary(QA, plan)

    def test_summary_lineage_and_author_only(self):
        plan, _, _ = fixtures(DATA)
        files = {name: read_json(QA / "issue-198/continuous-v4" / name) for name in plan["summaryFiles"]}
        calls = files["summary-provider/calls.json"]
        first, second = [x for x in calls if x["stage"] == "summary"]
        payload = json.loads(first["messages"][1]["content"])
        assistant = next(x for x in payload["messages"] if x["role"] == "assistant")
        output = json.loads(first["raw"])
        decision = next(x for x in output["entries"] if x["kind"] == "author_decision")
        decision["sourceMessageIds"] = [assistant["sourceMessageId"]]
        saved = first["raw"]
        first["raw"] = json.dumps(output)
        with self.assertRaisesRegex(ValueError, "作者依据"):
            audit_session(files, "summary-", "summary-provider")
        first["raw"] = saved
        second["messages"][1]["content"] = first["messages"][1]["content"]
        with self.assertRaisesRegex(ValueError, "继承"):
            audit_session(files, "summary-", "summary-provider")
