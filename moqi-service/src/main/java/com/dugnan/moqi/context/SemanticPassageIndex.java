package com.dugnan.moqi.context;

import java.util.List;

import com.dugnan.moqi.context.PublishedPassageRecall.Passage;
import com.dugnan.moqi.context.PublishedPassageRecall.SemanticSummary;

/**
 * @author dgn
 * @date 2026-12-10
 * @description 查询当前故事时点内的语义候选；未配置或降级状态由调用方沿用词法排序。
 */
public interface SemanticPassageIndex {
    /**
     * 检索作品在故事时点内的段落。
     *
     * @param workId 作品标识
     * @param chapterNo 可见章节截点
     * @param query 语义查询
     * @return 通道状态和候选列表
     */
    Result search(long workId, int chapterNo, String query);

    /**
     * 提供词法基线使用的空索引。
     *
     * @return 关闭的语义通道
     */
    static SemanticPassageIndex noop() {
        return (workId, chapterNo, query) -> Result.unconfigured();
    }

    record Candidate(Passage passage, double similarity) {
    }

    record Result(SemanticSummary summary, List<Candidate> candidates, Long releaseId) {
        public Result(SemanticSummary summary, List<Candidate> candidates) {
            this(summary, candidates, candidates.isEmpty() ? null : candidates.get(0).passage().releaseId());
        }

        public static Result unconfigured() {
            return new Result(null, List.of());
        }

        public boolean active() {
            return summary != null && "active".equals(summary.status());
        }
    }
}
