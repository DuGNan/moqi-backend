"""冻结计划、纠错归因、成对分母和独立产品解析反例。"""

from copy import deepcopy
import hashlib
import json
import os
from pathlib import Path
import unittest
from unittest.mock import patch

from narrative_checks import evaluate, render
from narrative_pairs import check_pairs, grade, summarize
from narrative_probe import experiment, jobs, verify_results
from narrative_run import PLAN_SHA, collect, fixtures, pair_inputs, run, score

ROOT = Path(os.environ.get("MOQI_SUITE_ROOT", Path(__file__).resolve().parents[3]))
DATA = ROOT / "docs/评测/事实与承诺专项/v1"


class NarrativeTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.plan, cls.data = fixtures(DATA)
        cls.frozen = collect(DATA, cls.plan, cls.data)
        cls.inputs = list(pair_inputs(DATA, cls.plan, cls.data))

    def setUp(self):
        self.records = deepcopy(self.frozen)
        self.pairs = self.records["pairs"]
        self.checks = self.records["checks"]

    def test_frozen_and_grouped(self):
        report = run(DATA)
        pairs = report["offline"]["factPairs"]
        self.assertEqual(pairs["all"]["singles"], [24, 24])
        self.assertEqual(pairs["all"]["pairs"], [12, 12])
        for split in ("dev", "holdout"):
            self.assertEqual(len(pairs[split]["categories"]), 6)
            for summary in pairs[split]["categories"].values():
                self.assertEqual(summary["pairs"], [1, 1])
        self.assertEqual(report["currentModel"], "unobserved")
        self.assertIsNone(report["historical"])
        self.assertIsNone(report["productParser"])
        self.assertEqual(report["release"], "not_applicable")

    def test_plan_and_all_inputs_and_rules_are_pinned(self):
        original = Path.read_bytes
        names = ["plan.json", *(k + ".json" for k in self.plan["files"]), *self.plan["rules"]]
        for name in names:
            with self.subTest(name=name), patch.object(
                    Path, "read_bytes", lambda p: original(p) + (b" " if p.name == name else b"")):
                with self.assertRaisesRegex(ValueError, "哈希|规则"):
                    run(DATA)

    def test_replay_recomputes_and_rejects_record_replacement(self):
        old = run(DATA)
        old["offline"]["factPairs"] = {}
        with patch("narrative_run.read_json", return_value=old):
            self.assertEqual(run(DATA, replay=Path("旧报告"))["offline"]["factPairs"]["all"]["pairs"], [12, 12])
            for key in self.records:
                with self.subTest(key=key), self.assertRaisesRegex(ValueError, "冻结观察"):
                    old["offline"]["records"] = deepcopy(self.records)
                    old["offline"]["records"][key].reverse()
                    run(DATA, replay=Path("旧报告"))

    def test_independent_observations_detached_from_answer_key(self):
        from narrative_run import independent
        sample = deepcopy(self.data["challenge"])
        report = independent(DATA, self.plan["independent"], sample)
        self.assertEqual(report["expectedMismatches"], [])
        states = report["factPairs"]["all"]["states"]
        self.assertGreater(states["failed"], 0)
        self.assertGreater(states["passed"], 0)
        changed = next(x for x in sample["answers"] if x["expected"] == "passed")
        changed["quote"] = "凭空杜撰"
        second = independent(DATA, self.plan["independent"], sample)
        self.assertEqual(second["expectedMismatches"], [changed["caseId"]])
        self.assertNotEqual(report["factPairs"]["all"], second["factPairs"]["all"])
        sample["answers"].pop()
        with self.assertRaisesRegex(ValueError, "分母"):
            independent(DATA, self.plan["independent"], sample)

    def test_independent_assessment_remains_distinct_from_synthetic_perfection(self):
        from narrative_run import independent
        report = independent(DATA, self.plan["independent"], self.data["challenge"])
        self.assertEqual(report["factPairs"]["all"]["states"], {"passed": 7, "failed": 5})
        group = report["checking"]["natural"]["holdout"]
        self.assertEqual(group["raw"]["missedRequired"], [0, 3])
        self.assertEqual(group["displayed"]["missedRequired"], [2, 3])
        rows = {row["id"]: row for row in report["checking"]["rows"]}
        self.assertEqual(rows["K3.receipt"]["changes"]["unsupportedFix"], 1)
        self.assertEqual(rows["K3.wall"]["changes"]["corrected"], 2)
        self.assertEqual(rows["K3.refund"]["changes"]["lostReading"], 1)
        self.assertEqual(rows["K3.refund"]["changes"]["addedError"], 1)

    def test_external_isolated_and_hashed(self):
        self.pairs[0]["attempts"] = []
        batch = json.dumps(dict(planSha256=PLAN_SHA, records=self.records))
        sha = hashlib.sha256(batch.encode()).hexdigest()
        target = Path("诊断输入")
        read_bytes, read_text = Path.read_bytes, Path.read_text
        with patch.object(Path, "read_bytes", lambda p: batch.encode() if p == target else read_bytes(p)), \
                patch.object(Path, "is_file", return_value=True), \
                patch.object(Path, "read_text", lambda p, **kw: batch if p == target else read_text(p, **kw)):
            with self.assertRaisesRegex(ValueError, "哈希"):
                run(DATA, batch=target, batch_sha="0"*64)
            report = run(DATA, batch=target, batch_sha=sha)
            self.assertEqual(report["offline"]["factPairs"]["all"]["pairs"], [12, 12])
            self.assertEqual(report["externalDiagnostics"]["factPairs"]["all"]["pairs"], [11, 11])

    def test_planned_rows_cannot_be_dropped_or_duplicated(self):
        for name in self.records:
            for m in ("drop", "repeat"):
                changed = deepcopy(self.records)
                rows = changed[name]
                if m == "drop":
                    rows.pop()
                else:
                    rows[1] = rows[0]
                with self.subTest(name=name, mode=m), self.assertRaises(ValueError):
                    score(DATA, self.plan, self.data, changed)

    def test_one_variable_and_utf16(self):
        for field, bad in (("span", [10, 25]), ("frame", "{}{}"), ("variants", ["三支", "三支"]),
                           ("labels", ["S", "S"]), ("family", self.data["pairs"][0]["family"])):
            pairs = deepcopy(self.data["pairs"])
            pairs[5][field] = bad
            with self.subTest(field=field), self.assertRaises(ValueError):
                check_pairs(pairs)

    def test_projection_and_evidence(self):
        attempt, = self.pairs[0]["attempts"]
        self.assertEqual(set(attempt["request"]), {"question", "sources"})
        self.assertEqual(set(attempt["request"]["sources"][0]), {"role", "text"})
        attempt["request"]["sources"][0]["role"] = "assistant_candidate"
        with self.assertRaisesRegex(ValueError, "材料"):
            grade(*self.inputs[0], [attempt])
        directory, pair, index, schedule = self.inputs[0]
        with self.assertRaisesRegex(ValueError, "预登记"):
            grade(directory, dict(pair, revision=1), index, schedule, [])

    def test_wrong_side_and_bad_quote(self):
        first, second = [x["attempts"][0] for x in self.pairs[:2]]
        second["raw"] = first["raw"]
        rows = [grade(*self.inputs[i], [a]) for i, a in enumerate((first, second))]
        self.assertEqual(summarize(rows)["singles"], [1, 2])
        self.assertEqual(summarize(rows)["pairs"], [0, 1])
        first["raw"] = '{"label":"S","quote":"只响了一次"}'
        self.assertEqual(grade(*self.inputs[0], [first])["violations"], ["badQuote"])
        with self.assertRaisesRegex(ValueError, "错配"):
            summarize(rows[::-1])

    def test_missing_failed_malformed_retry_and_no_cherry_picking(self):
        a, = self.pairs[0]["attempts"]
        empty = grade(*self.inputs[0], [])
        self.assertEqual((empty["status"], empty["evidence"]), ("unobserved", []))
        for state in ("call_failed", "timeout", "refused"):
            error = dict(attempt=1, request=a["request"], state=state, error="未获答复")
            stopped = grade(*self.inputs[0], [error])
            self.assertEqual(stopped["status"], state)
            ok = grade(*self.inputs[0], [error, dict(a, attempt=2)])
            self.assertEqual(ok["attempts"], [state, "answered"])
        with self.assertRaisesRegex(ValueError, "覆盖"):
            grade(*self.inputs[0], [a, dict(a, attempt=2)])
        for raw in ("", '{"label":"C","label":"S","quote":"句子"}', '[]'):
            bad = grade(*self.inputs[1], [dict(a, request=self.pairs[1]["attempts"][0]["request"], raw=raw)])
            self.assertEqual(bad["status"], "parse_failed")
            self.assertIsNone(summarize([empty, bad])["singles"])
            self.assertIsNone(summarize([ok, bad])["pairs"])

    def inspect(self):
        return evaluate(self.data["checks"], self.checks)

    def test_matched_denominators_and_visibility(self):
        report = self.inspect()
        for split in ("dev", "holdout"):
            fixed = report["fixed"][split]
            self.assertEqual((fixed["planned"], fixed["paired"]), (6, 4))
            self.assertEqual(fixed["raw"]["counts"], dict(S=12, C=6, U=5))
            self.assertEqual(fixed["pairedRaw"]["counts"], dict(S=8, C=4, U=3))
            self.assertEqual(fixed["pairedDisplayed"]["counts"], dict(S=8, C=2, U=3))
            self.assertEqual((fixed["parseFailures"], fixed["invalidEdits"]), ([1, 6], [1, 6]))
            sent = fixed["sent"]
            self.assertEqual((sent["planned"]["repairable"], sent["planned"]["supported"]), (11, 12))
            self.assertEqual(sent["unjudged"], dict(repairable=4, supported=4))
            self.assertIsNone(sent["corrected"])
            self.assertIsNone(sent["wrongEdit"])
            changes = fixed["pairedChanges"]
            self.assertEqual((changes["corrected"], changes["deleted"], changes["damaged"]), ([3, 7], [2, 8], [1, 8]))
            self.assertEqual(changes["withdrawn"], 2)
            self.assertEqual((changes["addedErrors"], changes["lostReading"]), (2, [1, 4]))
            natural = report["natural"][split]
            self.assertEqual(natural["states"], {"checked": 2, "not_triggered": 1})
            self.assertEqual(natural["attempts"], {"timeout": 1, "checked": 3})
            self.assertEqual(natural["raw"]["triggered"], 2)
            self.assertEqual(natural["pairedChanges"]["addedErrors"], 1)
        full, partial = report["rows"][:2]
        self.assertEqual(full["before"], partial["before"])
        self.assertEqual((full["hiddenBasis"], partial["hiddenBasis"]), ([], ["origin"]))
        self.assertEqual(partial["before"]["atoms"][0]["label"], "S")

    def test_removal_is_not_repair_or_misreading(self):
        record = self.checks[0]
        a, = record["attempts"]
        raw = json.loads(a["raw"])
        raw["修改"][0]["替换"] = ""
        a["raw"] = json.dumps(raw, ensure_ascii=False)
        a["displayed"] = render(record["candidate"], record["sources"], a["raw"])[1]
        delta = self.inspect()["rows"][0]["changes"]
        self.assertEqual((delta.get("corrected", 0), delta["repairable"], delta["removedError"]), (0, 2, 1))
        self.assertEqual((delta["withdrawn"], delta["lostReading"]), (1, 0))

    def test_empty_checking_and_failed_generation(self):
        for record in self.checks:
            record["attempts"] = []
        self.checks[6].update(candidate=None, generation=[])
        call, = self.checks[7]["generation"]
        self.checks[7].update(candidate=None, generation=[dict(attempt=1, instruction=call["instruction"],
                                                             error="refused")])
        r = self.inspect()
        self.assertEqual(r["fixed"]["dev"]["states"], {"unobserved": 6})
        self.assertEqual(r["natural"]["dev"]["states"], {"unobserved": 2, "generation_failed": 1})
        self.assertIsNone(r["natural"]["dev"]["pairedChanges"]["corrected"])
        self.assertIsNone(r["fixed"]["dev"]["pairedChanges"]["addedErrors"])
        self.assertIsNone(r["fixed"]["dev"]["parseFailures"])
        self.assertIsNone(r["fixed"]["dev"]["displayed"]["counts"])

    def test_avoiding_required_facts_cannot_improve_consistency(self):
        r = self.checks[6]
        proposal = self.checks[7]["candidate"]
        r["generation"][0]["raw"] = r["candidate"] = proposal
        r["attempts"] = deepcopy(self.checks[7]["attempts"])
        result = self.inspect()["natural"]["dev"]
        self.assertEqual(result["raw"]["missedRequired"], [1, 2])
        self.assertEqual(result["raw"]["triggered"], 1)
        self.assertEqual(result["states"]["not_triggered"], 2)
        self.assertIsNone(result["sent"]["corrected"])

    def test_uncatalogued_text_requires_review(self):
        r = self.checks[7]
        r["candidate"] = r["generation"][0]["raw"] = r["attempts"][0]["displayed"] = "一段新的解释。"
        self.assertEqual(self.inspect()["rows"][7]["status"], "pending")
        self.assertEqual(self.inspect()["natural"]["dev"]["paired"], 2)

    def test_wrong_source_draft_or_display(self):
        for index, field in ((0, "revision"), (1, "role"), (2, "trial"), (3, "candidate"),
                             (4, "displayed"), (6, "generation"), (7, "raw"), (8, "attempt")):
            self.checks = deepcopy(self.frozen["checks"])
            r = self.checks[index]
            if field in ("revision", "role"):
                r["sources"][0][field] = "错源"
            elif field == "generation":
                r[field][0]["raw"] += "改写"
            elif field in ("trial", "candidate"):
                r[field] = True
            else:
                r["attempts"][0][field] = "错配"
            with self.subTest(field=field), self.assertRaises(ValueError):
                self.inspect()

    def test_invalid_authority_and_invalid_retry(self):
        r = self.checks[0]
        a, = r["attempts"]
        role = dict(r["sources"][0], role="ASSISTANT")
        raw = json.loads(a["raw"])
        raw["修改"][0]["依据"][0]["资料"] = 1
        self.assertEqual(render(r["candidate"], [role, *r["sources"][1:]], json.dumps(raw))[0], "invalid_edit")
        r["attempts"].append(dict(a, attempt=2))
        with self.assertRaisesRegex(ValueError, "重试"):
            self.inspect()

    @unittest.skipUnless(os.environ.get("MOQI_NARRATIVE_OUTPUT"), "需要新的 Java 离线输出目录")
    def test_product_parser(self):
        backend = Path(os.environ.get("MOQI_BACKEND_ROOT", ROOT / "moqi-backend"))
        jar, = (backend / "moqi-start/target").glob("*.jar")
        out = Path(os.environ["MOQI_NARRATIVE_OUTPUT"])
        r = experiment(jar, out, self.checks, self.plan["probe"])
        self.assertEqual((r["planned"], r["appliedOrUnchanged"], r["rejected"]), (18, 14, 4))
        results = json.loads((out / "results.json").read_bytes())
        results[0]["messages"][2]["role"] = "ASSISTANT"
        with self.assertRaisesRegex(ValueError, "角色|消息|请求"):
            verify_results(jobs(self.checks), results, self.checks, self.plan["probe"])
