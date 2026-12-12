package com.dugnan.moqi.context;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * @author dgn
 * @date 2026-12-10
 * @description 保存预算裁剪之前的相关正式正文排序、版本及原文定位。
 */
public record PublishedPassageRecall(String strategy, String query, List<Passage> top5,
        @JsonInclude(JsonInclude.Include.NON_NULL) Continuity continuity,
        @JsonInclude(JsonInclude.Include.NON_NULL) SemanticSummary semantic) {

    public PublishedPassageRecall(String strategy, String query, List<Passage> top5, Continuity continuity) {
        this(strategy, query, top5, continuity, null);
    }

    public record SemanticSummary(String status, String modelKey, int candidateVectors, int indexedNow,
            String semanticQuery, int missingPassages) {
        public SemanticSummary(String status, String modelKey, int candidateVectors, int indexedNow, String query) {
            this(status, modelKey, candidateVectors, indexedNow, query, 0);
        }

    }

    public record ChannelDetail(Integer lexicalRank, Integer lexicalScore, Integer semanticRank,
            BigDecimal semanticSimilarity, Integer continuityRank, BigDecimal fusedScore) {
        static BigDecimal rounded(double score) {
            return BigDecimal.valueOf(score).setScale(6, RoundingMode.HALF_UP);
        }
    }

    /** 补齐条数仅描述运行开销，不改变已冻结证据的身份。 */
    public PublishedPassageRecall fingerprintEvidence() {
        if (semantic == null) {
            return this;
        }
        return new PublishedPassageRecall(strategy, query, top5, continuity,
                new SemanticSummary(semantic.status(), semantic.modelKey(), semantic.candidateVectors(),
                        0, semantic.semanticQuery(), semantic.missingPassages()));
    }

    public PublishedPassageRecall {
        top5 = List.copyOf(top5);
    }

    public PublishedPassageRecall(String strategy, String query, List<Passage> top5) {
        this(strategy, query, top5, null);
    }

    /** 补充证据的名称线索及原文覆盖度；可从排名与匹配称呼复核分组。 */
    public record Continuity(String basis, int directCount, List<Cue> anchors, List<Match> matches) {
        public Continuity {
            anchors = List.copyOf(anchors);
            matches = List.copyOf(matches);
        }
    }

    public record Cue(String term, int visibleChapters) {
    }

    public record Match(int rank, String sourceId, List<String> anchors) {
        public Match {
            anchors = List.copyOf(anchors);
        }
    }

    /** 排名从一开始，截取位置以零基 Unicode 字符计数。 */
    public record Passage(int rank, int score, long releaseId, long workId, long chapterId, int chapterNo,
            long revisionId, int revisionNo, int startOffset, int endOffset, String text,
            @JsonInclude(JsonInclude.Include.NON_NULL) ChannelDetail channels) {

        public Passage(int rank, int score, long releaseId, long workId, long chapterId, int chapterNo,
                long revisionId, int revisionNo, int startOffset, int endOffset, String text) {
            this(rank, score, releaseId, workId, chapterId, chapterNo, revisionId, revisionNo,
                    startOffset, endOffset, text, null);
        }

        public String sourceId() {
            return revisionId + ":" + startOffset;
        }

        public String citedText() {
            return "第" + chapterNo + "章第" + revisionNo + "版：" + text;
        }
    }
}
