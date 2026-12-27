package com.dugnan.moqi.chapter.policy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import com.dugnan.moqi.chapter.interaction.DiscussionInteractionCodec.StructuredOutputException;
import com.dugnan.moqi.context.StoryContextAuthorityStatus;
import com.dugnan.moqi.context.StoryContextItem;
import com.dugnan.moqi.context.StoryContextProfile;
import com.dugnan.moqi.context.StoryContextSnapshot;
import com.dugnan.moqi.context.StoryContextSourceType;
import com.dugnan.moqi.context.StoryToolJournal.Evidence;
import com.dugnan.moqi.llm.LlmMessage;
import com.dugnan.moqi.llm.LlmResponseFormat;
import com.dugnan.moqi.llm.LlmRole;

/**
 * @author dgn
 * @date 2026-12-13
 * @description 验证回顾引用仅来自完整对话和可见正文，不能由候选回复指定发言人或颠倒时间。
 */
class DiscussionRecallReviewTest {
    private static final String HISTORY = "上次我们讨论过哪些理由，谁先提的？";
    private static final String MIXED = "哪些理由已经写进正文，哪些只是我们之前聊过的？";
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void distinguishesProhibitedFollowUpsFromRequestedAnalysis() {
        String question = "我们上次讨论过哪些留客动机？";
        for (String suffix : List.of("不要再想新的。", "不用提供新方案。", "请别继续写。", "无需比较。", "不要改写。")) {
            assertThat(DiscussionRecallIntent.detect(question + suffix)).as(suffix)
                    .isEqualTo(DiscussionRecallIntent.CHAT);
        }
        for (String suffix : List.of("帮我比较一下。", "给每个方案打分。", "比较两种方案的优缺点。",
                "不用继续写，但请分析一下。", "再想两个。", "帮我对比一下两种方案的好坏。")) {
            assertThat(DiscussionRecallIntent.detect(question + suffix)).as(suffix)
                    .isEqualTo(DiscussionRecallIntent.NONE);
        }
        assertThat(DiscussionRecallIntent.detect("上次我说的那个人是谁，帮我查一下他的身份。"))
                .isEqualTo(DiscussionRecallIntent.NONE);
        assertThat(DiscussionRecallIntent.detect("我们之前讨论过哪些动机？不要改写，对照正文。"))
                .isEqualTo(DiscussionRecallIntent.WITH_STORY);
    }

    @Test
    void limitsFirstQuoteToOneSentenceEvenWithinTheSameLine() {
        String question = "原来那个主意，是你先提的还是我先提的？只引第一句。";
        var turns = new StoryContextItem[] {user("还有别的办法吗？"), assistant("可以让他留下来。也可以让他第二天再走。")};
        var first = review(question, turns);
        assertThat(first.apply("{\"发言\":[2]}")).isEqualTo("我当时说过「可以让他留下来。」");
        assertThat(review(HISTORY, turns).apply("{\"发言\":[2]}")).contains("留下来。也可以");
        assertThat(review(question, user("他说“等我！”然后走了。"), assistant("好。"))
                .apply("{\"发言\":[1]}")).isEqualTo("你当时说过「他说“等我！”」");
    }

    @Test
    void identifiesSpeakerQuestionsWithoutTreatingAQuotedLineAsTheAuthorsRequest() {
        for (String question : List.of("我们当时聊过什么？", "还记得上回你给我提了什么建议吗？",
                "我上次对票根的去向说过什么？", "请查一下上回你提过什么。", "我们俩谁先想的这个主意？",
                "那个点子，最早是你还是我提的？", "那是你出的主意还是我出的？", "我有没有提过他喜欢唱戏？",
                "“写进正文”这几个字是我说的还是你说的？")) {
            assertThat(DiscussionRecallIntent.detect(question)).as(question).isEqualTo(DiscussionRecallIntent.CHAT);
        }
        for (String question : List.of("上次讨论过哪些说法，书里交代过吗？", "我们之前商量过的约定，正文写出来了吗？",
                "哪些是书里的原话，哪些只是上次我们讨论过的？", "我们之前聊过哪些动机，原文怎么写？")) {
            assertThat(DiscussionRecallIntent.detect(question)).as(question)
                    .isEqualTo(DiscussionRecallIntent.WITH_STORY);
        }
        for (String question : List.of("“那个人是你提的还是我提的？”这句台词自然吗？",
                "她说「你提的还是我提的」，他的反应是什么？", "文中他说\"我以前说过什么\"有什么作用？",
                "书里隔门哼歌是谁先提的？",
                "我上次提的方案可行吗？", "之前我们说过顺着剧情写，你认为会不会太早？", "我上次提过，他为什么不开门？",
                "我们上次讨论过的情节，接下来还有什么可写的？", "书里他们上次说过哪些话？")) {
            assertThat(DiscussionRecallIntent.detect(question)).as(question).isEqualTo(DiscussionRecallIntent.NONE);
        }
    }

    @Test
    void distinguishesPastSuggestionsFromDelegatingWorkOrLookingUpACharacter() {
        for (String question : List.of("这个办法是你先提了，还是我先提的？", "当初是你建议换结尾的吗？",
                "之前是我先提了散步，还是你想的？", "这件事咱们当初是怎么定的？", "上次我们聊到这里，后来怎么定的？",
                "上回你给我的建议有哪些？", "请找出上次我提过的几条思路。", "我们上次怎么讨论的？",
                "能把你上次给的三个建议按原话列一下吗？")) {
            assertThat(DiscussionRecallIntent.detect(question)).as(question).isEqualTo(DiscussionRecallIntent.CHAT);
        }
        for (String question : List.of("我提议的还是你来写吧。", "我先提了两个点，还是你帮我挑一个。",
                "上次他给的建议是什么？", "是你想要的吗？", "上次我说的那个人是谁，帮我查一下书里人物的身份。",
                "“上次你给我的建议有哪些？”这句适合做开场吗？", "上次我们提过的两个方案，帮我润色一下。")) {
            assertThat(DiscussionRecallIntent.detect(question)).as(question).isEqualTo(DiscussionRecallIntent.NONE);
        }
        assertThat(DiscussionRecallIntent.detect("我们当初怎么定的，前文又是怎么写的？"))
                .isEqualTo(DiscussionRecallIntent.WITH_STORY);
    }

    @Test
    void preservesQuotedWordsInTheActualRequestEvenWhenTheyDoNotClassifyTheTask() {
        String question = "“怎么写”这个问题，是你先提的还是我先提的？";
        var messages = review(question, user("这里怎么写？"), assistant("写成短句。")).request(4096).messages();
        assertThat(messages).endsWith(new LlmMessage(LlmRole.USER, question));
        assertThat(messages.get(0).content()).endsWith("格式为 {\"发言\":[]}。");
    }

    @Test
    void usesTheChapterToIdentifyTheEventButOnlyQuotesTheConversationForAChatQuestion() {
        String question = "上次我们提过什么送人的理由，谁想的？";
        var review = review(question, chapter("【当前章节正文】她开车去车站送小陈。"),
                user("还能怎么解释？"), assistant("我猜她开车去车站是为了顺道取包裹。"));
        var messages = review.request(4096).messages();
        assertThat(messages.get(1)).isEqualTo(new LlmMessage(LlmRole.SYSTEM,
                "【只用来理解话题的正文，不是发言】她开车去车站送小陈。"));
        assertThat(messages.get(3)).isEqualTo(new LlmMessage(LlmRole.ASSISTANT, "【2】助手：我猜她开车去车站是为了顺道取包裹。"));
        assertThat(messages).hasSize(5).endsWith(new LlmMessage(LlmRole.USER, question));
        assertThat(messages.get(0).content()).contains("谁的哪一次行动", "这趟来意", "另一次行动的理由都不选")
                .doesNotContain("只写经过");
        assertThat(review.apply("{\"发言\":[2]}")).isEqualTo("""
                我当时说过「我猜她开车去车站是为了顺道取包裹。」
                这只是我当时的说法，不能算你已经采纳。""");
        assertThat(review.apply("{\"发言\":[]}")).contains("没找到").doesNotContain("取包裹");
    }

    @Test
    void buildsTheAnswerFromRealSpeakersEvenWhenSelectionIsBackwards() {
        var review = review(HISTORY, user("我想的是还伞，还没定。"), assistant("也许他是来送信的。"),
                user("不选还伞。送信这个就定了。"), assistant("收到。"));
        String answer = review.apply("""
                {"发言":[4,3,2,1,3,1]}
                """);
        assertThat(answer).isEqualTo("""
                你当时说过「我想的是还伞，还没定。」
                我后来说「也许他是来送信的。」
                你后来说「不选还伞。送信这个就定了。」""");
        assertThat(answer).doesNotContain("道谢", "收到", "发言", "【");
        assertThat(review.request(4096).options().responseFormat()).isEqualTo(LlmResponseFormat.JSON_OBJECT);
        assertThat(review.request(4096).messages()).extracting(LlmMessage::role)
                .containsExactly(LlmRole.SYSTEM, LlmRole.USER, LlmRole.ASSISTANT, LlmRole.USER, LlmRole.ASSISTANT,
                        LlmRole.USER);
    }

    @Test
    void pairsTheFirstSuggestionWithTheAuthorsLaterReservationWhenSelected() {
        var turns = new StoryContextItem[] {user("开场还可以怎么写？"), assistant("要不要让他隔着门哼歌？"),
                user("哼歌先留着，不要定。"), assistant("收到。")};
        String question = "隔门哼歌这件事，最早是我提的还是你提的？";
        var recall = review(question, turns);
        assertThat(recall.request(4096).messages().get(0).content()).contains("保留待定", "只要最初那一句");
        assertThat(recall.apply("{\"发言\":[3,2]}")).isEqualTo("""
                我当时说过「要不要让他隔着门哼歌？」
                你后来说「哼歌先留着，不要定。」""");
    }

    @Test
    void quotesOnlyTheEarliestSelectedLineOnAnExplicitRequest() {
        String ask = "纸灯留在岸上，是你提的还是我提的？";
        var turns = new StoryContextItem[] {user("这一段还有别的写法吗？"), assistant("让纸灯留在岸上吧。"),
                user("先留着，再看看。"), assistant("好。")};
        for (String suffix : List.of("只引用最初提出这个想法的那一句。", "只要最初那一句。", "只给我最早的原话")) {
            var recall = review(ask + suffix, turns);
            assertThat(recall.apply("{\"发言\":[3,2,3]}")).isEqualTo("我当时说过「让纸灯留在岸上吧。」");
            assertThat(recall.apply("{\"发言\":[]}")).contains("没找到");
            rejects(recall, "{\"发言\":[2,999]}");
        }
        for (String suffix : List.of("不只要最初那一句。", "只要第一句和最后一句。", "“只引第一句”这几个字。")) {
            var recall = review(ask + suffix, turns);
            assertThat(recall.apply("{\"发言\":[3,2]}")).as(suffix).contains("你后来说「先留着，再看看。」");
        }
    }

    @Test
    void usesCurrentTextAndRealPassagesOnlyForBookFacts() {
        var review = review(MIXED, chapter("【当前章节正文】他站在门口。\n\n她递给他一张纸。"),
                user("他为什么来？"), assistant("也许是为了补课。"));
        var request = review.request(8192);
        assertThat(request.messages().get(0).content()).contains("最后一句是作者现在的问题", "是否写出来要另看正文")
                .doesNotContain("只要最初那一句");
        assertThat(request.messages()).hasSize(5).endsWith(new LlmMessage(LlmRole.USER, MIXED));
        assertThat(request.messages()).extracting(LlmMessage::content)
                .noneMatch(text -> text.contains("【待核对的回答】"));
        assertThat(request.messages().get(1).content()).contains("【1】正文：他站在门口。", "【2】正文：她递给他一张纸。");
        assertThat(request.messages().get(3).role()).isEqualTo(LlmRole.ASSISTANT);
        assertThat(request.messages().get(3).content()).contains("【4】助手：也许是为了补课。");
        assertThat(review.apply("""
                {"正文":[2,1],"只写经过":true,"发言":[4]}
                """)).containsSubsequence("他站在门口", "她递给他一张纸", "没说原因", "我当时说过「也许是为了补课。」",
                "不能算你已经采纳").doesNotContain("【", "道谢", "还伞");
    }

    @Test
    void doesNotExplainMissingMotivesWhenTheAuthorOnlyWantsTheMatchingPassage() {
        String result = """
                {"正文":[1],"只写经过":true,"发言":[2]}
                """;
        for (String question : List.of("上次我们是怎么商量的？原文对应哪一段？", "上次我们定了哪些目的地，正文写到了吗？",
                "我们上次提过哪些说法？“你为什么来”这句话写进正文了吗？")) {
            var check = review(question, chapter("她在门厅等车。"), user("我想让她在门厅等车。"), assistant("好。"));
            assertThat(check.apply(result)).as(question).contains("正文里写的是「她在门厅等车。」", "你当时说过")
                    .doesNotContain("没说原因");
        }
        var motive = review("我们上次提过哪些用意，正文交代了吗？",
                chapter("她在门厅等车。"), user("我猜是为了避雨。"), assistant("好。"));
        assertThat(motive.apply(result)).contains("没说原因", "避雨");
    }

    @Test
    void aRetellingAndARejectionDoNotBecomeAFirstHandProposal() {
        String retold = "你上回说是躲债，我不同意。\n我定的是来借书。";
        var review = review(HISTORY, user(retold), assistant("收到。"));
        assertThat(review.apply("{\"发言\":[2,1]}")).isEqualTo("""
                你当时说过「你上回说是躲债，我不同意。」
                「我定的是来借书。」""");
    }

    @Test
    void textOutsideTheTranscriptAndTheCurrentQuestionNeverProvideNewSpeakers() {
        var review = review(HISTORY, chapter("明明是来道谢。"),
                item(StoryContextSourceType.USER_INPUT, LlmRole.USER, "我提过还书吗？"),
                item(StoryContextSourceType.CHAPTER_SUMMARY, LlmRole.ASSISTANT, "曾决定去苏州。"),
                item(StoryContextSourceType.TARGET_TEXT, LlmRole.ASSISTANT, "引用的旧回复。"),
                item(StoryContextSourceType.DECISION_SOURCE_MESSAGE, LlmRole.USER, "被转述的记录。"),
                assistant("缺失作者发言"), user("接下来呢？"),
                assistant("[不完整：作者已停止本次生成，不得据此确认共识或写入权威内容]\n未说完的理由。"));
        assertThat(review.request(4096).messages()).extracting(LlmMessage::content)
                .noneMatch(text -> text.contains("【1】") || text.contains("被转述") || text.contains("未说完")
                        || text.contains("苏州") || text.contains("缺失作者") || text.contains("还书吗"));
        assertThat(review.apply("{\"发言\":[]}")).contains("看不到此前的聊天").doesNotContain("道谢");
        rejects(review, "{\"发言\":[1]}");
    }

    @Test
    void distinguishesAnUnrelatedConversationFromNoConversation() {
        var review = review(HISTORY, user("门前有树。"), assistant("好。"));
        assertThat(review.apply("{\"发言\":[]}")).contains("没找到", "相关的原话").doesNotContain("看不到此前", "道谢");
        rejects(review, "{\"发言\":[2]}");
    }

    @Test
    void preservesAnAuthorsShortAnswerWithoutImplyingAssistantApproval() {
        var review = review(HISTORY, user("要不换一天？"), assistant("周五如何？"),
                user("好。"), assistant("收到了！"));
        assertThat(review.apply("{\"发言\":[2,3,4]}")).isEqualTo("我当时说过「周五如何？」\n你后来说「好。」");
    }

    @Test
    void onlyQuotesBothHalvesOfTheSameFrozenTurn() {
        var type = StoryContextSourceType.CONVERSATION_TURN;
        var review = review(HISTORY,
                new StoryContextItem(type, "4:5:user", null, null, "USER", "不完整", false, 1, 0, 1, 1, null),
                new StoryContextItem(type, "6:7:assistant", null, null, "ASSISTANT", "错配", false, 1, 0, 1, 1, null),
                new StoryContextItem(type, null, null, null, "USER", "无来源", false, 1, 0, 1, 1, null),
                new StoryContextItem(type, null, null, null, "ASSISTANT", "无来源", false, 1, 0, 1, 1, null),
                user("我想改到周日。"), assistant("行。"));
        assertThat(review.request(4096).messages()).extracting(LlmMessage::content)
                .noneMatch(text -> text.contains("不完整") || text.contains("错配") || text.contains("无来源"));
        assertThat(review.apply("{\"发言\":[1]}")).isEqualTo("你当时说过「我想改到周日。」");
    }

    @Test
    void quotedTargetsFollowTheirActualRolesEvenWhenTheTwoPeopleUsedTheSameWords() {
        var review = review(HISTORY, user("也许他是来送信的。"), assistant("也许他是来送信的。"));
        assertThat(review.apply("{\"发言\":[2,1]}")).containsSubsequence("你当时说过", "我后来说")
                .doesNotContain("已经采纳");
        assertThat(review.apply("{\"发言\":[2]}")).startsWith("我当时说过");
    }

    @Test
    void onlyAllowsRealIntegersInTheCorrectNamespaceAndRejectsFreeAnswers() {
        var review = review(MIXED, chapter("他关了门。"), user("你怎么看？"), assistant("可能是想避雨。"));
        for (String raw : List.of(
                "我先去查查。", "[]", "{}", "{\"正文\":[],\"发言\":[],\"只写经过\":true}",
                "{\"正文\":[2],\"发言\":[],\"只写经过\":false}",
                "{\"正文\":[],\"发言\":[1],\"只写经过\":false}",
                "{\"正文\":[],\"发言\":[],\"只写经过\":\"对\"}")) {
            rejects(review, raw);
        }
        assertThat(review.apply("{\"正文\":[],\"发言\":[3],\"只写经过\":false}"))
                .contains("没法确认", "我当时说过「可能是想避雨。」");
        var pure = review(HISTORY, user("你怎么看？"), assistant("可能是想避雨。"));
        for (String invalid : List.of("0", "-1", "3", "4294967297", "1.2", "null", "\"助手2\"", "{}")) {
            rejects(pure, "{\"发言\":[" + invalid + "]}");
        }
        rejects(pure, "{\"发言\":[1],\"作者\":\"我\"}");
        rejects(pure, "{\"发言\":[1],\"发言\":[2]}");
        rejects(pure, "{\"发言\":[1]} {}");
        assertThat(pure.retryInstructions()).contains("沿用原编号");
    }

    @Test
    void keepsConfirmedNotesSeparateFromProseAndSpeech() {
        String question = "我们上次聊过哪些人物？对照设定表、章节摘要和正文确认一下。";
        var setting = new StoryContextItem(StoryContextSourceType.SETTING_ENTRY, "7", null, null, "SYSTEM",
                "【当前有效的作品资料】苏云是灯光师。", false, 1, 0, 1, 1, null, StoryContextAuthorityStatus.CONFIRMED);
        var pending = new StoryContextItem(StoryContextSourceType.SETTING_ENTRY, "8", null, null, "SYSTEM",
                "苏云是导演。", false, 1, 0, 1, 1, null, StoryContextAuthorityStatus.PENDING);
        var evidence = List.of(new Evidence("章节摘要-3", 1, 3, 1, 1, null, null, "第3章第1版章节摘要：苏云去了剧院。"),
                new Evidence("已确认设定-4", 2, 3, 1, 1, null, null, "第3章第1版已确认设定：陶远是演员。"));
        var items = List.of(chapter("苏云挥了挥手。"), setting, pending, user("苏云呢？"), assistant("我猜她是制片。"));
        var check = new DiscussionRecallReview(snapshot(items), evidence, question, mapper);
        var messages = check.request(4096).messages();
        assertThat(messages).endsWith(new LlmMessage(LlmRole.USER, question));
        assertThat(messages).extracting(LlmMessage::content).noneMatch(text -> text.contains("导演"));
        assertThat(check.apply("""
                {"正文":[1],"资料":[2,3,4],"只写经过":false,"发言":[6]}
                """)).containsSubsequence("正文里写的是「苏云挥了挥手。」", "设定", "苏云是灯光师。",
                        "第3章第1版章节摘要", "陶远是演员", "我当时说过「我猜她是制片。」");
        rejects(check, "{\"正文\":[2],\"资料\":[],\"只写经过\":false,\"发言\":[]}");
        rejects(check, "{\"正文\":[],\"资料\":[1],\"只写经过\":false,\"发言\":[]}");
        rejects(check, "{\"正文\":[],\"资料\":[6],\"只写经过\":false,\"发言\":[]}");
        rejects(check, "{\"正文\":[],\"资料\":[],\"只写经过\":false,\"发言\":[3]}");
        var notes = new DiscussionRecallReview(snapshot(items), evidence,
                "我们上次聊过哪些人物？对照设定表确认一下。", mapper);
        assertThat(notes.apply("""
                {"正文":[],"资料":[2],"只写经过":false,"发言":[5]}
                """)).contains("苏云是灯光师。", "苏云呢？").doesNotContain("正文", "挥了挥手");
        rejects(notes, "{\"正文\":[],\"只写经过\":false,\"发言\":[5]}");
    }

    @Test
    void separatesPublishedResultsFromCardsCandidatesOrTentativeNotes() {
        var evidence = List.of(new Evidence("正文-8", 1, 8, 1, 1, 0, 4, "第8章第1版：画已经卖了。"),
                new Evidence("设定-9", 1, 8, 1, 1, 0, 4, "备用画册"));
        var items = List.of(item(StoryContextSourceType.PUBLISHED_PASSAGE, LlmRole.SYSTEM, "第1章第2版：他挂好了画。"),
                new StoryContextItem(StoryContextSourceType.CHAPTER_CONTENT, "7", null, null, "SYSTEM",
                        "未确认的稿子。", false, 1, 0, 1, 1, null, StoryContextAuthorityStatus.CANDIDATE),
                user("送给她？"), assistant("拍卖也行。"));
        var review = new DiscussionRecallReview(snapshot(items), evidence, MIXED, mapper);
        assertThat(review.apply("{\"正文\":[2],\"只写经过\":false,\"发言\":[4]}"))
                .contains("第8章第1版：画已经卖了。", "我当时说过「拍卖也行。」").doesNotContain("备用画册", "未确认的稿子");
        assertThat(review.request(4096).messages()).extracting(LlmMessage::content)
                .noneMatch(text -> text.contains("备用画册") || text.contains("未确认的稿子"));
        var pure = new DiscussionRecallReview(snapshot(items), evidence, HISTORY, mapper);
        assertThat(pure.apply("{\"发言\":[2]}")).startsWith("我当时说过");
    }

    @Test
    void rendersIdenticalBookTextOnceWithoutMergingVersionsOrSpeakers() {
        String line = "画已经卖了。";
        var evidence = List.of(new Evidence("正文-8", 1, 8, 2, 1, 0, 6, "第8章第2版：" + line),
                new Evidence("正文-9", 2, 9, 1, 1, 0, 6, "第9章第1版：画还没卖。"));
        var items = List.of(chapter(line), user(line), assistant(line));
        var check = new DiscussionRecallReview(snapshot(items), evidence, MIXED, mapper);
        assertThat(check.apply("{\"正文\":[2,1,3],\"只写经过\":false,\"发言\":[5,4]}"))
                .isEqualTo("""
                        正文里写的是「第8章第2版：画已经卖了。」
                        「第9章第1版：画还没卖。」

                        你当时说过「画已经卖了。」
                        我后来说「画已经卖了。」""");
        assertThat(check.apply("{\"正文\":[1],\"只写经过\":false,\"发言\":[]}"))
                .startsWith("正文里写的是「画已经卖了。」").doesNotContain("第8章");
    }

    @Test
    void keepsSelectedNumbersStableOnRetryAndRejectsOversizeSelection() {
        List<StoryContextItem> turns = new ArrayList<>();
        turns.add(user("正文待定。"));
        turns.add(assistant("一段很长的话。".repeat(500) + "\n风筝断了线。"));
        var review = new DiscussionRecallReview(snapshot(turns), List.of(), HISTORY, mapper);
        var initial = review.request(4096);
        turns.clear();
        rejects(review, "{\"发言\":[2]}");
        assertThat(review.request(4096)).isEqualTo(initial);
        assertThat(review.apply("{\"发言\":[3]}")).contains("风筝断了线").doesNotContain("很长的话");
    }

    private void rejects(DiscussionRecallReview review, String raw) {
        assertThatThrownBy(() -> review.apply(raw)).isInstanceOf(StructuredOutputException.class);
    }

    private DiscussionRecallReview review(String question, StoryContextItem... items) {
        return new DiscussionRecallReview(snapshot(List.of(items)), List.of(), question, mapper);
    }

    private StoryContextSnapshot snapshot(List<StoryContextItem> items) {
        return new StoryContextSnapshot(1L, "chapter", 1L, 2L, 3L, StoryContextProfile.CHAPTER_DISCUSSION,
                2, 1, 65536, 1536, 40000, 100, "hash", items, List.of(), null);
    }

    private StoryContextItem chapter(String text) {
        return item(StoryContextSourceType.CHAPTER_CONTENT, LlmRole.SYSTEM, text);
    }

    private StoryContextItem user(String text) {
        return new StoryContextItem(StoryContextSourceType.CONVERSATION_TURN, "frozen-turn-0:user", null, null,
                "USER", text, false, 1, 0, 1, 1, null);
    }

    private StoryContextItem assistant(String text) {
        return new StoryContextItem(StoryContextSourceType.CONVERSATION_TURN, "frozen-turn-0:assistant", null, null,
                "ASSISTANT", text, false, 1, 0, 1, 1, null);
    }

    private StoryContextItem item(StoryContextSourceType type, LlmRole role, String content) {
        return new StoryContextItem(type, null, null, null, role.name(), content, false, 1, 0, 1, 1, null);
    }
}
