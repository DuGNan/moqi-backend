package com.dugnan.moqi.chapter.policy;

import java.util.List;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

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
