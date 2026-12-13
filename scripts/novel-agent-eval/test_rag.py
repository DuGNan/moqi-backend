"""#235 可独立运行的故障对照及可选的历史归档、Java 排名回归。"""

import os
from pathlib import Path
import unittest

from rag_archive import replay
from rag_eval import measure, summarize
from rag_pairs import experiment, jobs


ROOT = Path(os.environ.get("MOQI_SUITE_ROOT", Path(__file__).resolve().parents[3])).resolve()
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
        for wrong in ("a", "a+b", "d"):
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
            summarize([row, row])
        for change in (dict(role="superseded"), dict(work="elsewhere"), dict(chapter=3)):
            self.sources["a"] = dict(work="W", chapter=1, role="published") | change
            with self.assertRaises(ValueError):
                self.evaluate([self.a], [])


class RagCasesTest(unittest.TestCase):
    @unittest.skipUnless(DATA.is_dir(), "需要总仓 RAG 专项")
    def test_no_answer_in_ranking_jobs(self):
        rows = jobs(DATA)
        self.assertEqual(28, len({r["key"] for r in rows}))
        for row in rows:
            self.assertEqual({"key", "question", "passages", "at"}, set(row))
            if row["key"].endswith(".missing"):
                self.assertNotIn("P1", [p["id"] for p in row["passages"]])

    @unittest.skipUnless(os.environ.get("MOQI_RAG_ARCHIVE"), "需要受控历史档案")
    def test_archived_metrics(self):
        data = replay(ROOT)
        metrics = data["lexical"]["metrics"]
        for key, pair in (("recallAt5", (18, 29)), ("publishedRecallAt5", (18, 22)),
                          ("modelInputCoverage", (28, 29)), ("utilization", (23, 28)),
                          ("unsupported", (14, 116)), ("contradiction", (8, 116))):
            self.assertEqual(pair, (metrics[key]["numerator"], metrics[key]["denominator"]))
        self.assertEqual([True, False], [r["keySentence"] for r in data["hybrid"]["rows"]])
        self.assertEqual(14, len(data["tools"]["rows"]))
        self.assertIsNone(data["liveEmbedding"])

    @unittest.skipUnless(os.environ.get("MOQI_RAG_OUTPUT"), "需要指定 Java 离线运行目录")
    def test_packaged_retrieval(self):
        jar, = (ROOT / "moqi-backend/moqi-start/target").glob("*.jar")
        data = experiment(DATA, jar, Path(os.environ["MOQI_RAG_OUTPUT"]))
        rows = data["pairs"]
        self.assertEqual(12, sum(r["kind"] == "answerable" for r in rows))
        self.assertEqual(10, sum(r["kind"] == "unknown" for r in rows))
        self.assertEqual(6, sum(r["kind"] == "conflict" for r in rows))
        for row in rows:
            self.assertEqual(row["packets"]["natural"]["question"], row["packets"]["complete"]["question"])
            if row["kind"] == "answerable":
                self.assertEqual([1, 1], row["complete"]["metrics"]["packetCoverage"])
                self.assertNotIn("modelInputCoverage", row["natural"]["metrics"])
                self.assertEqual(row["natural"]["metrics"]["recallAt5"],
                                 row["complete"]["metrics"]["recallAt5"])
            else:
                self.assertNotIn("recallAt5", row["natural"]["metrics"])
