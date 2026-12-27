package com.dugnan.moqi.context;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.Test;

import com.dugnan.moqi.config.service.UserConfigService;
import com.dugnan.moqi.llm.LlmCallContext;
import com.dugnan.moqi.llm.LlmEmbeddingRequest;
import com.dugnan.moqi.llm.LlmEmbeddingResponse;
import com.dugnan.moqi.llm.LlmExecutionConfig;
import com.dugnan.moqi.llm.LlmExecutionConfigDescriptor;
import com.dugnan.moqi.llm.LlmProvider;
import com.dugnan.moqi.llm.LlmProviderError;
import com.dugnan.moqi.llm.LlmProviderException;
import com.dugnan.moqi.llm.LlmProviderFactory;
import com.dugnan.moqi.llm.LlmProviderRuntimeConfig;
import com.dugnan.moqi.release.mapper.PublishedPassageEmbeddingMapper;
import com.dugnan.moqi.release.mapper.PublishedPassageEmbeddingMapper.Missing;
import com.dugnan.moqi.release.mapper.PublishedPassageEmbeddingMapper.VectorRow;
import com.dugnan.moqi.release.mapper.StoryToolMapper.Scope;

/**
 * @author dgn
 * @date 2026-12-10
 * @description 验证有界增量写入、模型缓存命中及向量服务失败时的回退。
 */
class MysqlSemanticPassageIndexTest {
    private final PublishedPassageEmbeddingMapper mapper = mock(PublishedPassageEmbeddingMapper.class);
    private final UserConfigService configs = mock(UserConfigService.class);
    private final LlmProviderFactory providers = mock(LlmProviderFactory.class);
    private final LlmProvider provider = mock(LlmProvider.class);
    private final MysqlSemanticPassageIndex index = new MysqlSemanticPassageIndex(mapper, configs, providers,
            Runnable::run);

    @Test
    void reusesStoredPassagesAndQueryOnlyWithinTheSameModel() {
        assertThat(index.search(1, 5, "节日").active()).isFalse();
        verifyNoInteractions(providers, mapper);
        var a = config("a");
        when(configs.findAvailableEmbeddingConfig())
                .thenReturn(Optional.of(a), Optional.of(a), Optional.of(config("b")));
        when(providers.createObserved(any(), any())).thenReturn(provider);
        when(provider.embed(any())).thenReturn(new LlmEmbeddingResponse(List.of(new float[]{1, 0}), 2, null));
        when(mapper.selectMissingVisiblePassages(1, 5, "provider:a", 32))
                .thenReturn(List.of(new Missing(22, 0, "hash", "扫墓")), List.of());
        when(mapper.insertIgnoreBatch(eq("provider:a"), anyList())).thenReturn(1);
        var row = new VectorRow(4, 1, 5, 5, 22, 1, 0, 2, "扫墓", 2,
                Float16VectorCodec.encodeNormalized(new float[]{1, 0}));
        when(mapper.selectVisibleEmbeddings(1, 5, "provider:a")).thenReturn(List.of(row));
        assertThat(index.search(1, 5, "节日").summary().indexedNow()).isOne();
        assertThat(index.search(1, 5, "节日").summary().indexedNow()).isZero();
        assertThat(index.search(1, 5, "节日").candidates()).isEmpty();
        verify(provider, times(2)).embed(new LlmEmbeddingRequest(List.of("节日")));
        verify(mapper).insertIgnoreBatch(eq("provider:a"), anyList());
    }

    @Test
    void failedFirstBackfillBatchKeepsPreviouslyIndexedEvidence() {
        when(configs.findAvailableEmbeddingConfig()).thenReturn(Optional.of(config("a")));
        when(providers.createObserved(any(), any())).thenReturn(provider);
        when(provider.embed(any())).thenReturn(new LlmEmbeddingResponse(List.of(new float[]{1}), 1, null))
                .thenThrow(new LlmProviderException(LlmProviderError.RATE_LIMITED));
        when(mapper.selectMissingVisiblePassages(1, 5, "provider:a", 32))
                .thenReturn(List.of(new Missing(3, 0, "hash", "新段落")));
        when(mapper.selectVisibleEmbeddings(1, 5, "provider:a")).thenReturn(List.of(new VectorRow(
                4, 1, 2, 2, 7, 1, 0, 3, "旧证据", 1, Float16VectorCodec.encodeNormalized(new float[]{1}))));
        when(mapper.countMissing(1, 5, "provider:a")).thenReturn(1);
        var result = index.search(1, 5, "节日");
        assertThat(result.active()).isTrue();
        assertThat(result.summary().missingPassages()).isOne();
        assertThat(result.candidates()).singleElement().satisfies(c -> assertThat(c.passage().text()).isEqualTo("旧证据"));
    }

    @Test
    void failedQueryReturnsDegradedWithoutTouchingSegmentTables() {
        when(configs.findAvailableEmbeddingConfig()).thenReturn(Optional.of(config("a")));
        when(providers.createObserved(any(), any())).thenReturn(provider);
        when(provider.embed(any())).thenThrow(new LlmProviderException(LlmProviderError.TIMEOUT));
        assertThat(index.search(1, 5, "节日").summary().status()).isEqualTo("degraded");
        verifyNoInteractions(mapper);
    }

    @Test
    void toolLookupNeverBackfillsOrSchedulesWorkEvenWhenTheIndexIsEmpty() {
        var config = config("a");
        when(configs.findAvailableEmbeddingConfig()).thenReturn(Optional.of(config));
        var scope = new Scope(1, 52, 4, 5);
        var timeout = Duration.ofSeconds(1);
        var context = LlmCallContext.builder("conversation_reply", "embed_query").aiTaskId(9L).build();
        var row = new VectorRow(4, 1, 5, 5, 22, 1, 0, 2, "扫墓", 2,
                Float16VectorCodec.encodeNormalized(new float[]{1, 0}));
        when(mapper.frozenVectors(1, 5, 4, "provider:a")).thenReturn(List.of()).thenReturn(List.of(row));
        assertThat(index.searchExisting(scope, "节日", context, timeout).active()).isFalse();
        verifyNoInteractions(providers);
        when(providers.createObserved(config, context)).thenReturn(provider);
        var request = new LlmEmbeddingRequest(List.of("节日"), null, timeout);
        when(provider.embed(request)).thenReturn(new LlmEmbeddingResponse(List.of(new float[]{1, 0}), 2, null));
        var found = index.searchExisting(scope, "节日", context, timeout);
        assertThat(found.candidates()).hasSize(1);
        assertThat(found.summary().indexedNow()).isZero();
        when(provider.embed(request)).thenReturn(new LlmEmbeddingResponse(List.of(new float[]{0, 0}), 2, null));
        assertThat(index.searchExisting(scope, "节日", context, timeout).summary().status()).isEqualTo("degraded");
        when(mapper.frozenVectors(1, 5, 4, "provider:a"))
                .thenThrow(new org.springframework.dao.QueryTimeoutException("read timeout"));
        assertThat(index.searchExisting(scope, "节日", context, timeout).summary().status()).isEqualTo("degraded");
        verify(mapper, times(4)).frozenVectors(1, 5, 4, "provider:a");
        verifyNoMoreInteractions(mapper);
    }

    private LlmExecutionConfig config(String model) {
        var runtime = new LlmProviderRuntimeConfig("provider", "local", "test", model, false, true, null);
        return new LlmExecutionConfig(runtime,
                new LlmExecutionConfigDescriptor("provider", model, 1, 1));
    }
}
