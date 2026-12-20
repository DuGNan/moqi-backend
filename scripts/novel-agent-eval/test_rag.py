"""#235 可独立运行的故障对照及可选的历史归档、Java 排名回归。"""

from copy import deepcopy
import json
import os
from pathlib import Path
import unittest
from unittest.mock import patch

from rag_archive import _score_scope, _tool_turn, replay
from rag_eval import fixtures, measure, summarize
from rag_pairs import breakdown, experiment, jobs, pair, prompt_material, replay_frozen


ROOT = Path(os.environ.get("MOQI_SUITE_ROOT", Path(__file__).resolve().parents[3])).resolve()
ARCHIVE = Path(os.environ.get("MOQI_QA_ROOT", ROOT / ".local/qa-artifacts"))
DATA = ROOT / "docs/评测/RAG专项/v1"


class RagScoreTest(unittest.TestCase):
    def setUp(self):
        self.sources = {key: dict(work="W", chapter=1, role="published") for key in ("a", "b", "c")}
        self.probe = {"gold": ["fact"], "at": 2}
        self.facts = {"fact": {"alternatives": [["a", "b"], ["c"]]}}
        self.a, self.b, self.c = [dict(sourceIds=[sid], supports={"fact": [sid]}) for sid in "abc"]

    def evaluate(self, ranked, visible, **kwargs):
        entries = None if ranked is None else [dict(x, rank=i) for i, x in enumerate(ranked, 1)]
        return measure("X.1", {"work": "W"}, self.probe, self.facts, self.sources,
                       entries, visible, **kwargs)

    def test_partial_chain_versus_first_relevant_passage(self):
        metrics = self.evaluate([self.a], [self.a])["metrics"]
        self.assertEqual([0, 1], metrics["recallAt5"])
        self.assertEqual([1, 5], metrics["precisionAt5"])
        self.assertEqual([1, 1], metrics["reciprocalRank"])
        full = self.evaluate([self.a, self.a, self.b], [])["metrics"]
        self.assertEqual([1, 1], full["recallAt5"])
        self.assertEqual([2, 5], full["precisionAt5"])

    def test_budget_loss(self):
        row = self.evaluate([self.c], [])
        self.assertEqual(["fact"], row["rankedNotVisible"])
        self.assertEqual([0, 1], row["metrics"]["modelInputCoverage"])

    def test_present_but_incorrect(self):
        row = self.evaluate([self.c], [self.c], used={}, passed=False,
                            claims=[{"label": "C"}, {"label": "U"}])
        self.assertEqual([0, 1], row["metrics"]["utilization"])
        self.assertEqual([1, 2], row["metrics"]["unsupported"])
        self.assertEqual([1, 2], row["metrics"]["contradiction"])
        self.assertEqual(["fact"], row["visibleNotUsed"])

    def test_wrong_citation_and_alternative(self):
        for wrong in ("a", "a+b", "d", "c+d"):
            with self.assertRaisesRegex(ValueError, "引用不能证明"):
                self.evaluate([], [self.c], used={"fact": [0]}, claims=[dict(label="S", source=wrong)])
        row = self.evaluate([], [self.a, self.b], used={"fact": [0, 1]},
                            claims=[dict(label="S", source="a"), dict(label="S", source="b")])
        self.assertEqual([1, 1], row["metrics"]["utilization"])

    def test_supplement_is_not_initial(self):
        for extra in (dict(self.c, directInjection=True), dict(self.c, channel="tool")):
            with self.assertRaises(ValueError):
                self.evaluate([extra], [extra])
            row = self.evaluate([], [extra])
            self.assertEqual([0, 1], row["metrics"]["recallAt5"])
            self.assertEqual([1, 1], row["metrics"]["modelInputCoverage"])

    def test_unobserved_empty_and_unknown(self):
        self.assertNotIn("recallAt5", self.evaluate(None, None)["metrics"])
        self.assertEqual([0, 1], self.evaluate([], [])["metrics"]["recallAt5"])
        self.probe["gold"] = []
        self.assertNotIn("recallAt5", self.evaluate([], [])["metrics"])

    def test_invalid_sources_and_repetitions(self):
        row = self.evaluate([], [])
        with self.assertRaises(ValueError):
            summarize([row, row], {"X.1": {}})
        for change in (dict(role="superseded"), dict(work="elsewhere"), dict(chapter=3)):
            self.sources["a"] = dict(work="W", chapter=1, role="published") | change
            with self.assertRaises(ValueError):
                self.evaluate([self.a], [])


    def test_observation_states_and_denominator(self):
        missing = self.evaluate(None, None)
        self.assertEqual("missing", missing["metricStatus"]["recallAt5"])
        self.assertEqual("missing", missing["metricStatus"]["taskSuccess"])
        row = self.evaluate([], [], passed=False, claims=[])
        self.assertEqual("not_applicable", row["metricStatus"]["utilization"])
        self.assertEqual("not_applicable", row["metricStatus"]["unsupported"])
        self.assertEqual([0, 1], row["metrics"]["taskSuccess"])
        expected = {"X.1": dict(facts=1, published=1, visible=0, claims=0, task=1)}
        self.assertEqual(["X.1"], summarize([row], expected)["failed"])
        with self.assertRaises(ValueError):
            summarize([row], expected | {"X.2": expected["X.1"]})
        for bad in ([0, 4], [6, 5], [True, 5], [0, 5.0]):
            row["metrics"]["precisionAt5"] = bad
            with self.assertRaises(ValueError):
                summarize([row], expected)

    def test_invalid_gold_and_judgment(self):
        for passed in (1, "false"):
            with self.assertRaises(ValueError):
                self.evaluate([], [], passed=passed)
        self.facts["fact"]["alternatives"] = [[]]
        with self.assertRaises(ValueError):
            self.evaluate([], [])


class RagCasesTest(unittest.TestCase):
    def test_different_turns_and_wrong_claim_reference(self):
        scope = {"staticTurn": 2, "turns": 2}
        source = dict(sourceType="turn", sourceId="current", sourceIds=["x"])
        evidence = [{"turn": 1, "retrieval": {"top5": []}, "matchedExactSourceTexts": []},
                    {"turn": 2, "retrieval": {"top5": ["hit"]}, "matchedExactSourceTexts": [source]}]
        record = {"turns": [{"turn": 1}, {"turn": 2}]}
        annotation = {"finalClaims": [{"turn": 1}, {"turn": 2}], "modelInput": [source]}
        with self.assertRaisesRegex(ValueError, "入模来源"):
            _score_scope(scope, evidence, dict(annotation, modelInput=[]), {}, record)
        selected, other = _score_scope(scope, evidence, annotation, {"x": [1]}, record)
        self.assertEqual(["hit"], selected["retrieval"]["top5"])
        self.assertIsNone(other)
        with self.assertRaisesRegex(ValueError, "引用"):
            _score_scope(scope, evidence, annotation, {"x": [0]}, record)
        for bad in (evidence[::-1], evidence[:1]):
            with self.assertRaisesRegex(ValueError, "轮次"):
                _score_scope(scope, bad, annotation, {}, record)

    def test_inheritance_has_independent_version_and_judgment(self):
        scope = {"staticTurn": 1, "turns": 2, "inheritanceTurn": 2}
        evidence = [{"generationId": 11, "matchedExactSourceTexts": []}, {"generationId": 22}]
        record = {"turns": [], "followUp": evidence[1], "adopted": {"contentHash": "a"}}
        label = {"finalClaims": [], "modelInput": [], "adoptedHash": "a"}
        _, other = _score_scope(scope, evidence, label, {}, record)
        self.assertEqual("missing", other["status"])
        self.assertIsNone(other["score"])
        with self.assertRaisesRegex(ValueError, "采纳版本"):
            _score_scope(scope, evidence, dict(label, adoptedHash="b"), {}, record)

    @unittest.skipUnless(os.environ.get("MOQI_RAG_FROZEN"), "需要冻结三臂归档和原始构建")
    def test_frozen_replay_and_coordinated_drift(self):
        folder = Path(os.environ["MOQI_RAG_FROZEN"])
        jar = Path(os.environ["MOQI_RAG_FROZEN_JAR"])
        result = replay_frozen(DATA, jar, folder)
        self.assertEqual(28, len(result["pairs"]))
        original = Path.read_bytes
        for target in (jar, DATA / "frozen.json", folder / "jobs.json", folder / "pairs.json"):
            with self.subTest(target=target.name), patch.object(
                    Path, "read_bytes", lambda p: original(p) + (b" " if p == target else b"")):
                with self.assertRaisesRegex(ValueError, "哈希|构建"):
                    replay_frozen(DATA, jar, folder)
        # 同时改动原排名与三臂、分数。结构一致的新结果不能冒充冻结批次。
        plan, data = fixtures(DATA)
        ranks = json.loads(original(folder / "ranking.json"))
        ranks[0]["retrieval"]["top5"] = []
        job = jobs(DATA)[0]
        result["pairs"][0] = pair(job, ranks[0]["retrieval"], data["gold"][0], plan)
        result["summary"] = breakdown(result["pairs"], DATA, ranks)
        drift = {folder / "ranking.json": json.dumps(ranks).encode(),
                 folder / "pairs.json": json.dumps(result).encode()}
        with patch.object(Path, "read_bytes", lambda p: drift[p] if p in drift else original(p)):
            with self.assertRaisesRegex(ValueError, "ranking.json 哈希"):
                replay_frozen(DATA, jar, folder)

    @unittest.skipUnless(os.environ.get("MOQI_RAG_ARCHIVE"), "需要受控历史档案")
    def test_extra_tool_trial_and_partial_request(self):
        base = ARCHIVE / "issue-225/finalb"
        original = Path.glob

        def extra(directory, pattern):
            yield from original(directory, pattern)
            if directory == base / "run":
                yield directory / "N05.1.r3.json"

        with patch.object(Path, "glob", extra), self.assertRaisesRegex(ValueError, "试次"):
            replay(ROOT, archive=ARCHIVE)
        base = ARCHIVE / "issue-208-v2/operator/sessions/C-t02/N05"
        with patch.object(Path, "glob", extra), self.assertRaisesRegex(ValueError, "试次"):
            replay(ROOT, archive=ARCHIVE)
        base = ARCHIVE / "issue-225/finalb"
        item = json.loads((base / "trace/N05.1.trace.json").read_bytes())["evidence"][0]
        record = json.loads((base / "run/N05.1.json").read_bytes())
        binding = json.loads((base / "mapping.json").read_bytes())["probes"]["N05.1"]
        limits = json.loads((ROOT / "docs/评测/边界专项/v1/inputs.json").read_bytes())["limits"]
        item["compiledRequest"] = {"messages": [{"role": "USER", "content": None}]}
        result = _tool_turn(item, binding, record, [], limits)
        self.assertEqual("partial", result["generationRequest"]["status"])
        passage, = [p for step in result["steps"] for p in step["passages"]]
        self.assertIsNone(passage["exactTextInRequest"])

    @unittest.skipUnless(DATA.is_dir(), "需要总仓 RAG 专项")
    def test_no_answer_in_ranking_jobs(self):
        rows = jobs(DATA)
        self.assertEqual(28, len({r["key"] for r in rows}))
        for row in rows:
            self.assertEqual({"key", "question", "passages", "at"}, set(row))
            if row["key"].endswith(".missing"):
                self.assertNotIn("P1", [p["id"] for p in row["passages"]])

    @unittest.skipUnless(DATA.is_dir(), "需要总仓 RAG 专项")
    def test_independent_plan_and_inputs(self):
        original = Path.read_bytes
        for name in ("inputs", "gold", "review208", "denominators208", "plan"):
            target = DATA / f"{name}.json"
            with self.subTest(name=name), patch.object(
                    Path, "read_bytes", lambda p: original(p) + (b" " if p == target else b"")):
                with self.assertRaisesRegex(ValueError, "哈希"):
                    jobs(DATA)

    @unittest.skipUnless(DATA.is_dir(), "需要总仓 RAG 专项")
    def test_three_arms_with_incomplete_noisy_hits(self):
        plan, data = fixtures(DATA)
        job = next(j for j in jobs(DATA) if j["key"] == "R06.noise")
        gold = next(g for g in data["gold"] if g["id"] == "R06")
        hits = []
        for p in (job["passages"][2], job["passages"][0]):
            chapter = p["chapter"]
            hits.append(dict(rank=len(hits)+1, workId=1, releaseId=1, revisionNo=1, chapterNo=chapter,
                             chapterId=chapter, revisionId=chapter, startOffset=0, endOffset=len(p["text"]),
                             text=p["text"]))
        retrieval = dict(top5=hits, strategy=plan["strategy"], query=job["question"])
        row = pair(job, retrieval, gold, plan)
        self.assertEqual([["P3", "P1"], ["P3", "P1", "P2"], ["P1", "P2"]],
                         [[p["id"] for p in v["passages"]] for v in row["packets"].values()])
        self.assertEqual([0, 1], row["ranking"]["recallAt5"])
        for change in (dict(startOffset=1), dict(chapterId=2), dict(revisionNo=True)):
            with self.assertRaises(ValueError):
                pair(job, dict(retrieval, top5=[hits[0] | change]), gold, plan)

    @unittest.skipUnless(os.environ.get("MOQI_RAG_ARCHIVE"), "需要受控历史档案")
    def test_raw_and_trace_drift(self):
        original = Path.read_bytes
        first = ARCHIVE / "issue-208-v2"
        tool = ARCHIVE / "issue-225/finalb"
        for target in (first / "operator/sessions/C-t02/N01/run/N01.1.json",
                       first / "derived-t02/run/N05.1.json", first / "derived-t02/traces/N01.1.trace.json",
                       first / "derived-t02/annotations.json", ARCHIVE / "issue-224/provider-snapshots.json",
                       tool / "trace/index.json", tool / "run/N05.1.json", tool / "trace/N05.1.r2.trace.json"):
            def changed(path):
                raw = original(path)
                if path != target:
                    return raw
                if path.name == "N05.1.r2.trace.json":
                    obj = json.loads(raw)
                    entries = obj["evidence"][0]["toolTrace"]["events"]
                    next(p for e in entries for step in e["entry"]["steps"]
                         for p in step["evidence"])["revisionId"] = -1
                    return json.dumps(obj).encode()
                return raw + b" "
            with self.subTest(target=target), patch.object(Path, "read_bytes", changed):
                with self.assertRaisesRegex(ValueError, "哈希"):
                    replay(ROOT, archive=ARCHIVE)

    @unittest.skipUnless(os.environ.get("MOQI_RAG_ARCHIVE"), "需要受控历史档案")
    def test_event_digest_without_outer_file_check(self):
        base = ARCHIVE / "issue-225/finalb"
        item = json.loads((base / "trace/N05.1.trace.json").read_bytes())["evidence"][0]
        record = json.loads((base / "run/N05.1.json").read_bytes())
        binding = json.loads((base / "mapping.json").read_bytes())["probes"]["N05.1"]
        limits = json.loads((ROOT / "docs/评测/边界专项/v1/inputs.json").read_bytes())["limits"]
        item["toolTrace"]["events"][-1]["entry"]["elapsedMillis"] += 1
        with self.assertRaisesRegex(ValueError, "工具事件内容哈希"):
            _tool_turn(item, binding, record, [], limits)

    @unittest.skipUnless(os.environ.get("MOQI_RAG_ARCHIVE"), "需要受控历史档案")
    def test_archived_metrics(self):
        data = replay(ROOT, archive=ARCHIVE)
        metrics = data["lexical"]["metrics"]
        for key, pair in (("recallAt5", (18, 29)), ("publishedRecallAt5", (18, 22)),
                          ("modelInputCoverage", (28, 29)), ("utilization", (23, 28)),
                          ("unsupported", (14, 116)), ("contradiction", (8, 116))):
            self.assertEqual(pair, (metrics[key]["numerator"], metrics[key]["denominator"]))
        self.assertEqual([True, False], [r["keySentence"] for r in data["hybrid"]["rows"]])
        self.assertEqual(14, len(data["tools"]["rows"]))
        self.assertIsNone(data["liveEmbedding"])
        self.assertEqual(["N16.1"], metrics["taskSuccess"]["missing"])
        self.assertEqual(["N10.1"], metrics["recallAt5"]["notApplicable"])
        self.assertEqual(11, len(data["lexical"]["failed"]))
        turns = [t for trial in data["tools"]["rows"].values() for t in trial]
        steps = [step for t in turns for step in t["steps"]]
        self.assertEqual(2, sum(t["generationRequest"]["status"] == "missing" for t in turns))
        self.assertEqual(14, sum(t["generationRequest"]["status"] == "complete" for t in turns))
        index = {r["probe"]: r for r in data["lexical"]["rows"]}
        self.assertEqual(2, index["N18.1"]["staticTurn"])
        self.assertEqual(1, index["N19.1"]["staticTurn"])
        self.assertEqual({"turn": 2, "status": "failed", "score": [0, 1]}, index["N19.1"]["dynamicInheritance"])
        self.assertEqual(15, len(steps))
        self.assertEqual(11, sum(step["status"] == "empty" for step in steps))
        passages = [p for step in steps for p in step["passages"]]
        self.assertEqual(["pending"] * 4, [p["sourceCheck"]["status"] for p in passages])
        expected = fixtures(DATA)[1]["denominators208"]
        rows = data["lexical"]["rows"]
        with self.assertRaises(ValueError):
            summarize(rows[:-1], expected)
        invalid = deepcopy(rows)
        invalid[0]["metrics"].update(unsupported=[2, 2], contradiction=[2, 2])
        with self.assertRaisesRegex(ValueError, "互斥"):
            summarize(invalid, expected)
        rows[0]["metrics"]["unsupported"][1] += 1
        rows[1]["metrics"]["unsupported"][1] -= 1
        with self.assertRaises(ValueError):
            summarize(rows, expected)

    @unittest.skipUnless(os.environ.get("MOQI_RAG_OUTPUT"), "需要指定 Java 离线运行目录")
    def test_packaged_retrieval(self):
        backend = Path(os.environ.get("MOQI_BACKEND_ROOT", ROOT / "moqi-backend"))
        jar, = (backend / "moqi-start/target").glob("*.jar")
        data = experiment(DATA, jar, Path(os.environ["MOQI_RAG_OUTPUT"]))
        rows = data["pairs"]
        rankings = json.loads((Path(os.environ["MOQI_RAG_OUTPUT"]) / "ranking.json").read_bytes())
        self.assertEqual(12, sum(r["kind"] == "answerable" for r in rows))
        self.assertEqual(10, sum(r["kind"] == "unknown" for r in rows))
        self.assertEqual(6, sum(r["kind"] == "conflict" for r in rows))
        plan, _ = fixtures(DATA)
        for row in rows:
            packets = row["packets"]
            self.assertEqual(plan["arms"], list(packets))
            for packet in packets.values():
                self.assertTrue(all(set(p) == {"chapter", "text"} for p in prompt_material(packet)["passages"]))
            self.assertTrue(packets["complete"]["passages"])
            if row["kind"] == "answerable":
                for arm in ("supplemented", "complete"):
                    self.assertEqual([1, 1], row[arm]["metrics"]["packetCoverage"])
                self.assertEqual(row["ranking"]["recallAt5"], row["natural"]["metrics"]["packetCoverage"])
            else:
                self.assertEqual({}, row["ranking"])
                ids = {p["id"] for p in packets["complete"]["passages"]}
                if row["kind"] == "conflict":
                    self.assertTrue({"P1", "P4"} <= ids)
                else:
                    self.assertEqual(set(plan["conditions"][row["key"].split(".")[1]]), ids)
                    self.assertEqual({}, row["complete"]["metrics"])
        for invalid in (rows[:-1], rows + [rows[0]], rows[1:] + [rows[1]]):
            with self.assertRaises(ValueError):
                breakdown(invalid, DATA, rankings)
        with self.assertRaises(ValueError):
            breakdown(rows, DATA, rankings[:-1])
        for change in ("split", "arm", "denominator", "interference", "ranked"):
            bad = deepcopy(rows)
            if change == "split":
                bad[0]["split"] = "holdout"
            elif change == "arm":
                del bad[0]["packets"]["complete"]
            elif change == "denominator":
                bad[0]["ranking"]["precisionAt5"][1] = 4
            elif change == "ranked":
                bad[0]["ranking"]["recallAt5"][0] = 0
            else:
                bad[1]["packets"]["supplemented"] = bad[1]["packets"]["complete"]
            with self.subTest(change=change), self.assertRaises(ValueError):
                breakdown(bad, DATA, rankings)
