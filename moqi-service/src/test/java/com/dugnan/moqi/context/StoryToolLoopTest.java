package com.dugnan.moqi.context;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.dugnan.moqi.context.StoryToolJournal.Stage;
import com.dugnan.moqi.context.entity.StoryContextSnapshotEntity;
import com.dugnan.moqi.context.mapper.StoryContextSnapshotMapper;
import com.dugnan.moqi.llm.LlmCallContext;
import com.dugnan.moqi.llm.LlmExecutionConfig;
import com.dugnan.moqi.llm.LlmExecutionConfigDescriptor;
import com.dugnan.moqi.llm.LlmMessage;
import com.dugnan.moqi.llm.LlmProvider;
import com.dugnan.moqi.llm.LlmProviderCapabilities;
import com.dugnan.moqi.llm.LlmProviderError;
import com.dugnan.moqi.llm.LlmProviderFactory;
import com.dugnan.moqi.llm.LlmProviderRuntimeConfig;
import com.dugnan.moqi.llm.LlmRequest;
import com.dugnan.moqi.llm.LlmResponseMetadata;
import com.dugnan.moqi.llm.LlmRole;
import com.dugnan.moqi.llm.LlmStreamCall;
import com.dugnan.moqi.llm.LlmStreamEvent;
import com.dugnan.moqi.llm.LlmStreamResult;
import com.dugnan.moqi.llm.LlmStreamStatus;
import com.dugnan.moqi.llm.LlmToolCall;
import com.dugnan.moqi.release.mapper.StoryToolMapper;
import com.dugnan.moqi.release.mapper.StoryToolMapper.Scope;
import com.dugnan.moqi.release.mapper.StoryToolMapper.Source;

/**
 * @author dgn
 * @date 2026-12-13
 * @description 以真实快照编解码验证工具总额度、补查历史、取消回退和跨阶段复用。
 */
class StoryToolLoopTest {

    private static final String KEY = StoryToolJournal.discussion(100L, 15L);
    private static final Scope SCOPE = new Scope(2, 5, 61, 17);
    private static final List<LlmMessage> INPUT = List.of(new LlmMessage(LlmRole.USER, "他是哪儿人？"));
    private final StoryContextSnapshotMapper snapshots = mock(StoryContextSnapshotMapper.class);
    private final StoryToolMapper sources = mock(StoryToolMapper.class);
    private final PublishedPassageRetriever passages = mock(PublishedPassageRetriever.class);
    private final LlmProviderFactory providers = mock(LlmProviderFactory.class);
    private final LlmProvider provider = mock(LlmProvider.class);
    private final List<StoryContextSnapshotEntity> rows = new ArrayList<>();
    private final List<LlmRequest> requests = new ArrayList<>();
    private final List<List<LlmToolCall>> responses = new ArrayList<>();
    private final ObjectMapper json = new ObjectMapper();
    private final StoryToolJournal journal = new StoryToolJournal(snapshots, sources, json, true);
    private final StoryToolLoop loop = new StoryToolLoop(journal, new StoryQueryTools(sources, passages, json),
            providers, new ConservativeTokenEstimator());
    private boolean canceled;

    @BeforeEach
    void prepare() {
        when(snapshots.insert(any(StoryContextSnapshotEntity.class))).thenAnswer(invocation -> {
            rows.add(invocation.getArgument(0));
            return 1;
        });
        when(snapshots.selectList(any())).thenAnswer(invocation -> List.copyOf(rows));
        when(sources.current(2, 5)).thenReturn(SCOPE);
        when(sources.cards(SCOPE, "周岚")).thenReturn(List.of(new Source(19, 3, 2, 24, 1, "周岚来自昆明")));
        when(providers.create(any())).thenReturn(provider);
        when(provider.capabilities()).thenReturn(new LlmProviderCapabilities(true, true, true, 12000, 2048));
        when(providers.createObserved(any(), any())).thenReturn(provider);
        when(provider.stream(any(), any())).thenAnswer(invocation -> {
            requests.add(invocation.getArgument(0));
            Consumer<LlmStreamEvent> sink = invocation.getArgument(1);
            sink.accept(new LlmStreamEvent.TextDelta("查证内部文字不能当成答复"));
            List<LlmToolCall> calls = responses.get(requests.size() - 1);
            if (!calls.isEmpty()) {
                sink.accept(new LlmStreamEvent.ToolCalls(calls));
            }
            LlmStreamCall handle = mock(LlmStreamCall.class);
            var metadata = new LlmResponseMetadata("deepseek", "model", calls.isEmpty() ? "stop" : "tool_calls",
                    100, 8, 108, "request", (long) requests.size());
            when(handle.await()).thenReturn(new LlmStreamResult(LlmStreamStatus.COMPLETED, metadata, null));
            return handle;
        });
    }

    @Test
    void rephrasesAnEmptyQueryAndReplaysTheExactSourcesWithoutAnotherModelOrDatabaseLookup() {
        bind();
        responses.add(List.of(card("first", "小周")));
        responses.add(List.of(card("next", "周岚")));
        var found = loop.lookup(job(Stage.DISCUSSION), INPUT);
        assertThat(found.evidence()).singleElement().satisfies(item -> {
            assertThat(item.text()).contains("周岚来自昆明");
            assertThat(item.sourceVersion()).isEqualTo(3);
        });
        assertThat(requests).hasSize(2);
        assertThat(requests.get(1).messages()).extracting(LlmMessage::role).containsExactly(
                LlmRole.SYSTEM, LlmRole.USER, LlmRole.ASSISTANT, LlmRole.TOOL);
        assertThat(requests.get(1).messages().get(3).toolCallId()).isEqualTo("first");
        assertThat(requests.get(1).options().thinkingEnabled()).isFalse();
        assertThat(requests.get(1).streamTimeout().toMillis()).isBetween(1L, 12000L);
        when(sources.current(2, 5)).thenReturn(new Scope(2, 5, 77, 17));
        assertThat(loop.lookup(job(Stage.DISCUSSION), INPUT)).isEqualTo(found);
        assertThat(loop.lookup(job(Stage.CHECK), INPUT).evidence()).isEqualTo(found.evidence());
        assertThat(requests).hasSize(2);
        verify(sources).cards(SCOPE, "周岚");
        assertThat(rows).hasSize(5);
        assertThat(rows.get(4).getSnapshotJson()).contains("昆明", "modelCallId", "sourceVersion")
                .doesNotContain("查证内部文字", "reasoning_content");
    }

    @Test
    void evidenceForOneQuestionDoesNotCoverASecondEventOrAnotherPointInTime() {
        StoryContextSnapshot snapshot = snapshot(List.of(
                item(StoryContextSourceType.PUBLISHED_PASSAGE, "SYSTEM", "第3章第2版：陈遇把旧相机交给宋遥。"),
                item(StoryContextSourceType.PUBLISHED_PASSAGE, "SYSTEM", "第5章第1版：宋遥在巷口替陈遇撑伞。")));
        String given = "陈遇把旧相机交给谁了？";
        assertThat(loop.discussionContext(snapshot, given, null, List.of())).isEmpty();
        assertThat(loop.discussionContext(snapshot, given + "后来寄到了哪里？", null, List.of())).isNotEmpty();
        assertThat(loop.discussionContext(snapshot, "陈遇把旧相机交给谁了，现在保存在哪里？", null, List.of()))
                .isNotEmpty();
        assertThat(loop.discussionContext(snapshot, given + "谁在巷口撑伞？", null, List.of())).isEmpty();
    }

    @Test
    void requestsForAnExplanationOrCitationDoNotInventASecondMissingEvent() {
        var snapshot = snapshot(List.of(item(StoryContextSourceType.PUBLISHED_PASSAGE, "SYSTEM",
                "第3章第2版：陈遇把旧相机交给宋遥。")));
        String question = "陈遇把旧相机交给谁？";
        for (String suffix : List.of("请指出前文。", "给我一个前文依据。", "为什么？", "请给出处。")) {
            assertThat(loop.discussionContext(snapshot, question + suffix, null, List.of()))
                    .as(suffix).isEmpty();
        }
        for (String followUp : List.of("请指出前文。", "陈遇把旧相机交给谁？为什么失约？",
                "机场见过谁？请给出处。", question + "请重新查原文。")) {
            assertThat(loop.discussionContext(snapshot, followUp, null, List.of()))
                    .as(followUp).isNotEmpty();
        }
    }

    @Test
    void checksNewClaimsButNotAnAttributionOrAnExplicitlyUnresolvedQuestion() {
        var snapshot = snapshot(List.of(item(StoryContextSourceType.PUBLISHED_PASSAGE, "SYSTEM",
                "第3章第2版：陈遇把旧相机交给宋遥。")));
        String question = "陈遇把旧相机交给谁了？现在还在吗？";
        String draft = "陈遇把旧相机给了宋遥。这出自第3章第2版。现在还在不在，现有资料无法确定。";
        assertThat(loop.discussionContext(snapshot, question, draft, List.of())).isEmpty();
        String caveat = "陈遇把旧相机给了宋遥。这是第3章第2版里写定的。"
                + "至于还剩多少，正文没交代，不能确定。";
        assertThat(loop.discussionContext(snapshot, question, caveat, List.of())).isEmpty();
        String quote = "陈遇把旧相机交给宋遥。";
        assertThat(loop.discussionContext(snapshot, question, quote + "这是第3章第2版里的原句。", List.of()))
                .isEmpty();
        assertThat(loop.discussionContext(snapshot, question, quote + "出自第3章。", List.of())).isEmpty();
        assertThat(loop.discussionContext(snapshot, question, quote + "出自第3章第1版。", List.of()))
                .isNotEmpty();
        assertThat(loop.discussionContext(snapshot, question, "第9章第1版：" + quote, List.of())).isNotEmpty();
        assertThat(loop.discussionContext(snapshot, question, quote + "第3章第2版的原话是她飞往南宁。", List.of()))
                .isNotEmpty();
        assertThat(loop.discussionContext(snapshot, question, "【她举家迁往松江】", List.of())).isNotEmpty();
        assertThat(loop.discussionContext(snapshot, question, draft + "她举家迁往松江。", List.of()))
                .isNotEmpty();
        assertThat(loop.discussionContext(snapshot, question, "没有写明原因。她举家迁往松江。", List.of()))
                .isNotEmpty();
        assertThat(loop.discussionContext(snapshot, question, "现在已经转卖，价钱没写。", List.of()))
                .isNotEmpty();
        assertThat(loop.discussionContext(snapshot, question, "第3章第2版：陈遇来自南宁。", List.of()))
                .isNotEmpty();
    }

    @Test
    void aRestatementCanReuseOnlyThePassageActuallyQuotedInTheDraft() {
        String original = "许宁把剩下的三颗橘子装给程澄。";
        var snapshot = snapshot(List.of(item(StoryContextSourceType.PUBLISHED_PASSAGE, "SYSTEM",
                "第3章第2版：" + original)));
        String question = "许宁装了什么，后来还剩多少？";
        String restated = "装的是橘子，当时剩三颗橘子，具体现在还剩多少没有写。";
        assertThat(loop.discussionContext(snapshot, question, original + restated, List.of())).isEmpty();
        assertThat(loop.discussionContext(snapshot, question, restated, List.of())).isNotEmpty();
        for (String change : List.of("给的是陈澄。", "当时剩四颗。", "现在剩三颗。", "她住在南宁。")) {
            assertThat(loop.discussionContext(snapshot, question, original + change, List.of()))
                    .as(change).isNotEmpty();
        }
    }

    @Test
    void checksOnlyNewDetailsWhenTheAnswerQuotesAnExistingSourceAndDefersWhatIsUnknown() {
        String original = "临走前，许宁把剩下的三颗橘子装给程澄。";
        var snapshot = snapshot(List.of(item(StoryContextSourceType.PUBLISHED_PASSAGE, "SYSTEM",
                "第3章第2版：" + original)));
        String question = "许宁给了程澄什么？现在还剩多少？";
        for (String answer : List.of("当时是三颗，后来有没有再动过没有交代，现在还剩多少无法确定。",
                "只有“三颗”这个数量，之后没有交代还剩多少，无法确定。",
                "只能确定到当时那三颗，现在还剩多少，没有交代，无法确定。")) {
            assertThat(loop.discussionContext(snapshot, question, "第3章第2版写的是，" + original + answer, List.of()))
                    .as(answer).isEmpty();
        }
        for (String risk : List.of("现在是三颗。", "后来转赠给张蓓，数量不清楚。", "当时是四颗，余量未知。",
                "后来把水果送人了。", "出自第3章第1版。", "只知道她住南宁。")) {
            assertThat(loop.discussionContext(snapshot, question, original + risk, List.of()))
                    .as(risk).isNotEmpty();
        }
    }

    @Test
    void aQuotedReplyCanRepeatTheRequestedFieldsButCannotInventAnotherRecipient() {
        var snapshot = snapshot(List.of(item(StoryContextSourceType.PUBLISHED_PASSAGE, "SYSTEM",
                "第4章第3版：陈遇把包裹寄给宋遥。宋遥回信说：已签收。")));
        String question = "查包裹的收件人和当时能确认的回复。";
        String citation = "第4章第3版原文：“陈遇把包裹寄给宋遥。宋遥回信说：已签收。”";
        String reply = "收件人是宋遥，当时能确认的回复就是“已签收”。";
        assertThat(loop.discussionContext(snapshot, question, citation + reply, List.of())).isEmpty();
        for (String change : List.of("收件人是顾南。", "收件人是宋遥，后来去了海口。",
                "收件人是宋遥，地址是长街。", "发件人的老家是宋遥。", "陈遇把包裹寄给宋遥，地址是长街。",
                "宋遥回信说已签收，还飞去了南宁。", "收件人是宋遥，也已经签了合同。")) {
            assertThat(loop.discussionContext(snapshot, question, citation + change, List.of()))
                    .as(change).isNotEmpty();
        }
        assertThat(loop.discussionContext(snapshot, question, citation.replace("第3版", "第1版"), List.of()))
                .isNotEmpty();
    }

    @Test
    void reusesOnlyQuotedClausesAndFieldsWithTheSameVersion() {
        var snapshot = snapshot(List.of(item(StoryContextSourceType.PUBLISHED_PASSAGE, "SYSTEM",
                "第4章第3版：快递员敲门时，陈遇把两份图纸交给宋遥。宋遥回信说：收到了。")));
        String question = "陈遇给了谁多少图纸？能确认的回复和现在的余量呢？";
        String note = "陈遇把两份图纸交给宋遥，宋遥回信说：收到了。当时是两份。";
        String field = "能确认的回复只有“收到了”这一句，出处是第4章第3版。";
        for (String answer : List.of(note, "陈遇把两份图纸交给宋遥。只知道当时那两份。",
                "到第4章第3版，" + note, note + "（第4章第3版）",
                field, "陈遇交给宋遥两份图纸。现在还剩多少，文中没交代，无法确定。")) {
            assertThat(loop.discussionContext(snapshot, question, answer, List.of())).as(answer).isEmpty();
        }
        for (String change : List.of(field.replace("第3版", "第2版"), field.replace("收到了", "已销毁"),
                "到第4章第2版，" + note, note + "（第4章第2版）",
                field.replace("能确认的回复", "签收密码"), note + "现在是两份。", note + "后来送给了张蓓。",
                "陈遇把两份图纸交给宋遥，随后迁居南宁。", "只知道当时那两份。")) {
            assertThat(loop.discussionContext(snapshot, question, change, List.of())).as(change).isNotEmpty();
        }
    }

    @Test
    void skipsUnrelatedTurnsForStandaloneLookupsButKeepsContextForIndirectQuestions() {
        var snapshot = snapshot(List.of(
                item(StoryContextSourceType.CONVERSATION_TURN, "USER", "再解释一下人物的犹豫。"),
                item(StoryContextSourceType.CONVERSATION_TURN, "ASSISTANT", "也许打算推迟会议。")));
        String question = "查包裹的收件人和当时能确认的回复。";
        var request = loop.discussionContext(snapshot, question, "收件人是顾南。", List.of());
        assertThat(request).extracting(LlmMessage::role).containsExactly(LlmRole.USER, LlmRole.ASSISTANT,
                LlmRole.USER);
        assertThat(request).extracting(LlmMessage::content).noneMatch(text -> text.contains("推迟会议"));
        assertThat(loop.discussionContext(snapshot, "截至这里，站台长椅下那个包裹的颜色和标签写过吗？", null, List.of()))
                .extracting(LlmMessage::role).containsExactly(LlmRole.USER);
        assertThat(loop.discussionContext(snapshot, "刚才那个解释，有原句可以证明吗？", null, List.of()))
                .extracting(LlmMessage::role).containsExactly(LlmRole.USER, LlmRole.ASSISTANT, LlmRole.USER);
        assertThat(loop.discussionContext(snapshot, "那他最后去了吗？", null, List.of()))
                .extracting(LlmMessage::role).containsExactly(LlmRole.USER, LlmRole.ASSISTANT, LlmRole.USER);
    }

    @Test
    void onePassageMissLeavesRoomForAnIndependentCheckAndNoClaimNeedsNoMoreSearch() {
        bind();
        String question = "截至这里，站台长椅下那个包裹的颜色和标签写过吗？";
        var snapshot = snapshot(List.of(
                item(StoryContextSourceType.CONVERSATION_TURN, "USER", "你有什么猜测？"),
                item(StoryContextSourceType.CONVERSATION_TURN, "ASSISTANT", "可能是想推迟会议。")));
        var search = new LlmToolCall("first", StoryQueryTools.SEARCH, "{\"query\":\"站台 长椅 包裹 颜色 标签\"}");
        responses.add(List.of(search));
        responses.add(List.of(card("next", "周岚")));
        var initial = loop.lookup(job(Stage.DISCUSSION),
                loop.discussionContext(snapshot, question, null, List.of()));
        assertThat(initial.searchedWithoutMatch()).isTrue();
        assertThat(requests).hasSize(1);
        String unsure = "从现有内容，无法确认站台长椅下那个包裹的颜色和标签，也无法判断前文是否写过。";
        assertThat(loop.discussionContext(snapshot, question, unsure, List.of())).isEmpty();
        String changed = unsure + "周岚来自昆明。";
        var check = loop.discussionContext(snapshot, question, changed, List.of());
        assertThat(loop.lookup(job(Stage.CHECK), check).evidence()).hasSize(1);
        assertThat(requests).hasSize(2);
    }

    @Test
    void richSourceMatchesSaveAnExtraCallButOnlyTheCheckerCanSeeItsOwnLaterFindings() {
        bind();
        StoryContextSnapshot snapshot = snapshot(List.of(
                item(StoryContextSourceType.PUBLISHED_PASSAGE, "SYSTEM", "第3章第2版：周岚请他暂住客房。"),
                item(StoryContextSourceType.CONVERSATION_TURN, "USER", "这里说的是周岚。"),
                item(StoryContextSourceType.CONVERSATION_TURN, "ASSISTANT", "他说自己是昆明人。")));
        String author = "他请对方住客房了吗？";
        var initial = loop.discussionContext(snapshot, author, null, List.of());
        assertThat(initial).isEmpty();
        var generation = loop.lookup(job(Stage.DISCUSSION), initial);
        verifyNoInteractions(providers);
        assertThat(loop.discussionContext(snapshot, "请再查一次，他请对方住客房了吗？", null, List.of()))
                .isNotEmpty();
        String candidate = "周岚请他暂住客房。周岚来自昆明。";
        var review = loop.discussionContext(snapshot, author, candidate, List.of());
        assertThat(review).extracting(LlmMessage::role).containsExactly(LlmRole.SYSTEM, LlmRole.USER,
                LlmRole.ASSISTANT, LlmRole.USER, LlmRole.ASSISTANT, LlmRole.USER);
        assertThat(review.get(4).content()).isEqualTo(candidate);
        responses.add(List.of(card("independent", "周岚")));
        var checked = loop.lookup(job(Stage.CHECK), review);
        assertThat(checked.evidence()).hasSize(1);
        assertThat(checked.fingerprint()).isNotEqualTo(generation.fingerprint());
        assertThat(loop.lookup(job(Stage.DISCUSSION), INPUT)).isEqualTo(generation);
        assertThat(loop.lookup(job(Stage.CHECK), List.of())).isEqualTo(checked);
        verify(provider).stream(any(), any());
    }

    @Test
    void excludesOnlyAnIdenticalAlreadyQuotedPassageFromTheModelRequest() {
        String text = "第1章第2版：河边停着一辆自行车。";
        var original = new StoryContextItem(StoryContextSourceType.PUBLISHED_PASSAGE, "100:1", "2", null,
                "SYSTEM", "【已发布正文节选】" + text, false, 1, 1, 20, 20, "test");
        var same = new StoryToolJournal.Evidence("正文-100:1", 100, 1, 2, 2, 1, 12, text);
        var other = new StoryToolJournal.Evidence("正文-100:20", 100, 1, 2, 2, 20, 31, text);
        var result = new StoryToolLoop.Result("hash", List.of(same, other));
        assertThat(result.excludingQuoted(snapshot(List.of(original))).evidence()).containsExactly(other);
        assertThat(result.evidence()).containsExactly(same, other);
    }

    @Test
    void boundsPlannerInputAndDoesNotTreatHistoryOrUnconfirmedSettingsAsEvidence() {
        var snapshot = snapshot(List.of(
                item(StoryContextSourceType.SETTING_ENTRY, "SYSTEM", "周岚出生在昆明。"),
                item(StoryContextSourceType.CONVERSATION_TURN, "USER", "人物资料"),
                item(StoryContextSourceType.CONVERSATION_TURN, "ASSISTANT", "周岚出生在昆明。")));
        var request = loop.discussionContext(snapshot, "周岚出生在哪里？" + "甲".repeat(4000) + "请核实。", null, List.of());
        assertThat(request).extracting(LlmMessage::role).containsExactly(LlmRole.USER, LlmRole.ASSISTANT, LlmRole.USER);
        assertThat(request.get(2).content()).startsWith("周岚出生").endsWith("请核实。").hasSizeLessThanOrEqualTo(1400);
        assertThat(loop.evaluationContext("开头" + "丙".repeat(6000) + "结尾").get(1).content())
                .startsWith("开头").endsWith("结尾").hasSizeLessThanOrEqualTo(5200);
        assertThat(loop.evaluationContext("")).isEmpty();
    }

    private StoryContextItem item(StoryContextSourceType type, String role, String text) {
        return new StoryContextItem(type, "src", "1", null, role, text, false, 1, 1, 10, 10, "qa");
    }

    private StoryContextSnapshot snapshot(List<StoryContextItem> items) {
        return new StoryContextSnapshot(100L, "test", 2L, 5L, 3L, StoryContextProfile.CHAPTER_DISCUSSION,
                3, 1, 32000, 2000, 30000, 200, "test-hash", items, List.of(), null);
    }

    @Test
    void onlyActualEmptySearchesInformTheReplyAndSurviveReplay() {
        bind();
        responses.add(List.of(card("one", "顾南")));
        responses.add(List.of());
        var result = loop.lookup(job(Stage.DISCUSSION), INPUT);
        assertThat(result.searchedWithoutMatch()).isTrue();
        assertThat(result.excludingQuoted(snapshot(List.of())).searchedWithoutMatch()).isTrue();
        assertThat(loop.lookup(job(Stage.DISCUSSION), INPUT)).isEqualTo(result);
        assertThat(requests).hasSize(2);
    }

    @Test
    void incompleteSecondAttemptCannotBeReportedAsAnEmptySearch() {
        bind();
        responses.add(List.of(card("first", "顾南")));
        responses.add(List.of());
        assertThat(loop.lookup(job(Stage.DISCUSSION), INPUT).searchedWithoutMatch()).isTrue();
        rows.remove(rows.size() - 1);
        assertThat(loop.lookup(job(Stage.DISCUSSION), INPUT).searchedWithoutMatch()).isFalse();
        verify(provider, times(2)).stream(any(), any());
    }

    @Test
    void reviewerCanIndependentlySupplementMissingFactsWithoutContaminatingTheFirstStage() {
        bind();
        responses.add(List.of());
        responses.add(List.of(card("independent", "周岚")));
        var draft = loop.lookup(job(Stage.DISCUSSION), INPUT);
        assertThat(draft.evidence()).isEmpty();
        assertThat(draft.searchedWithoutMatch()).isFalse();
        var checked = loop.lookup(job(Stage.CHECK), INPUT);
        assertThat(checked.evidence()).hasSize(1);
        assertThat(loop.lookup(job(Stage.DISCUSSION), INPUT)).isEqualTo(draft);
        assertThat(loop.lookup(job(Stage.CHECK), INPUT)).isEqualTo(checked);
        assertThat(requests).hasSize(2);
    }

    @Test
    void rejectsExcessParallelCallsAndDoesNotResetBudgetForReview() {
        bind();
        responses.add(List.of(card("a", "周岚"), card("b", "周岚"), card("c", "另一人")));
        var result = loop.lookup(job(Stage.DISCUSSION), INPUT);
        assertThat(result.evidence()).hasSize(1);
        assertThat(loop.lookup(job(Stage.CHECK), INPUT).evidence()).hasSize(1);
        assertThat(requests).hasSize(1);
        verify(sources, times(1)).cards(any(), anyString());
        assertThat(rows.get(2).getSnapshotJson()).contains("duplicate", "stopped");
    }

    @Test
    void switchingOffNewQueriesKeepsPreviouslyFrozenEvidenceReadable() {
        bind();
        responses.add(List.of(card("source", "周岚")));
        var original = loop.lookup(job(Stage.DISCUSSION), INPUT);
        var disabled = new StoryToolJournal(snapshots, sources, json, false);
        var replay = new StoryToolLoop(disabled, new StoryQueryTools(sources, passages, json),
                providers, new ConservativeTokenEstimator());
        disabled.bind(KEY, 2L, 5L, 64L, "unused");
        assertThat(replay.lookup(job(Stage.DISCUSSION), INPUT)).isEqualTo(original);
        assertThat(replay.lookup(job(Stage.CHECK), INPUT)).isEqualTo(original);
        verify(provider).stream(any(), any());
        assertThat(rows).hasSize(3);
    }

    @Test
    void willNotIssueCallsForHistoricalUnboundOrUnsupportedTasks() {
        assertThat(loop.lookup(job(Stage.CHECK), INPUT).evidence()).isEmpty();
        verifyNoInteractions(providers);
        when(sources.current(2, 5)).thenReturn(null);
        bind();
        assertThat(rows).isEmpty();
        when(sources.current(2, 5)).thenReturn(SCOPE);
        bind();
        when(provider.capabilities()).thenReturn(new LlmProviderCapabilities(true, true, false, 9999, 2048));
        assertThat(loop.lookup(job(Stage.CHECK), INPUT).evidence()).isEmpty();
        verify(providers, never()).createObserved(any(), any());
    }

    @Test
    void retriesDoNotRepeatInFlightOrTimedOutWork() {
        bind();
        LlmStreamCall pending = mock(LlmStreamCall.class);
        when(pending.await()).thenReturn(new LlmStreamResult(LlmStreamStatus.FAILED, null, LlmProviderError.TIMEOUT));
        org.mockito.Mockito.doReturn(pending).when(provider).stream(any(), any());
        assertThat(loop.lookup(job(Stage.CHECK), INPUT).evidence()).isEmpty();
        assertThat(rows.get(2).getSnapshotJson()).contains("TIMEOUT");
        assertThat(loop.lookup(job(Stage.CHECK), INPUT).searchedWithoutMatch()).isFalse();
        assertThat(loop.lookup(job(Stage.CHECK), INPUT).evidence()).isEmpty();
        rows.remove(2);
        assertThat(loop.lookup(job(Stage.CHECK), INPUT).evidence()).isEmpty();
        verify(provider).stream(any(), any());
    }

    @Test
    void stopsBeforeDispatchOnCancellationAndRejectsTamperedSnapshots() {
        bind();
        canceled = true;
        assertThat(loop.lookup(job(Stage.CHECK), INPUT).evidence()).isEmpty();
        verifyNoInteractions(providers);
        rows.get(0).setSnapshotJson(rows.get(0).getSnapshotJson().replace("\"releaseId\":61", "\"releaseId\":62"));
        assertThatThrownBy(() -> loop.lookup(job(Stage.CHECK), INPUT)).isInstanceOf(IllegalStateException.class);
    }

    private void bind() {
        journal.bind(KEY, 2L, 5L, 63L, "test-hash");
    }

    private LlmToolCall card(String id, String name) {
        return new LlmToolCall(id, StoryQueryTools.CARD, "{\"name\":\"" + name + "\"}");
    }

    private StoryToolLoop.Job job(Stage stage) {
        var config = new LlmExecutionConfig(new LlmProviderRuntimeConfig("deepseek", "local", "dummy", "model"),
                new LlmExecutionConfigDescriptor("deepseek", "model", 7, 1));
        var owner = LlmCallContext.builder("conversation_reply", "lookup").workId(2L).chapterId(5L)
                .conversationId(3L).aiTaskId(63L).build();
        return new StoryToolLoop.Job(KEY, stage, config, owner, ignored -> { }, ignored -> { }, () -> canceled);
    }
}
