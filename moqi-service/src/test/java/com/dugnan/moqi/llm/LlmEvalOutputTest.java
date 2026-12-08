package com.dugnan.moqi.llm;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import org.junit.jupiter.api.Test;

import com.dugnan.moqi.chapter.mapper.LlmModelCallMapper;

/**
 * @author dgn
 * @date 2026-12-08
 * @description 核对流式输出中跨增量凭据的脱敏与截断边界。
 */
class LlmEvalOutputTest {

    @Test
    void redactsCredentialSplitAcrossDeltas() {
        LlmModelCallMapper mapper = mock(LlmModelCallMapper.class);
        LlmEvalOutput output = new LlmEvalOutput();
        output.append("前缀key-");
        output.append("secret后缀");

        output.persist(mapper, 30L, "key-secret");

        verify(mapper).insertEvalOutput(30L, "前缀[REDACTED]后缀", false, true);
    }

    @Test
    void removesPartialCredentialAtTruncationBoundary() {
        LlmModelCallMapper mapper = mock(LlmModelCallMapper.class);
        LlmEvalOutput output = new LlmEvalOutput();
        String prefix = "a".repeat(128 * 1024 - 4);
        output.append(prefix + "key-secret");

        output.persist(mapper, 31L, "key-secret");

        verify(mapper).insertEvalOutput(31L, prefix, true, true);
    }
}
