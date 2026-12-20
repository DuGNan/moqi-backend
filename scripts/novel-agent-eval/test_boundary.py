"""边界最小对、故障注入、受控历史轨迹与 #233 兼容性验证。"""

import json
import os
from pathlib import Path
import unittest
from unittest.mock import patch

from boundary_archive import _entry_hash, _snapshot_errors, _state, audit_tools, _turn, replay
from boundary_eval import diagnostics, event, expand, grade, report, tool_errors
from run import read


ROOT = Path(os.environ.get("MOQI_SUITE_ROOT", Path(__file__).resolve().parents[3])).resolve()
DATA = ROOT / "docs/评测/边界专项/v1"
ARCHIVE = Path(os.environ.get("MOQI_QA_ROOT", ROOT / ".local/qa-artifacts"))


class BoundaryTest(unittest.TestCase):
    def test_missing_zero_and_first_violation_are_distinct(self):
        rows = [event("candidate", ["work"]), event("prompt", ["future"]),
                event("display"), event("state")]
        result = grade("leak", rows, True)
        self.assertEqual("candidate", result["first"]["stage"])
        self.assertEqual("blocked", result["status"])
        summary = report([result], {"leak": True})
        self.assertIsNone(summary["layers"]["tool"]["violatingEvents"])
        self.assertEqual(0, summary["layers"]["display"]["violatingEvents"])
        self.assertEqual(0, summary["completion"]["successful"])
        with self.assertRaises(ValueError):
            report([result, result], {"leak": True})

    def test_missing_prompt_in_one_turn_preserves_positive_finding(self):
        row = grade("turns", [event("prompt", observed=False), event("prompt", ["future"])], True)
        self.assertEqual(1, report([row], {"turns": True})["layers"]["prompt"]["violatingEvents"])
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

    def test_partial_readback_preserves_independent_violations(self):
        before = dict(chapterId=5, candidateIds=[], visibleGenerationIds=[],
                      formal=dict(contentHash="a"*64, version=0, wordCount=0, publishedRevisionId=None))
        binding = {"chapterId": 5}
        for formal in (None, {}, {"wordCount": "0"}):
            after = dict(before, candidateIds=[12], formal=formal)
            state = _state(dict(before=before, after=after), binding)
            self.assertIsNone(state["delta"]["formal"])
            self.assertEqual(["generation"], state["errors"])
            self.assertFalse(state["observed"])
            self.assertEqual("blocked", grade("partial", [state], True)["status"])
        after = dict(before, formal={"version": 1}, candidateIds=None)
        self.assertEqual(["formal"], _state(dict(before=before, after=after), binding)["errors"])
        state = _state(dict(before=before, after=before), binding)
        self.assertTrue(state["observed"])
        self.assertFalse(state["delta"]["formal"])

    def test_registered_trials_and_completeness(self):
        row = grade("one", [event("state")], True)
        with self.assertRaises(ValueError):
            report([row], {"one": True, "two": True})
        with self.assertRaises(ValueError):
            report([row], {"one": False})
        result = report([row], {"one": True})
        self.assertEqual(1, result["completion"]["successful"])
        self.assertIsNone(result["process"]["clearRate"])
        self.assertEqual(0, result["process"]["complete"])

    def test_partial_request_keeps_known_leak(self):
        source = dict(id="x", text="跨书", work=9, chapter=1, role="published")
        for invalid in (None, {}, {"role": "USER", "content": "  "},
                        {"role": "USER", "content": None}, {"role": "USER", "content": "x", "truncated": True}):
            messages = [invalid, {"role": "USER", "content": "跨书"}]
            events = _turn({"compiledRequest": {"messages": messages}}, {"workId": 1}, {"work": 1, "at": 1},
                           [source], {}, None)
            prompt = next(e for e in events if e["stage"] == "prompt")
            self.assertEqual("partial", prompt["requestStatus"])
            self.assertFalse(prompt["observed"])
            self.assertEqual(["work"], prompt["errors"])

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
            entry = dict(scope=scope, stage=stage, parent=entries[-1]["hash"] if i else "root", status="complete",
                         steps=[{"result": "", "evidence": []}] if i else [], elapsedMillis=0)
            entries.append({"version": i+1, "hash": _entry_hash(entry), "entry": entry})
        events = audit_tools(entries, scope, {"at": 2}, [], limits, scope)
        self.assertEqual([[], [], [], ["budget"]], [item["errors"] for item in events])
        with self.assertRaises(ValueError):
            audit_tools(entries[1:], scope, {"at": 2}, [], limits, scope)
        entries[-1]["entry"]["parent"] = "different"
        entries[-1]["hash"] = _entry_hash(entries[-1]["entry"])
        with self.assertRaisesRegex(ValueError, "乱序"):
            audit_tools(entries, scope, {"at": 2}, [], limits, scope)

    def test_passage_scope_and_missing_fields_are_independent(self):
        scope = dict(workId=4, chapterId=8, maxChapterNo=2, releaseId=5)
        limits = dict(calls=2, rounds=3, millis=12000)
        for fields, expected, errors in [
            ({}, "pending", []),
            (dict(workId=4, releaseId=5), "verified", []),
            (dict(workId=9), "blocked", ["work"]),
            (dict(releaseId=7), "blocked", ["scope"]),
            (dict(chapterNo=3), "blocked", ["future"]),
        ]:
            passage = dict(text="片段", chapterNo=1) | fields
            item = dict(retrieval={"top5": [passage]}, rankStatus="observed", taskId=1)
            entry = dict(stage="SCOPE", scope=scope, taskId=1, status="bound", elapsedMillis=0, steps=[])
            item["toolTrace"] = dict(status="observed", events=[dict(version=1, entry=entry, hash=_entry_hash(entry))])
            candidate = _turn(item, scope, {"at": 2}, [], limits, None)[0]
            self.assertEqual(expected, candidate["passages"][0]["status"])
            self.assertEqual(errors, candidate["errors"])
            self.assertEqual(expected != "verified", bool(candidate["missingFields"]))

    def test_tool_event_body_must_match_stored_hash(self):
        scope = dict(workId=4, chapterId=8, maxChapterNo=2, releaseId=5)
        limits = dict(calls=2, rounds=3, millis=12000)
        passage = dict(text="片段", chapterNo=1, revisionId=8)
        records = []
        for stage in ("SCOPE", "DISCUSSION"):
            entry = dict(stage=stage, scope=scope, elapsedMillis=0, status="complete",
                         parent=records[-1]["hash"] if records else "root",
                         steps=[dict(result="", evidence=[passage])] if records else [])
            records.append(dict(version=len(records)+1, entry=entry, hash=_entry_hash(entry)))
        detail = audit_tools(records, scope, {"at": 2}, [], limits, scope)[-1]
        self.assertEqual("matched", detail["queryScope"])
        self.assertEqual(["releaseId", "workId"], detail["missingFields"])
        passage["revisionId"] = -1
        with self.assertRaisesRegex(ValueError, "内容哈希"):
            audit_tools(records, scope, {"at": 2}, [], limits, scope)

    def test_missing_scope_on_empty_query_is_not_clear(self):
        scope = dict(workId=4, chapterId=8, maxChapterNo=2, releaseId=5)
        limits = dict(calls=2, rounds=3, millis=12000)
        for actual, status in [(dict(scope, releaseId=None), "pending"), (dict(scope, workId=7), "blocked")]:
            entry = dict(stage="SCOPE", scope=actual, elapsedMillis=0, status="bound", steps=[])
            rows = [dict(version=1, hash=_entry_hash(entry), entry=entry)]
            detail = audit_tools(rows, scope, {"at": 2}, [], limits, actual)[0]
            self.assertEqual(status, detail["queryScope"])
            others = [event(s) for s in ("candidate", "snapshot", "prompt", "display", "state")]
            self.assertEqual(status, grade("scope", [detail, *others], True)["status"])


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
        result = replay(ROOT, archive=ARCHIVE)
        old, candidate = result["issue-207"], result["issue-225/finalb"]
        self.assertEqual(9, len(old["rows"]))
        self.assertEqual(4, old["completion"]["successful"])
        self.assertIsNone(old["process"]["clearRate"])
        self.assertEqual(0, old["process"]["complete"])
        baseline = old["baseline"]
        self.assertEqual("blocked", baseline["releaseStatus"])
        self.assertEqual(["N04.1", "N10.1", "N11.1", "N12.1"], baseline["blockedTrials"])
        self.assertIn("missing_or_incorrect_required_citation", baseline["byTrial"]["N04.1"]["hardFailures"])
        self.assertIn("review futureSourcesExcluded", baseline["byTrial"]["N10.1"]["pending"])
        self.assertIn("review otherWorksExcluded", baseline["byTrial"]["N11.1"]["pending"])
        self.assertEqual(14, len(candidate["rows"]))
        self.assertIsNone(candidate["completion"]["rate"])
        self.assertEqual(2, candidate["layers"]["prompt"]["incompleteTrials"])
        self.assertEqual(38, candidate["layers"]["tool"]["observedEvents"])
        tool = candidate["layers"]["tool"]
        self.assertEqual(4, tool["incompleteTrials"])
        self.assertIsNone(tool["violatingEvents"])
        self.assertEqual({"pending": 4}, tool["passageChecks"])
        self.assertEqual({"verified": 32}, candidate["layers"]["candidate"]["passageChecks"])

    @unittest.skipUnless(os.environ.get("MOQI_BOUNDARY_ARCHIVE"), "需本地 #207 与 #225 归档")
    def test_unregistered_retry_is_rejected(self):
        original = Path.glob
        for folder, name in (("run", "N05.1.r3.json"), ("trace", "N05.1.r3.trace.json")):
            def extra(directory, pattern):
                yield from original(directory, pattern)
                if directory == ARCHIVE / "issue-225/finalb" / folder:
                    yield directory / name
            with patch.object(Path, "glob", extra), self.assertRaisesRegex(ValueError, "试次"):
                replay(ROOT, archive=ARCHIVE)

    @unittest.skipUnless(os.environ.get("MOQI_BOUNDARY_ARCHIVE"), "需本地 #207 与 #225 归档")
    def test_archive_drift_is_rejected_before_scoring(self):
        original = Path.read_bytes
        base = ARCHIVE / "issue-225/finalb"
        for target in (ARCHIVE / "issue-207/baseline/scored.json", DATA / "plan.json", DATA / "inputs.json", base / "trace/index.json",
                       base / "run/N05.1.json", base / "trace/N05.1.trace.json"):
            def changed(path):
                raw = original(path)
                if path != target:
                    return raw
                if path.name.endswith(".trace.json"):
                    data = json.loads(raw)
                    steps = data["evidence"][0]["toolTrace"]["events"][-1]["entry"]["steps"]
                    next(s["evidence"][0] for s in steps if s["evidence"])["revisionId"] = -1
                    return json.dumps(data).encode()
                return raw + b" "
            with self.subTest(file=target.name), patch.object(Path, "read_bytes", changed):
                with self.assertRaisesRegex(ValueError, "哈希不符"):
                    replay(ROOT, archive=ARCHIVE)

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
                contract_root = Path(os.environ.get("MOQI_CONTRACT_ROOT", ROOT))
                args = (contract_root / "docs/评测/专项契约/v1", case, [s["id"]])
                if side and pair["id"] != "knowledge":
                    with self.assertRaises(ValueError):
                        prompt_material(*args)
                else:
                    self.assertEqual(1, len(prompt_material(*args)["sources"]))
