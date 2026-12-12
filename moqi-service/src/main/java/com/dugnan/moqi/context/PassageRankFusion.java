package com.dugnan.moqi.context;

import java.text.Normalizer;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import com.dugnan.moqi.context.PublishedPassageRecall.ChannelDetail;
import com.dugnan.moqi.context.PublishedPassageRecall.Passage;

/**
 * @author dgn
 * @date 2026-12-10
 * @description 合并三路段落排名，以固定平滑常数和确定性并列规则选取前五条。
 */
final class PassageRankFusion {
    private static final int SMOOTHING = 60;
    private static final double CONTINUITY_WEIGHT = 0.75;
    private static final Comparator<Passage> LOCATION = Comparator.comparingInt(Passage::chapterNo).reversed()
            .thenComparing(Comparator.comparingLong(Passage::revisionId).reversed())
            .thenComparingInt(Passage::startOffset);
    private final Map<String, Entry> entries = new HashMap<>();

    List<Passage> rank(List<Passage> lexical, List<SemanticPassageIndex.Candidate> semantic, List<Passage> continuity) {
        for (int i = 0; i < lexical.size(); i++) {
            Passage passage = lexical.get(i);
            Entry entry = entry(passage);
            if (entry.lexicalRank == null) {
                entry.lexicalRank = i + 1;
                entry.lexicalScore = passage.score();
            }
        }
        for (int i = 0; i < semantic.size(); i++) {
            var candidate = semantic.get(i);
            Entry entry = entry(candidate.passage());
            if (entry.semanticRank == null) {
                entry.semanticRank = i + 1;
                entry.similarity = candidate.similarity();
            }
        }
        for (int i = 0; i < continuity.size(); i++) {
            Entry entry = entry(continuity.get(i));
            if (entry.continuityRank == null) {
                entry.continuityRank = i + 1;
            }
        }
        List<Entry> sorted = entries.values().stream().sorted(Comparator.comparingDouble(Entry::score).reversed()
                .thenComparing(e -> e.similarity, Comparator.nullsLast(Comparator.reverseOrder()))
                .thenComparing(e -> e.lexicalScore, Comparator.nullsLast(Comparator.reverseOrder()))
                .thenComparing(e -> e.passage.chapterNo(), Comparator.reverseOrder())
                .thenComparingInt(e -> e.passage.startOffset()).thenComparingLong(e -> e.passage.revisionId()))
                .limit(5).toList();
        return IntStream.range(0, sorted.size()).mapToObj(i -> sorted.get(i).ranked(i + 1)).toList();
    }

    private Entry entry(Passage passage) {
        String key = Normalizer.normalize(passage.text().strip(), Normalizer.Form.NFC);
        Entry entry = entries.computeIfAbsent(key, ignored -> new Entry());
        if (entry.passage == null || LOCATION.compare(passage, entry.passage) < 0) {
            entry.passage = passage;
        }
        return entry;
    }

    private static final class Entry {
        private Passage passage;
        private Integer lexicalRank;
        private Integer lexicalScore;
        private Integer semanticRank;
        private Double similarity;
        private Integer continuityRank;

        double score() {
            return contribution(lexicalRank, 1) + contribution(semanticRank, 1)
                    + contribution(continuityRank, CONTINUITY_WEIGHT);
        }

        private double contribution(Integer rank, double weight) {
            return rank == null ? 0 : weight / (SMOOTHING + rank);
        }

        Passage ranked(int rank) {
            var detail = new ChannelDetail(lexicalRank, lexicalScore, semanticRank,
                    similarity == null ? null : ChannelDetail.rounded(similarity), continuityRank,
                    ChannelDetail.rounded(score()));
            return new Passage(rank, lexicalScore == null ? 0 : lexicalScore, passage.releaseId(), passage.workId(),
                    passage.chapterId(), passage.chapterNo(), passage.revisionId(), passage.revisionNo(),
                    passage.startOffset(), passage.endOffset(), passage.text(), detail);
        }
    }
}
