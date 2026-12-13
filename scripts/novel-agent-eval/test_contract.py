"""专项契约反例与 #207 本地归档回归，无数据库和模型调用。"""

from copy import deepcopy
import os
from pathlib import Path
import unittest
from unittest.mock import patch

from archive_v1 import _check_records, compare_reports, replay
from eval_contract import prompt_material, read_json, validate, validate_batch


ROOT = Path(os.environ.get("MOQI_SUITE_ROOT", Path(__file__).resolve().parents[3])).resolve()
DATA = ROOT / "docs/评测/专项契约/v1"
ARCHIVE = ROOT / ".local/qa-artifacts/issue-207"
QA = ROOT / ".local/qa-artifacts/issue-233"


@unittest.skipUnless(DATA.is_dir(), "需要总仓专项契约 v1，设置 MOQI_SUITE_ROOT")
class ContractTest(unittest.TestCase):
    def setUp(self):
        self.case, self.gold, self.events, self.result = [
            read_json(DATA / f"{name}.example.json") for name in ("input", "gold", "events", "result")]
        self.expected = dict(suiteId="ferry-v1", caseId="F01", runId="demo-01",
                             arm="A", condition="normal", trials=1)
        self.prompt = self.events["items"][0]
        self.row = self.result["items"][0]

    def check(self):
        return validate(DATA, self.case, self.gold, self.events, self.result, expected=self.expected)[0]

    def test_examples_and_equivalent_sources(self):
        self.assertEqual([1, 1], self.check()["coverage"])
        self.prompt["refs"][0].update(sourceId="S3", revision=1)
        self.row["evidence"][0]["sources"][0] = "S3"
        self.assertEqual("passed", self.check()["status"])

    def test_incomplete_group_and_unknown(self):
        self.row["evidence"][0]["sources"] = ["S1"]
        with self.assertRaises(ValueError):
            self.check()
        self.row["status"] = "failed"
        self.assertEqual([0, 1], self.check()["coverage"])
        self.row.update(status="passed", evidence=[])
        self.gold["facts"] = []
        self.assertIsNone(self.check()["coverage"])
        self.row["answeredUnknown"] = []
        with self.assertRaises(ValueError):
            self.check()

    def test_duplicate_ids_and_invalid_types(self):
        self.case["sources"].append(dict(self.case["sources"][0], text="另一段"))
        with self.assertRaisesRegex(ValueError, "重复 sourceId"):
            self.check()
        self.case["sources"].pop()
        self.prompt["trial"] = True
        with self.assertRaisesRegex(ValueError, "类型"):
            self.check()

    def test_gold_cannot_enter_model_payload(self):
        self.assertEqual({"question", "sources"}, set(prompt_material(DATA, self.case, ["S1"])))
        self.case["sources"][0]["gold"] = self.gold
        with self.assertRaisesRegex(ValueError, "字段"):
            prompt_material(DATA, self.case, ["S1"])
        self.prompt["answer"] = "评分答案"
        self.case["sources"][0].pop("gold")
        with self.assertRaises(ValueError):
            self.check()

    def test_stale_future_wrong_work_role_or_version(self):
        for change in ({"active": False}, {"chapter": 6}, {"workId": "other"},
                       {"role": "assistant"}, {"revision": 9}):
            source = self.case["sources"][0]
            with self.subTest(change=change), patch.dict(source, change):
                with self.assertRaises(ValueError):
                    self.check()
        for ref in ("S4", "S5", "absent"):
            with self.assertRaises(ValueError):
                prompt_material(DATA, self.case, [ref])

    def test_mixed_arm_and_missing_trial(self):
        for change in ({"runId": "another"}, {"condition": "different"}, {"arm": "B"}):
            with patch.dict(self.result, change), self.assertRaises(ValueError):
                self.check()
        for data in (self.expected, self.events, self.result):
            data["trials"] = 2
        with self.assertRaisesRegex(ValueError, "试次缺失"):
            self.check()

    def test_batch_checks_before_merging_by_case(self):
        groups = [[item] for item in (self.case, self.gold, self.events, self.result)]
        self.assertEqual([self.check()], validate_batch(DATA, *groups, plans=[self.expected])["F01"])
        more = dict(self.expected, caseId="F02")
        with self.assertRaisesRegex(ValueError, "批次题号"):
            validate_batch(DATA, *groups, plans=[self.expected, more])
        with self.assertRaisesRegex(ValueError, "其他运行"):
            validate_batch(DATA, *groups, plans=[self.expected, dict(more, arm="B")])
        groups[0].append(dict(self.case, entry="改写"))
        with self.assertRaisesRegex(ValueError, "重复 caseId"):
            validate_batch(DATA, *groups, plans=[self.expected])

    def test_cross_trial_proof_and_retry(self):
        for data in (self.expected, self.events, self.result):
            data["trials"] = 2
        self.events["items"].append(dict(self.events["items"][-1], eventId="E3", trial=2))
        self.result["items"].append(dict(self.row, trial=2))
        with self.assertRaisesRegex(ValueError, "本试次"):
            self.check()
        self.result["items"][-1].update(status="unobserved", evidence=[], answeredUnknown=[])
        self.events["items"][1]["attempt"] = 2
        with self.assertRaisesRegex(ValueError, "其他尝试"):
            self.check()

    def test_missing_final_or_violation(self):
        self.row["violations"] = ["inventWorker"]
        with self.assertRaises(ValueError):
            self.check()
        self.row["violations"] = []
        self.events["items"].pop()
        with self.assertRaises(ValueError):
            self.check()


class ComparisonTest(unittest.TestCase):
    def test_missing_is_not_zero_and_status_is_not_interchangeable(self):
        reference = dict(releaseStatus="blocked", statusCounts={"collected": 1},
                         missingFullSuiteAttempts=["F02"], pending=[], hardFailures=[],
                         metrics={"recall": {"numerator": 0, "denominator": 0, "micro": None}},
                         details=[dict(probe="F01", collectionStatus="collected", metrics={})],
                         observedAttempts=1)
        for section in ("metrics", "status", "missing", "probe"):
            candidate = deepcopy(reference)
            if section == "metrics":
                candidate["metrics"]["recall"]["denominator"] = 1
            elif section == "status":
                candidate["details"][0]["collectionStatus"] = "failed"
            elif section == "missing":
                candidate["missingFullSuiteAttempts"] = []
            else:
                candidate["details"][0]["metrics"]["recall"] = [0, 0]
            with self.subTest(section=section), self.assertRaises(ValueError):
                compare_reports(reference, candidate, {"F01"})


@unittest.skipUnless(os.environ.get("MOQI_REPLAY_OUTPUT"), "显式指定 #207 离线复算输出目录")
class ArchiveTest(unittest.TestCase):
    def test_replay_and_dependencies(self):
        output = Path(os.environ["MOQI_REPLAY_OUTPUT"])
        checker = QA / "checker.py"
        with self.assertRaisesRegex(ValueError, "缺少归档文件 checker.py"):
            replay(ROOT, ARCHIVE, output / "missing/checker.py", output)
        with self.assertRaisesRegex(ValueError, "哈希不符"):
            replay(ROOT, ARCHIVE, Path(__file__), output)
        with self.assertRaisesRegex(ValueError, "记录集"):
            _check_records(ARCHIVE / "baseline/complete", "0" * 64)
        with patch("archive_v1._environment", return_value={}), self.assertRaisesRegex(ValueError, "不可比"):
            replay(ROOT, ARCHIVE, checker, output)
        result = replay(ROOT, ARCHIVE, checker, output)
        self.assertEqual(25, len(result["all"]["probes"]))
        self.assertEqual(10, len(result["small"]["probes"]))
        self.assertEqual("blocked", result["all"]["releaseStatus"])
        self.assertEqual(1, result["all"]["statusCounts"]["evaluator_failed"])
        self.assertIsNone(result["all"]["metrics"]["recallAt5"]["micro"])
        self.assertEqual(29, result["all"]["metrics"]["modelInputCoverage"]["denominator"])
        with self.assertRaises(FileExistsError):
            replay(ROOT, ARCHIVE, checker, output)
