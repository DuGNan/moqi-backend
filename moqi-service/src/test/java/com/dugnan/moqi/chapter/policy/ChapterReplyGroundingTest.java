package com.dugnan.moqi.chapter.policy;

import java.util.List;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import com.dugnan.moqi.context.StoryContextAuthorityStatus;
import com.dugnan.moqi.context.StoryContextItem;
import com.dugnan.moqi.context.StoryContextSourceType;
import com.dugnan.moqi.llm.LlmMessage;
import com.dugnan.moqi.llm.LlmRole;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * @author dgn
 * @date 2026-11-17
 * @description 验证校验修订的来源定位、局部应用及无效结果拒绝。
 */
class ChapterReplyGroundingTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private final List<LlmMessage> sources = List.of(new LlmMessage(LlmRole.USER, "乙腾出位置。甲顺手递过去。"));

    @Test
    void ordinaryReviewNeverTreatsAssistantHistoryAsStoryEvidence() {
        var material = List.of(
                new LlmMessage(LlmRole.SYSTEM, "第4章第2版：何榆问季晴要不要一起留下。"),
                new LlmMessage(LlmRole.ASSISTANT, "我想过何榆是为了修钟。"),
                new LlmMessage(LlmRole.USER, "我们之前讨论过哪些方案？"));
        var review = ParagraphEvidenceReview.bySentence("修钟是我提过的。", material, mapper);
        var ordinary = review.request(4096);
        assertThat(ordinary.messages().get(2).role()).isEqualTo(LlmRole.ASSISTANT);
        assertThat(ordinary.messages().get(2).content()).contains("不可作为依据", "修钟").doesNotContain("【资料");
    }

    @Test
    void initialAndAdditionalStoryEvidenceUseTheSameFactAndOpinionBoundary() {
        var material = List.of(new LlmMessage(LlmRole.SYSTEM, "第2章第1版：贺白约周一在南站等。"));
        var review = ParagraphEvidenceReview.bySentence("贺白约周一在北站等。", material, mapper);
        var checked = review.request(4096);
        assertThat(checked.messages().get(3).role()).isEqualTo(LlmRole.USER);
        assertThat(checked.messages().get(3).content()).contains("同一件事", "地点", "没有提到", "读感")
                .doesNotContain("这是对构思的即时读感", "贺白", "南站", "北站");
        var extra = List.of(new LlmMessage(LlmRole.SYSTEM, "第1章第1版：贺白去买车票。"), material.get(0));
        var supplemented = ParagraphEvidenceReview.bySentence("贺白约周一在北站等。", extra, mapper).request(4096);
        assertThat(supplemented.messages().get(4)).isEqualTo(checked.messages().get(3));
        assertThat(supplemented.messages().get(2).content()).contains("资料 2", "南站");
        String change = """
                {"修改":[{"句":1,"错处":"北站","替换":"南站","类别":"明确冲突","说明":"约定地点不同",
                "依据":[{"资料":1,"段落":1,"原文":"贺白约周一在南站等"}]}]}
                """;
        assertThat(review.apply(change)).isEqualTo("贺白约周一在南站等。");
    }

    @Test
    void sentenceReviewCorrectsSeparateClaimsWithoutRewritingTheReadingBetweenThem() {
        String draft = "甲没让座。读着像是不舍得走。乙把伞丢掉了。\n\n乙把伞丢掉了。";
        var material = List.of(new LlmMessage(LlmRole.USER, "甲让座，乙把伞递给甲。"));
        var review = ParagraphEvidenceReview.bySentence(draft, material, mapper);
        String raw = """
                {"修改":[{"句":3,"错处":"丢掉了","替换":"递给甲","类别":"明确冲突",
                "说明":"动作不同","依据":[{"资料":1,"段落":1,"原文":"乙把伞递给甲"}]},
                {"句":1,"错处":"甲没让座。","替换":"甲让座。","类别":"明确冲突",
                "说明":"否定相反","依据":[{"资料":1,"段落":1,"原文":"甲让座"}]}]}
                """;
        assertThat(review.apply(raw)).isEqualTo("甲让座。读着像是不舍得走。乙把伞递给甲。\n\n乙把伞丢掉了。");
        assertThat(review.acceptedParagraphs()).containsExactly(1);
        assertThat(review.acceptedSentences()).containsExactlyInAnyOrder(1, 3);
    }

    @Test
    void retryRechecksBothTheAnswerAndItsReasonWhenTheirSourcesWereMisnumbered() {
        var records = List.of(new LlmMessage(LlmRole.SYSTEM, "顾南没看到改签通知。"),
                new LlmMessage(LlmRole.USER, "他知道改签吗？"));
        var review = ParagraphEvidenceReview.bySentence("知道。顾南看到了改签通知。", records, mapper);
        String corrected = """
                {"修改":[{"句":1,"错处":"知道。","替换":"不知道。","类别":"明确冲突","说明":"他不知道",
                "依据":[{"资料":1,"段落":1,"原文":"顾南没看到改签通知。"}]},
                {"句":2,"错处":"看到了","替换":"没看到","类别":"明确冲突","说明":"通知没有看到",
                "依据":[{"资料":1,"段落":1,"原文":"顾南没看到改签通知。"}]}]}
                """;
        assertThatThrownBy(() -> review.apply(corrected.replace("\"资料\":1", "\"资料\":2")))
                .hasMessageContaining("依据原句不在所引段落");
        assertThat(review.retryInstructions()).contains("只复核候选句 1、2", "直接回答", "理由", "分别");
        assertThat(review.retryInstructions()).contains("候选句 1 的第 1 条引文", "候选句 2 的第 1 条引文", "资料 1 段落 1")
                .doesNotContain("顾南", "改签通知");
        assertThat(review.apply(corrected)).isEqualTo("不知道。顾南没看到改签通知。");
        assertThat(review.retryInstructions()).doesNotContain("条引文");
    }

    @Test
    void retryLocatesAQuoteInNumberedSourcesWithoutAcceptingTheIncorrectCitation() {
        var material = List.of(new LlmMessage(LlmRole.ASSISTANT, "我记得是纸箱。"),
                new LlmMessage(LlmRole.USER, "是谁送来的？"),
                new LlmMessage(LlmRole.SYSTEM, "孟川下了车。\n\n阿宁把纸袋递给孟川。"));
        var review = ParagraphEvidenceReview.bySentence("孟川接到一只纸箱。", material, mapper);
        String wrong = """
                {"修改":[{"句":1,"错处":"纸箱","替换":"纸袋","类别":"明确冲突","说明":"物件不同",
                "依据":[{"资料":2,"段落":1,"原文":"阿宁把纸袋递给孟川。"}]}]}
                """;
        assertThatThrownBy(() -> review.apply(wrong)).hasMessageContaining("依据原句不在");
        assertThat(review.acceptedSentences()).isEmpty();
        assertThat(review.retryInstructions()).contains("资料 3 段落 2", "重新判断").doesNotContain("阿宁", "纸袋");
        String corrected = wrong.replace("\"资料\":2,\"段落\":1", "\"资料\":3,\"段落\":2");
        assertThat(review.apply(corrected)).isEqualTo("孟川接到一只纸袋。");
        var repeated = ParagraphEvidenceReview.bySentence("孟川接到一只纸箱。", material, mapper);
        assertThatThrownBy(() -> repeated.apply(wrong)).hasMessageContaining("依据原句不在");
        assertThatThrownBy(() -> repeated.apply(wrong)).hasMessageContaining("依据原句不在");
        assertThat(repeated.acceptedSentences()).isEmpty();
    }

    @Test
    void retryOmitsAmbiguousMissingAndAssistantOnlyQuotesAndRespectsAuthorBoundaries() {
        var material = List.of(new LlmMessage(LlmRole.ASSISTANT, "青色扇子。"),
                new LlmMessage(LlmRole.USER, "他拿了什么？"),
                new LlmMessage(LlmRole.SYSTEM, "宋清拿了书。\n\n宋清拿了书。红色封面。"));
        String wrong = """
                {"修改":[{"句":1,"错处":"报纸","替换":"书","类别":"明确冲突","说明":"物件不同",
                "依据":[{"资料":2,"段落":1,"原文":"宋清拿了书。"}]}]}
                """;
        for (String invalid : List.of(wrong, wrong.replace("宋清拿了书。", "青色扇子。"),
                wrong.replace("宋清拿了书。", "没写过的细节。"),
                wrong.replace("宋清拿了书。", "红色封面。").replace("明确冲突", "作者明确边界"))) {
            var review = ParagraphEvidenceReview.bySentence("宋清拿了报纸。", material, mapper);
            assertThatThrownBy(() -> review.apply(invalid)).hasMessageContaining("依据原句不在");
            assertThat(review.retryInstructions()).doesNotContain("条引文", "资料 3", "资料 1");
            assertThat(review.apply("{\"修改\":[]}")).isEqualTo("宋清拿了报纸。");
        }
    }

    @Test
    void sentenceReviewRetainsOriginalCoordinatesAndRejectsCrossSentenceRewrites() {
        String draft = "“你还去吗？”他问。甲先走；乙留下。\r\n\r\n甲先走。";
        var review = ParagraphEvidenceReview.bySentence(draft, sources, mapper);
        var messages = review.request(4096).messages();
        assertThat(messages.get(2).content()).contains("【候选句 1】“你还去吗？”他问。", "【候选句 2】甲先走；",
                "【候选句 3】乙留下。", "【候选句 4】甲先走。");
        String raw = """
                {"修改":[{"句":2,"错处":"甲先走；乙留下。","替换":"甲顺手递过去。","类别":"明确冲突",
                "说明":"原文动作不同","依据":[{"资料":1,"段落":1,"原文":"甲顺手递过去。"}]}]}
                """;
        assertThatThrownBy(() -> review.apply(raw)).hasMessageContaining("候选句");
        assertThat(review.retryInstructions()).contains("只复核候选句 2");
        assertThat(review.apply("{\"修改\":[]}")).isEqualTo(draft);
    }

    @Test
    void sentenceReviewKeepsLineBreaksOutsideEditsAndDoesNotInsertNewSentences() {
        String draft = "  甲让了座\r\n不是一次。她读了3.5页。\n\n\n第三段。";
        var review = ParagraphEvidenceReview.bySentence(draft, sources, mapper);
        var messages = review.request(4096).messages();
        assertThat(messages.get(2).content()).contains("【候选句 1】  甲让了座\n【候选句 2】不是一次。",
                "【候选句 3】她读了3.5页。", "【候选句 4】第三段。");
        assertThat(messages.get(3).role()).isEqualTo(LlmRole.USER);
        assertThat(messages.get(3).content()).contains("即时读感", "不能当作推翻读者不同判断的反证");
        String change = """
                {"修改":[{"句":1,"错处":"甲让了座","替换":"乙让了座","类别":"明确冲突",
                "说明":"动作归属有误","依据":[{"资料":1,"段落":1,"原文":"乙腾出位置。"}]}]}
                """;
        assertThatThrownBy(() -> review.apply(change.replace("乙让了座", "乙让了座。要追问吗？先等等")))
                .hasMessageContaining("另起一句");
        assertThat(review.apply(change)).isEqualTo(draft.replace("甲让了座", "乙让了座"));
    }

    @Test
    void unchangedProposalDoesNotInflateTheSentenceAudit() {
        String draft = "我觉得像是赌气。甲腾出位置。";
        var review = ParagraphEvidenceReview.bySentence(draft, sources, mapper);
        String raw = """
                {"修改":[{"句":1,"错处":"像是赌气","替换":"像是赌气","类别":"行动归属或范围",
                "说明":"保留这一解读","依据":[{"资料":1,"段落":1,"原文":"乙腾出位置。"}]},
                {"句":2,"错处":"甲","替换":"乙","类别":"明确冲突",
                "说明":"动作归属有误","依据":[{"资料":1,"段落":1,"原文":"乙腾出位置。"}]}]}
                """;
        assertThat(review.apply(raw)).isEqualTo("我觉得像是赌气。乙腾出位置。");
        assertThat(review.acceptedParagraphs()).containsExactly(1);
        assertThat(review.acceptedSentences()).containsExactly(2);
    }

    @Test
    void anAuthorsPersonalReadingAloneCannotOverruleAnotherReading() {
        var material = List.of(new LlmMessage(LlmRole.USER, "他先敲了门；我认为这算勇敢。你怎么看？"));
        var review = ParagraphEvidenceReview.bySentence("我更愿意说他在逞强。她先敲了门。", material, mapper);
        String raw = """
                {"修改":[{"句":1,"错处":"逞强","替换":"勇敢","类别":"明确冲突","说明":"作者认为是勇敢",
                "依据":[{"资料":1,"段落":1,"原文":"这算勇敢"}]},
                {"句":2,"错处":"她","替换":"他","类别":"明确冲突","说明":"敲门的人有误",
                "依据":[{"资料":1,"段落":1,"原文":"他先敲了门"}]}]}
                """;
        assertThat(review.apply(raw)).isEqualTo("我更愿意说他在逞强。他先敲了门。");
        assertThat(review.opinionOnlySentences()).containsExactly(1);
        assertThat(review.acceptedSentences()).containsExactly(2);
    }

    @Test
    void opinionCanSpanAnExplanationWithoutCoveringTheNextFact() {
        var material = List.of(new LlmMessage(LlmRole.USER, "我觉得他把钥匙放回去，就是愿意和解了，关门的是姐姐。"));
        String draft = "我读着更像告别。弟弟关门。";
        String raw = """
                {"修改":[{"句":1,"错处":"告别","替换":"和解","类别":"明确冲突","说明":"作者觉得是和解",
                "依据":[{"资料":1,"段落":1,"原文":"把钥匙放回去，就是愿意和解了"}]},
                {"句":2,"错处":"弟弟","替换":"姐姐","类别":"明确冲突","说明":"关门者有误",
                "依据":[{"资料":1,"段落":1,"原文":"关门的是姐姐"}]}]}
                """;
        var review = ParagraphEvidenceReview.bySentence(draft, material, mapper);
        assertThat(review.apply(raw)).isEqualTo("我读着更像告别。姐姐关门。");
        assertThat(review.opinionOnlySentences()).containsExactly(1);
        assertThat(review.acceptedSentences()).containsExactly(2);
        var withPause = List.of(new LlmMessage(LlmRole.USER, "在我看来，他把钥匙放回去，意味着愿意和解了，关门的是姐姐。"));
        assertThat(ParagraphEvidenceReview.bySentence(draft, withPause, mapper).apply(raw.replace("就是", "意味着")))
                .isEqualTo("我读着更像告别。姐姐关门。");
    }

    @Test
    void factQuotedSeparatelyFromAnAuthorsExplanationIsStillEvidence() {
        var material = List.of(new LlmMessage(LlmRole.USER, "在我看来她很勇敢，就是她先开的门。"));
        var review = ParagraphEvidenceReview.bySentence("他先开了门。", material, mapper);
        String raw = """
                {"修改":[{"句":1,"错处":"他","替换":"她","类别":"明确冲突","说明":"开门者有误",
                "依据":[{"资料":1,"段落":1,"原文":"她先开的门"}]}]}
                """;
        assertThat(review.apply(raw)).isEqualTo("她先开了门。");
        assertThat(review.opinionOnlySentences()).isEmpty();
    }

    @Test
    void opinionDoesNotHideAnIndependentCitationOrAnExplicitDecision() {
        var material = List.of(new LlmMessage(LlmRole.USER, "我觉得她挺勇敢，但敲门的是他。我觉得不要再问了。"));
        String draft = "她先敲了门。还要继续吗？";
        String raw = """
                {"修改":[{"句":1,"错处":"她","替换":"他","类别":"明确冲突","说明":"敲门者有误",
                "依据":[{"资料":1,"段落":1,"原文":"我觉得她挺勇敢"},{"资料":1,"段落":1,"原文":"敲门的是他"}]},
                {"句":2,"错处":"还要继续吗？","替换":"","类别":"作者明确边界","说明":"不再追问",
                "依据":[{"资料":1,"段落":1,"原文":"我觉得不要再问了。"}]}]}
                """;
        var review = ParagraphEvidenceReview.bySentence(draft, material, mapper);
        assertThat(review.apply(raw)).isEqualTo("他先敲了门。");
        assertThat(review.opinionOnlySentences()).isEmpty();
        assertThat(review.acceptedSentences()).containsExactly(1, 2);
    }

    @Test
    void firstPersonNarrationInThePublishedWorkRemainsQuotable() {
        var material = List.of(new LlmMessage(LlmRole.SYSTEM, "我觉得她挺勇敢。"));
        var review = ParagraphEvidenceReview.bySentence("叙述者原话是“我觉得她胆小”。", material, mapper);
        String raw = """
                {"修改":[{"句":1,"错处":"胆小","替换":"挺勇敢","类别":"明确冲突","说明":"引文相反",
                "依据":[{"资料":1,"段落":1,"原文":"我觉得她挺勇敢。"}]}]}
                """;
        assertThat(review.apply(raw)).isEqualTo("叙述者原话是“我觉得她挺勇敢”。");
        assertThat(review.opinionOnlySentences()).isEmpty();
    }

    @Test
    void punctuationCannotDisguiseDeletionOfAnIndependentReading() {
        var material = List.of(new LlmMessage(LlmRole.USER, "她先敲门，后来在楼下等。"));
        var review = ParagraphEvidenceReview.bySentence("他先敲门。她后来在楼下等，像是犹豫了。", material, mapper);
        String attempts = """
                {"修改":[{"句":1,"类别":"明确冲突","说明":"主语写错","错处":"他","替换":"她",
                "依据":[{"资料":1,"段落":1,"原文":"她先敲门"}]},
                {"句":2,"类别":"行动归属或范围","说明":"资料只说她在等","错处":"，像是犹豫了。","替换":"。",
                "依据":[{"资料":1,"段落":1,"原文":"后来在楼下等"}]}]}
                """;
        assertThatThrownBy(() -> review.apply(attempts)).hasMessageContaining("不能只留标点");
        assertThat(review.acceptedSentences()).containsExactly(1);
        assertThat(review.retryInstructions()).contains("只复核候选句 2");
        assertThat(review.apply("{\"修改\":[]}")).isEqualTo("她先敲门。她后来在楼下等，像是犹豫了。");
    }

    @Test
    void sentenceReviewCannotRemoveTheLineBetweenTwoClaims() {
        String draft = "甲让座\n乙留下。";
        String change = """
                {"修改":[{"句":1,"错处":"甲让座\\n","替换":"乙让座","类别":"明确冲突",
                "说明":"动作归属有误","依据":[{"资料":1,"段落":1,"原文":"乙腾出位置。"}]}]}
                """;
        var review = ParagraphEvidenceReview.bySentence(draft, sources, mapper);
        assertThatThrownBy(() -> review.apply(change)).hasMessageContaining("候选句");
        assertThatThrownBy(() -> review.apply(change.replace("甲让座\\n", "甲让座")
                .replace("乙让座", "乙\\n让座"))).hasMessageContaining("另起一句");
        assertThat(review.acceptedSentences()).isEmpty();
    }

    @Test
    void rejectsWholeSentenceReplacedByAFragmentWithoutItsBoundary() {
        var review = ParagraphEvidenceReview.bySentence("甲腾出位置，这样很好。接着聊。", sources, mapper);
        String raw = """
                {"修改":[{"句":1,"错处":"甲腾出位置，这样很好。","替换":"乙腾出位置","类别":"明确冲突",
                "说明":"主语错配","依据":[{"资料":1,"段落":1,"原文":"乙腾出位置。"}]}]}
                """;
        assertThatThrownBy(() -> review.apply(raw)).hasMessageContaining("句末标点");
        assertThat(review.acceptedSentences()).isEmpty();
        assertThat(review.apply(raw.replace("甲腾出位置，这样很好。", "甲腾出位置")))
                .isEqualTo("乙腾出位置，这样很好。接着聊。");
    }

    @Test
    void keepsSentenceNumbersStableForRepeatedPhrasesAndOutOfScopeRetries() {
        String draft = "甲腾出位置。甲腾出位置。甲腾出位置。";
        var review = ParagraphEvidenceReview.bySentence(draft, sources, mapper);
        String edit = """
                {"句":1,"错处":"甲腾出位置","替换":"乙腾出位置","类别":"明确冲突","说明":"动作者有误",
                "依据":[{"资料":1,"段落":1,"原文":"乙腾出位置。"}]}
                """;
        String second = edit.replace("\"句\":1", "\"句\":2");
        String third = edit.replace("\"句\":1", "\"句\":3");
        assertThatThrownBy(() -> review.apply("{\"修改\":[" + edit + "," + second + "," + second + "]}"))
                .hasMessageContaining("重复修改");
        assertThat(review.acceptedSentences()).containsExactly(1);
        assertThat(review.retryInstructions()).contains("只复核候选句 2");
        String retry = "{\"修改\":[" + edit.replace("\"替换\":\"乙", "\"替换\":\"丙")
                + "," + second + "," + third + "]}";
        assertThat(review.apply(retry)).isEqualTo("乙腾出位置。乙腾出位置。甲腾出位置。");
        assertThat(review.acceptedSentences()).containsExactly(1, 2);
    }

    @Test
    void sentenceDeletionRequiresAnAuthorBoundaryAndCannotLeaveAnOrphanQuestionMark() {
        var author = List.of(new LlmMessage(LlmRole.USER, "不要再问。"));
        String deletion = """
                {"修改":[{"句":2,"错处":"还要继续吗？","替换":"","类别":"作者明确边界","说明":"已收束",
                "依据":[{"资料":1,"段落":1,"原文":"不要再问。"}]}]}
                """;
        var review = ParagraphEvidenceReview.bySentence("我读到的是迟疑。还要继续吗？", author, mapper);
        assertThatThrownBy(() -> review.apply(deletion.replace("还要继续吗？", "还要继续吗")))
                .hasMessageContaining("包含句末标点");
        assertThat(review.apply(deletion)).isEqualTo("我读到的是迟疑。");
        var all = ParagraphEvidenceReview.bySentence("还要继续吗？", author, mapper);
        assertThatThrownBy(() -> all.apply(deletion.replace("\"句\":2", "\"句\":1")))
                .hasMessageContaining("没有可读回复");
        assertThat(all.acceptedSentences()).isEmpty();
        var fact = ParagraphEvidenceReview.bySentence("仍有疑问。还要继续吗？", author, mapper);
        assertThatThrownBy(() -> fact.apply(deletion.replace("作者明确边界", "明确冲突")))
                .hasMessageContaining("非空替换");
    }

    @Test
    void rejectsMalformedSentenceEditsAndUnmappedRoles() {
        var review = ParagraphEvidenceReview.bySentence("甲腾出位置。", sources, mapper);
        assertThatThrownBy(() -> review.apply("{\"修改\":[{\"段落\":1}]}")).hasMessageContaining("句编号无效");
        assertThatThrownBy(() -> review.apply("{\"修改\":[{\"句\":4294967297}]}")).hasMessageContaining("句编号无效");
        var unknown = item(StoryContextSourceType.CONVERSATION_TURN, "UNMAPPED", "旧消息",
                StoryContextAuthorityStatus.EVIDENCE);
        assertThatThrownBy(() -> ChapterReplyGrounding.sentenceSources(List.of(unknown)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(review.acceptedSentences()).isEmpty();
    }

    @Test
    void sentenceReviewAdmitsReferencedAuthorWordsButNotAssistantOrUnconfirmedSources() {
        var items = List.of(
                item(StoryContextSourceType.TARGET_TEXT, "SYSTEM", "非对话原文", StoryContextAuthorityStatus.EVIDENCE),
                item(StoryContextSourceType.TARGET_TEXT, "USER", "甲递的是伞", StoryContextAuthorityStatus.EVIDENCE),
                item(StoryContextSourceType.TARGET_TEXT, "ASSISTANT", "也许是书", StoryContextAuthorityStatus.CANDIDATE),
                item(StoryContextSourceType.CHAPTER_SUMMARY, "SYSTEM", "她曾送书", StoryContextAuthorityStatus.CANDIDATE),
                item(StoryContextSourceType.CHAPTER_CONSENSUS, "SYSTEM", "已经送达", StoryContextAuthorityStatus.PENDING),
                item(StoryContextSourceType.DECISION_FOCUS, "SYSTEM", "已否决", StoryContextAuthorityStatus.REJECTED),
                item(StoryContextSourceType.PUBLISHED_PASSAGE, "SYSTEM", "下雨了", StoryContextAuthorityStatus.EVIDENCE),
                item(StoryContextSourceType.USER_INPUT, "USER", "只谈判断", StoryContextAuthorityStatus.EVIDENCE));
        var material = ChapterReplyGrounding.sentenceSources(items);
        assertThat(material).extracting(LlmMessage::role).containsExactly(LlmRole.USER, LlmRole.ASSISTANT,
                LlmRole.ASSISTANT, LlmRole.ASSISTANT, LlmRole.ASSISTANT, LlmRole.SYSTEM, LlmRole.USER);
        var review = ParagraphEvidenceReview.bySentence("甲递的是书。", material, mapper);
        var messages = review.request(4096).messages();
        assertThat(messages.get(1).content()).isEqualTo("【资料 1】\n【段落 1】\n甲递的是伞");
        assertThat(messages.subList(2, 6)).allSatisfy(m -> assertThat(m.content()).doesNotContain("【资料"));
        String raw = """
                {"修改":[{"句":1,"错处":"书","替换":"伞","类别":"明确冲突",
                "说明":"物件不符","依据":[{"资料":1,"段落":1,"原文":"甲递的是伞"}]}]}
                """;
        assertThatThrownBy(() -> review.apply(raw.replace("\"资料\":1", "\"资料\":2")))
                .hasMessageContaining("不能引用助手背景");
        assertThat(review.apply(raw)).isEqualTo("甲递的是伞。");
    }

    private StoryContextItem item(StoryContextSourceType type, String role, String text,
            StoryContextAuthorityStatus status) {
        return new StoryContextItem(type, "item", null, null, role, text, false, 0, 0, 1, 1, null, status);
    }

    @Test
    void evidenceReviewAppliesOnlyTheQuotedConflictWithinNumberedParagraph() {
        String draft = "两个人在这一下接住了彼此。乙没有腾出位置。";
        String raw = """
                {"修改":[{"段落":1,"原句":"乙没有腾出位置。","替换":"乙腾出位置。",
                "类别":"明确冲突","依据":[{"资料":1,"段落":1,"原文":"乙腾出位置。"}],"说明":"原句否定了已有动作"}]}
                """;
        assertThat(ChapterReplyGrounding.apply(draft, raw, sources, mapper, true, true))
                .isEqualTo("两个人在这一下接住了彼此。乙腾出位置。");
        assertThatThrownBy(() -> ChapterReplyGrounding.apply(draft,
                raw.replace("\"原文\":\"乙腾出位置。\"", "\"原文\":\"乙从不推辞。\""),
                sources, mapper, true, true)).hasMessageContaining("依据原句不在所引段落");
        assertThatThrownBy(() -> ChapterReplyGrounding.apply(draft,
                raw.replace("明确冲突", "没有检索到"), sources, mapper, true, true))
                .hasMessageContaining("未知修改类别");
    }

    @Test
    void evidenceDeletionKeepsOnlyOnePunctuationMarkAtTheEditBoundary() {
        String draft = "这个动作已经够了，但可以要求再加一个停顿。\n\n下一处观察，保留。";
        String raw = """
                {"修改":[{"段落":1,"原句":"但可以要求再加一个停顿","替换":"","类别":"作者明确边界",
                "依据":[{"资料":1,"段落":1,"原文":"不用再加停顿。"}],"说明":"作者已排除追加停顿"}]}
                """;
        var author = List.of(new LlmMessage(LlmRole.USER, "不用再加停顿。"));
        assertThat(ChapterReplyGrounding.apply(draft, raw, author, mapper, true, true))
                .isEqualTo("这个动作已经够了。\n\n下一处观察，保留。");
        assertThat(ChapterReplyGrounding.apply(draft, "{\"修改\":[]}", author, mapper, true, true))
                .isEqualTo(draft);
    }

    @Test
    void evidenceReviewBindsQuotesToTheirParagraphAndAuthority() {
        String raw = """
                {"修改":[{"段落":2,"原句":"再追问。","替换":"到此为止。","类别":"作者明确边界",
                "依据":[{"资料":1,"段落":2,"原文":"不再追问。"}],"说明":"作者已收束"}]}
                """;
        String draft = "再追问。\n\n再追问。";
        String text = "先谈动作。\n\n不再追问。";
        var author = List.of(new LlmMessage(LlmRole.USER, text));
        assertThat(ChapterReplyGrounding.apply(draft, raw, author, mapper, true, true))
                .isEqualTo("再追问。\n\n到此为止。");
        assertThatThrownBy(() -> ChapterReplyGrounding.apply(draft + "再追问。", raw, author, mapper, true, true))
                .hasMessageContaining("无法唯一定位");
        assertThatThrownBy(() -> ChapterReplyGrounding.apply(draft, raw,
                List.of(new LlmMessage(LlmRole.SYSTEM, text)), mapper, true, true))
                .hasMessageContaining("必须引用作者原话");
        assertThatThrownBy(() -> ChapterReplyGrounding.apply(draft, raw,
                List.of(new LlmMessage(LlmRole.ASSISTANT, text)), mapper, true, true))
                .hasMessageContaining("不能引用助手背景");
    }

    @Test
    void unknownCurrentStateCannotBeDeletedUsingAnEarlierObservation() {
        String draft = "当时还有半杯水；现在剩多少不清楚。";
        var material = List.of(new LlmMessage(LlmRole.SYSTEM, "当时还有半杯水。"));
        var review = new ParagraphEvidenceReview(draft, material, mapper);
        String removal = """
                {"修改":[{"段落":1,"原句":"现在剩多少不清楚。","替换":"","类别":"行动归属或范围",
                "依据":[{"资料":1,"段落":1,"原文":"当时还有半杯水。"}],"说明":"选段没有提及现状"}]}
                """;
        assertThatThrownBy(() -> review.apply(removal)).hasMessageContaining("非空替换");
        assertThat(review.apply("{\"修改\":[]}")).isEqualTo(draft);
    }

    @Test
    void retryCannotOverwriteAcceptedOrPreviouslyUntouchedParagraphs() {
        var review = new ParagraphEvidenceReview("甲腾出位置。\n\n甲接过。\n\n保留判断。", sources, mapper);
        String edit = """
                {"段落":1,"原句":"甲腾出位置。","替换":"乙腾出位置。","类别":"明确冲突",
                "依据":[{"资料":1,"段落":1,"原文":"乙腾出位置。"}],"说明":"主语错误"}
                """;
        String initial = "{\"修改\":[" + edit + ",{\"段落\":2}]}";
        assertThatThrownBy(() -> review.apply(initial)).hasMessageContaining("原句");
        assertThat(review.acceptedParagraphs()).containsExactly(1);
        String untouched = edit.replace("\"段落\":1,\"原句\"", "\"段落\":3,\"原句\"")
                .replace("甲腾出位置。", "保留判断。");
        String retry = "{\"修改\":[" + edit.replace("乙腾出位置。\",\"类别", "被改写。\",\"类别")
                + "," + untouched + "]}";
        assertThat(review.apply(retry)).isEqualTo("乙腾出位置。\n\n甲接过。\n\n保留判断。");
    }

    @Test
    void distinguishesRequestFromSubsequentGiftAndPreservesReading() {
        String draft = "甲先开口要了水，后来主动把水递给乙。这个来回很自然。";
        var material = List.of(new LlmMessage(LlmRole.USER, "甲要了一杯水，见乙口渴，主动把水给乙。"));
        var review = new ParagraphEvidenceReview(draft, material, mapper);
        assertThat(review.request(4096).messages().get(0).content())
                .contains("前一步开口不能反证后一步出于自发", "不能只引用索取那半句", "换成本段主语");
        assertThat(review.apply("{\"修改\":[]}")).isEqualTo(draft);
    }

    @Test
    void changingTheFirstActorRequiresAccountingForTheRestOfThatSentence() {
        String draft = "她后来主动提议。甲先去外地，回来后又提议修桥。这个念头很动人。";
        var facts = List.of(new LlmMessage(LlmRole.USER, "乙先去外地。甲提议修桥。"));
        var review = new ParagraphEvidenceReview(draft, facts, mapper);
        String partial = """
                {"修改":[{"段落":1,"原句":"甲先去外地","替换":"乙先去外地","类别":"行动归属或范围",
                "依据":[{"资料":1,"段落":1,"原文":"乙先去外地"}],"说明":"出门的是乙"}]}
                """;
        assertThatThrownBy(() -> review.apply(partial)).hasMessageContaining("引用到句末");
        assertThat(review.acceptedParagraphs()).isEmpty();
        String correction = """
                {"修改":[{"段落":1,"原句":"甲先去外地，回来后又提议修桥。","替换":"乙先去外地，后来甲提议修桥。",
                "类别":"行动归属或范围","依据":[{"资料":1,"段落":1,"原文":"乙先去外地。甲提议修桥。"}],"说明":"两人动作不同"}]}
                """;
        assertThat(review.apply(correction)).isEqualTo("她后来主动提议。乙先去外地，后来甲提议修桥。这个念头很动人。");
        assertThat(review.request(4096).messages().get(0).content()).contains("直接回答", "结论与依据矛盾时一起改正");
    }

    @Test
    void allowsIndependentActionCorrectionEndingAtEitherSideOfSemicolon() {
        String draft = "说得通。甲先要了水，随后给乙倒水，都是甲递给乙；这段很自然。";
        var facts = List.of(new LlmMessage(LlmRole.USER, "甲先要水，又给乙倒水。"));
        for (String separator : List.of("", "；")) {
            var review = new ParagraphEvidenceReview(draft, facts, mapper);
            String raw = """
                    {"修改":[{"段落":1,"原句":"甲先要了水，随后给乙倒水，都是甲递给乙%s",
                    "替换":"甲先要水，随后主动给乙倒水%s","类别":"行动归属或范围",
                    "依据":[{"资料":1,"段落":1,"原文":"甲先要水，又给乙倒水。"}],"说明":"索取和递出方向不同"}]}
                    """.formatted(separator, separator);
            assertThat(review.apply(raw)).isEqualTo("说得通。甲先要水，随后主动给乙倒水；这段很自然。");
        }
    }

    @Test
    void unlocatableEditRequiresRecheckingAllUnlockedParagraphs() {
        var review = new ParagraphEvidenceReview("甲腾出位置。\n\n甲接过。\n\n甲腾出位置。", sources, mapper);
        String edit = """
                {"段落":1,"原句":"甲腾出位置。","替换":"乙腾出位置。","类别":"明确冲突",
                "依据":[{"资料":1,"段落":1,"原文":"乙腾出位置。"}],"说明":"主语错误"}
                """;
        String first = "{\"修改\":[" + edit + ",{\"段落\":2},{\"段落\":999}]}";
        assertThatThrownBy(() -> review.apply(first)).hasMessageContaining("编号无效");
        assertThat(review.acceptedParagraphs()).containsExactly(1);
        assertThat(review.retryInstructions()).contains("重新核对原候选");
        String retry = "{\"修改\":[" + edit.replace("\"段落\":1,\"原句\"", "\"段落\":3,\"原句\"") + "]}";
        assertThat(review.apply(retry)).isEqualTo("乙腾出位置。\n\n甲接过。\n\n乙腾出位置。");
    }

    @Test
    void evidenceReviewPreservesUnverifiedPriorFactAndReasonableReading() {
        String draft = "方叙在昆明长大。此处的递碗可以读成一次主动回应。";
        var request = ChapterReplyGrounding.request(sources, draft, 4096, false, true, true);
        assertThat(request.messages().get(0).content())
                .contains("可能不涵盖全部前文", "缺少资料时保持原句", "保留读得通的文学解读");
        assertThat(ChapterReplyGrounding.apply(draft, "{\"修改\":[]}", sources, mapper, true, true))
                .isEqualTo(draft);
    }

    @Test
    void numberedReviewLocatesIdenticalParagraphsWithoutCopyingOriginal() {
        String raw = """
                {"修改":[{"段落":2,"替换":"乙有回应。","类别":"无据判断",
                "依据":[{"资料":1,"段落":1}],"说明":"乙已经腾出位置"}]}
                """;
        assertThat(ChapterReplyGrounding.apply("乙没有回应。\n\n乙没有回应。", raw, sources, mapper, true))
                .isEqualTo("乙没有回应。\n\n乙有回应。");
        var request = ChapterReplyGrounding.request(sources, "甲。\n\n乙。", 8192, false, true);
        assertThat(request.messages().get(request.messages().size() - 2).content())
                .contains("【候选段落 1】", "【候选段落 2】");
    }

    @Test
    void numberedReviewRejectsMissingAndDuplicateParagraphs() {
        String item = """
                {"段落":1,"替换":"乙有回应。","类别":"无据判断",
                "依据":[{"资料":1,"段落":1}],"说明":"乙已经腾出位置"}
                """;
        assertThatThrownBy(() -> ChapterReplyGrounding.apply("原段。",
                "{\"修改\":[" + item + "," + item + "]}", sources, mapper, true))
                .hasMessageContaining("重复修改");
        assertThatThrownBy(() -> ChapterReplyGrounding.apply("原段。",
                "{\"修改\":[" + item.replace("\"段落\":1", "\"段落\":9") + "]}", sources, mapper, true))
                .hasMessageContaining("段落不存在");
    }

    @Test
    void numberedReviewStillRejectsAssistantAsEvidence() {
        String raw = """
                {"修改":[{"段落":1,"替换":"乙有回应。","类别":"无据判断",
                "依据":[{"资料":1,"段落":1}],"说明":"乙已经腾出位置"}]}
                """;
        assertThatThrownBy(() -> ChapterReplyGrounding.apply("乙没有回应。", raw,
                List.of(new LlmMessage(LlmRole.ASSISTANT, "乙腾出位置。")), mapper, true))
                .hasMessageContaining("不能引用助手背景");
    }

    @Test
    void reviewCandidateNeverBecomesAuthorInput() {
        for (boolean factsOnly : List.of(true, false)) {
            var messages = ChapterReplyGrounding.request(sources, "尚未确认的判断", 4096, factsOnly).messages();
            assertThat(messages).filteredOn(message -> message.content().contains("尚未确认的判断"))
                    .extracting(LlmMessage::role).containsExactly(LlmRole.ASSISTANT);
            assertThat(messages).filteredOn(message -> message.content().contains("乙腾出位置"))
                    .extracting(LlmMessage::role).containsExactly(LlmRole.USER);
        }
    }

    @Test
    void preservesUnchangedResponseExactly() {
        assertThat(ChapterReplyGrounding.apply("观察。\n\n问题？", "{\"修改\":[]}", sources, mapper))
                .isEqualTo("观察。\n\n问题？");
    }

    @Test
    void numberedEvidenceResolvesToFrozenParagraphAndRejectsInventedNumbers() {
        String raw = """
                {"修改":[{"原句":"乙没有回应。","替换":"乙腾出了位置。","类别":"事实归属",
                "说明":"动作已经表达回应","依据":[{"资料":1,"段落":1}]}]}
                """;
        assertThat(ChapterReplyGrounding.apply("乙没有回应。", raw, sources, mapper)).isEqualTo("乙腾出了位置。");
        assertThatThrownBy(() -> ChapterReplyGrounding.apply("乙没有回应。",
                raw.replace("\"段落\":1", "\"段落\":2"), sources, mapper)).hasMessageContaining("段落不存在");
    }

    @Test
    void unconfirmedBackgroundHasNoCitableNumber() {
        var request = ChapterReplyGrounding.request(List.of(
                new LlmMessage(LlmRole.ASSISTANT, "尚待复核的作品摘要"),
                new LlmMessage(LlmRole.USER, "作者确定的动作")), "待核对回复", 4096);
        assertThat(request.messages()).filteredOn(message -> message.content().contains("尚待复核的作品摘要"))
                .allSatisfy(message -> assertThat(message.content()).doesNotContain("【资料", "【段落"));
        assertThat(request.messages()).filteredOn(message -> message.content().contains("作者确定的动作"))
                .allSatisfy(message -> assertThat(message.content()).contains("【资料 2】", "【段落 1】"));
    }

    @Test
    void appliesOnlyEvidenceBackedSpan() {
        assertThat(ChapterReplyGrounding.apply("甲已自然。乙没有回应。末句。",
                review("乙没有回应。", "乙用动作回应了。", "乙腾出位置。"), sources, mapper))
                .isEqualTo("甲已自然。乙用动作回应了。末句。");
    }

    @Test
    void rejectsInventedEvidenceAndAssistantAsAuthority() {
        assertThatThrownBy(() -> ChapterReplyGrounding.apply("乙没有回应。",
                review("乙没有回应。", "", "乙答应了。"), sources, mapper)).hasMessageContaining("来源不匹配");
        assertThatThrownBy(() -> ChapterReplyGrounding.apply("乙没有回应。",
                review("乙没有回应。", "回应了。", "乙腾出位置。"),
                List.of(new LlmMessage(LlmRole.ASSISTANT, "乙腾出位置。")), mapper))
                .hasMessageContaining("来源不匹配");
    }

    @Test
    void rejectsMissingAmbiguousAndOverlappingTargets() throws Exception {
        String change = review("乙没有回应。", "回应了。", "乙腾出位置。");
        assertThatThrownBy(() -> ChapterReplyGrounding.apply("别的回复。", change, sources, mapper))
                .hasMessageContaining("唯一定位");
        assertThatThrownBy(() -> ChapterReplyGrounding.apply("乙没有回应。乙没有回应。", change, sources, mapper))
                .hasMessageContaining("唯一定位");
        var root = mapper.readTree(change);
        ((com.fasterxml.jackson.databind.node.ArrayNode) root.path("修改")).add(root.path("修改").get(0));
        assertThatThrownBy(() -> ChapterReplyGrounding.apply("乙没有回应。", root.toString(), sources, mapper))
                .hasMessageContaining("范围重叠");
    }

    @Test
    void rejectsMalformedOrEmptyOutput() {
        assertThatThrownBy(() -> ChapterReplyGrounding.apply("候选。", "{}", sources, mapper))
                .hasMessageContaining("缺少修改数组");
        assertThatThrownBy(() -> ChapterReplyGrounding.apply("乙没有回应。",
                review("乙没有回应。", "", "乙腾出位置。"), sources, mapper)).hasMessageContaining("没有可读回复");
    }

    @Test
    void removesDependentConclusionWithRejectedParagraphAndAcceptsNumericReference() {
        String raw = review("乙没有回应。所以关系没推进。", "", "乙腾出位置。").replace("\"资料\":1", "\"资料\":\"1\"");
        assertThat(ChapterReplyGrounding.apply("有效观察。\n\n乙没有回应。所以关系没推进。\n\n另一个观察。", raw, sources, mapper))
                .doesNotContain("关系没推进").contains("有效观察。", "另一个观察。");
    }

    @Test
    void partialDeletionCannotSilentlyRemoveValidCharacterAnalysis() {
        String paragraph = "乙主动腾出了位置。以前乙从不主动。";
        assertThatThrownBy(() -> ChapterReplyGrounding.apply(paragraph,
                review("以前乙从不主动。", "", "乙腾出位置。"), sources, mapper))
                .hasMessageContaining("局部删除不能扩大到整段");
        assertThat(ChapterReplyGrounding.apply(paragraph,
                review(paragraph, "乙主动腾出了位置。", "乙腾出位置。"), sources, mapper))
                .isEqualTo("乙主动腾出了位置。");
    }

    private String review(String original, String replacement, String quote) {
        var root = mapper.createObjectNode();
        var edit = root.putArray("修改").addObject();
        edit.put("原句", original).put("替换", replacement).put("类别", "无据判断").put("说明", "忽略了乙的动作");
        edit.putArray("依据").addObject().put("资料", 1).put("原文", quote);
        return root.toString();
    }
}
