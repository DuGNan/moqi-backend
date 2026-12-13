import java.util.List;

import com.fasterxml.jackson.databind.ObjectMapper;

import com.dugnan.moqi.chapter.policy.ParagraphEvidenceReview;
import com.dugnan.moqi.llm.LlmMessage;

/**
 * @author dgn
 * @date 2026-12-13
 * @description 用受测包的逐句检查器复核固定候选，仅使用题目指定的编号资料。
 */
public class NovelAgentSentenceChecker extends NovelAgentChecker {

    public static void main(String[] args) throws Exception {
        new NovelAgentSentenceChecker().run(args, "sentence");
    }

    @Override
    protected Review compile(String draft, List<LlmMessage> sources, int budget, ObjectMapper mapper) {
        var review = ParagraphEvidenceReview.bySentence(draft, sources, mapper);
        return new Review(ParagraphEvidenceReview.SENTENCE_TEMPLATE_VERSION, review.request(budget), review::apply);
    }
}
