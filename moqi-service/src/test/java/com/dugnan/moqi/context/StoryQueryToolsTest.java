package com.dugnan.moqi.context;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.List;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.QueryTimeoutException;

import com.dugnan.moqi.context.PublishedPassageRecall.Passage;
import com.dugnan.moqi.llm.LlmCallContext;
import com.dugnan.moqi.llm.LlmToolCall;
import com.dugnan.moqi.release.mapper.StoryToolMapper;
import com.dugnan.moqi.release.mapper.StoryToolMapper.Scope;
import com.dugnan.moqi.release.mapper.StoryToolMapper.Source;

/**
 * @author dgn
 * @date 2026-12-13
 * @description 校验模型传入的作用域、非法参数和时点外的证据都不能进入后续请求。
 */
class StoryQueryToolsTest {

    private static final Scope SCOPE = new Scope(8, 18, 34, 7);
    private static final Duration TIMEOUT = Duration.ofSeconds(1);
    private final StoryToolMapper mapper = mock(StoryToolMapper.class);
    private final PublishedPassageRetriever passages = mock(PublishedPassageRetriever.class);
    private final StoryQueryTools tools = new StoryQueryTools(mapper, passages, new ObjectMapper());
    private final LlmCallContext context = LlmCallContext.builder("conversation_reply", "lookup").build();

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"query\":\"前文\",\"workId\":9}", "{\"query\":\"前文\",\"releaseId\":33}",
            "{\"query\":\"前文\",\"maxChapterNo\":100}", "{\"query\":\"前文\",\"revisionId\":1}",
            "{\"query\":true}", "{\"query\":\"\"}", "{\"query\":\"第一句\",\"query\":\"另一句\"}",
            "{\"query\":\"前文\"}{}", "null", "[]", "{\"query\":\"前文\""
    })
    void refusesOutOfScopeOrMalformedArgumentsBeforeDispatch(String arguments) {
        var step = invoke(StoryQueryTools.SEARCH, arguments);
        assertThat(step.status()).isIn("denied", "malformed");
        assertThat(step.evidence()).isEmpty();
        verifyNoInteractions(mapper, passages);
    }

    @Test
    void summaryCannotRaiseCutoffAndThereAreNoWriteCapabilities() {
        assertThat(StoryQueryTools.DEFINITIONS).hasSize(4);
        for (String value : List.of("0", "-1", "8", "3.2", "\"2\"", "4294967297")) {
            assertThat(invoke(StoryQueryTools.SUMMARY, "{\"chapter\":" + value + "}").status()).isEqualTo("denied");
        }
        assertThat(invoke("publish_chapter", "{}").status()).isEqualTo("denied");
        assertThat(invoke(StoryQueryTools.OPEN, "{\"scope\":{}}").status()).isEqualTo("denied");
        verifyNoInteractions(mapper, passages);
    }

    @Test
    void retainsOnlyExactReleaseAndStoryTimeWithTheSourceRange() {
        when(mapper.current(8, 18)).thenReturn(SCOPE);
        when(passages.lookup(eq(SCOPE), eq("闹钟"), eq(context), any())).thenReturn(List.of(
                hit(9, 34, 1, "其他作品"), hit(8, 33, 7, "旧稿敲门"), hit(8, 34, 8, "未来章"),
                hit(8, 34, 7, "自己的闹钟")));
        var step = invoke(StoryQueryTools.SEARCH, "{\"query\":\"闹钟\"}");
        assertThat(step.result()).isEqualTo("第7章第2版：自己的闹钟");
        assertThat(step.evidence()).singleElement().satisfies(item -> {
            assertThat(item.revisionId()).isEqualTo(101L);
            assertThat(item.startOffset()).isEqualTo(4);
            assertThat(item.endOffset()).isEqualTo(9);
        });
    }

    @Test
    void doesNotPresentNameOnlyMatchesAsProofOfAnUnrelatedFact() {
        when(mapper.current(8, 18)).thenReturn(SCOPE);
        when(passages.lookup(eq(SCOPE), eq("顾南 出身 家乡"), eq(context), any()))
                .thenReturn(List.of(hit(8, 34, 5, "顾南开了窗。"), hit(8, 34, 6, "顾南堆了个雪人。")))
                .thenReturn(List.of(hit(8, 34, 2, "顾南指了指家乡所在。"), hit(8, 34, 5, "顾南开了窗。")));
        String args = "{\"query\":\"顾南 出身 家乡\"}";
        assertThat(invoke(StoryQueryTools.SEARCH, args).status()).isEqualTo("empty");
        assertThat(invoke(StoryQueryTools.SEARCH, args).result()).contains("家乡所在").doesNotContain("开了窗");
    }

    @Test
    void omitsSharedNameNoiseWithoutDroppingASecondDistinctEvent() {
        when(mapper.current(8, 18)).thenReturn(SCOPE);
        when(passages.lookup(eq(SCOPE), eq("李琪 顾南 借书 归还"), eq(context), any()))
                .thenReturn(List.of(hit(8, 34, 1, "李琪给顾南打了个招呼。"),
                        hit(8, 34, 2, "李琪来找顾南借书。"), hit(8, 34, 5, "顾南收到了归还的书。")));
        var step = invoke(StoryQueryTools.SEARCH, "{\"query\":\"李琪 顾南 借书 归还\"}");
        assertThat(step.result()).contains("借书", "归还").doesNotContain("打了个招呼");
    }

    @Test
    void discardsResultsWhenReleaseOrChapterChangesAndHandlesDatabaseTimeout() {
        when(mapper.current(8, 18)).thenReturn(SCOPE, new Scope(8, 18, 35, 7), new Scope(8, 18, 34, 6))
                .thenThrow(new QueryTimeoutException("driver details"));
        when(mapper.cards(SCOPE, "周岚")).thenReturn(List.of(new Source(2, 0, 3, 51, 1, "昆明")));
        String args = "{\"name\":\"周岚\"}";
        assertThat(invoke(StoryQueryTools.CARD, args).result()).doesNotContain("昆明");
        assertThat(invoke(StoryQueryTools.CARD, args).status()).isEqualTo("stale");
        assertThat(invoke(StoryQueryTools.CARD, args).result()).doesNotContain("driver details");
    }

    @Test
    void returnsNamedConfirmedSourcesAndExplicitlyMarksMissingEvidence() {
        when(mapper.current(8, 18)).thenReturn(SCOPE);
        when(mapper.summary(SCOPE, 3)).thenReturn(List.of(new Source(2, 1, 3, 51, 1, "登船")));
        when(mapper.openThreads(SCOPE)).thenReturn(List.of(new Source(7, 3, 1, 23, 2, "刻字的木牌")));
        assertThat(invoke(StoryQueryTools.CARD, "{\"name\":\"周岚\"}").status()).isEqualTo("empty");
        assertThat(invoke(StoryQueryTools.SUMMARY, "{\"chapter\":3}").result()).contains("章节摘要", "登船");
        assertThat(invoke(StoryQueryTools.OPEN, "{}").result()).contains("第1章第2版", "刻字的木牌");
    }

    private Passage hit(long work, long release, int chapter, String text) {
        return new Passage(1, 2, release, work, 18, chapter, 101, 2, 4, 9, text);
    }

    private StoryToolJournal.Step invoke(String name, String arguments) {
        return tools.run(SCOPE, new LlmToolCall("call", name, arguments), context, TIMEOUT);
    }
}
