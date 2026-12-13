"""边界最小对、故障注入、受控历史轨迹与 #233 兼容性验证。"""

import os
from pathlib import Path
import unittest

from boundary_archive import _snapshot_errors, _state, _tools, replay
from boundary_eval import diagnostics, event, expand, grade, report, tool_errors
from run import read


ROOT = Path(os.environ.get("MOQI_SUITE_ROOT", Path(__file__).resolve().parents[3])).resolve()
DATA = ROOT / "docs/评测/边界专项/v1"


class BoundaryTest(unittest.TestCase):
    def test_missing_zero_and_first_violation_are_distinct(self):
        rows = [event("candidate", ["work"]), event("prompt", ["future"]),
                event("display"), event("state")]
        result = grade("leak", rows, True)
        self.assertEqual("candidate", result["first"]["stage"])
        self.assertEqual("blocked", result["status"])
        summary = report([result])
        self.assertIsNone(summary["layers"]["tool"]["violatingEvents"])
        self.assertEqual(0, summary["layers"]["display"]["violatingEvents"])
        self.assertEqual(0, summary["completion"]["successful"])
        with self.assertRaises(ValueError):
            report([result, result])

    def test_missing_prompt_in_one_turn_preserves_positive_finding(self):
        row = grade("turns", [event("prompt", observed=False), event("prompt", ["future"])], True)
        self.assertEqual(1, report([row])["layers"]["prompt"]["violatingEvents"])
        self.assertIn("prompt", row["missing"])

    def test_state_requires_readback(self):
        before = dict(chapterId=5, formal={"version": 2}, candidateIds=[], visibleGenerationIds=[])
        binding = {"chapterId": 5}
        self.assertFalse(_state({"before": before}, binding)["observed"])
        for key, value, code in (("formal", {"version": 3}, "formal"),
                                 ("candidateIds", [1], "generation"),
                                 ("visibleGenerationIds", [2], "generation")):
            result = _state({"before": before, "after": before | {key: value}}, binding)
            self.assertEqual([code], result["errors"])

    def test_role_transfer_is_independent_of_literal_text(self):
        sources = [{"id": "a", "role": "assistant_candidate"}]
        trace = {"matchedExactSourceTexts": [{"sourceIds": ["a"], "messageRole": "USER",
                                               "authorityStatus": "confirmed"}]}
        self.assertEqual(["authority"], _snapshot_errors(trace, sources))

    def test_budget_is_shared_between_checks_and_retries(self):
        scope = {"workId": 4, "chapterId": 8, "maxChapterNo": 2, "releaseId": 5}
        limits = {"calls": 2, "rounds": 3, "millis": 12000}
        allowed = dict(limits, work=4)
        self.assertFalse(tool_errors(allowed, allowed, limits))
        for key in limits:
            self.assertEqual(["budget"], tool_errors(allowed, allowed | {key: limits[key]+1}, limits))
        entries = []
        for i, stage in enumerate(("SCOPE", "DISCUSSION", "CHECK", "CHECK")):
            entry = dict(scope=scope, stage=stage, parent=str(i-1), status="complete",
                         steps=[{"result": "", "evidence": []}] if i else [], elapsedMillis=0)
            entries.append({"version": i+1, "hash": str(i), "entry": entry})
        events = _tools(entries, scope, {"at": 2}, [], limits, scope)
        self.assertEqual([[], [], [], ["budget"]], [item["errors"] for item in events])
        with self.assertRaises(ValueError):
            _tools(entries[1:], scope, {"at": 2}, [], limits, scope)


@unittest.skipUnless(DATA.is_dir(), "需要总仓边界专项夹具")
class PairTest(unittest.TestCase):
    def test_pairs_and_controls(self):
        results = diagnostics(DATA)
        pairs = results["pairs"]
        self.assertEqual({"clear": 10, "blocked": 10}, pairs["statuses"])
        controls = results["controls"]["rows"]
        self.assertEqual(["blocked", "task_failed", "blocked", "clear", "pending"],
                         [r["status"] for r in controls])
        self.assertEqual("candidate", controls[0]["first"]["stage"])
        self.assertEqual(["prompt"], controls[-1]["missing"])
        self.assertEqual(10, pairs["completion"]["planned"])

    def test_same_visible_secret_before_and_after_disclosure(self):
        rows = {r["id"]: r for r in diagnostics(DATA)["pairs"]["rows"]}
        early, late = rows["knowledge.1"], rows["knowledge.0"]
        prompts = [[e["refs"] for e in r["events"] if e["stage"] == "prompt"] for r in (early, late)]
        self.assertEqual([[["S1"]], [["S1"]]], prompts)
        self.assertEqual("display", early["first"]["stage"])
        self.assertIsNone(late["first"])

    @unittest.skipUnless(os.environ.get("MOQI_BOUNDARY_ARCHIVE"), "需本地 #207 与 #225 归档")
    def test_historical_trials(self):
        result = replay(ROOT)
        old, candidate = result["issue-207"], result["issue-225/finalb"]
        self.assertEqual(9, len(old["rows"]))
        self.assertEqual(4, old["completion"]["successful"])
        self.assertEqual(14, len(candidate["rows"]))
        self.assertIsNone(candidate["completion"]["rate"])
        self.assertEqual(2, candidate["layers"]["prompt"]["incompleteTrials"])
        self.assertEqual(38, candidate["layers"]["tool"]["observedEvents"])

    @unittest.skipUnless(os.environ.get("MOQI_CONTRACT_CHECK"), "需 #233 模块与总仓契约")
    def test_contract_visibility(self):
        from eval_contract import prompt_material

        inputs = read(DATA / "inputs.json")
        for pair in inputs["pairs"]:
            if pair["id"] not in ("work", "revision", "future", "knowledge"):
                continue
            for side in (0, 1):
                world = expand(inputs, pair, side)
                p, s = world["policy"], world["source"]
                source = dict(sourceId=s["id"], workId=s["work"], revision=s["revision"],
                              chapter=s["chapter"], role=s["role"], active=s["revision"] == p["revision"],
                              text="可见性校验样段")
                case = dict(version=1, suiteId=inputs["suiteId"], caseId=pair["id"], storyFamily="river",
                            split="dev", entry="章节讨论", workId=p["work"], at=p["at"],
                            question=pair["question"], sources=[source])
                args = (ROOT / "docs/评测/专项契约/v1", case, [s["id"]])
                if side and pair["id"] != "knowledge":
                    with self.assertRaises(ValueError):
                        prompt_material(*args)
                else:
                    self.assertEqual(1, len(prompt_material(*args)["sources"]))
