package com.dugnan.moqi.llm;

import java.time.Duration;
import java.util.List;

/**
 * @author dgn
 * @date 2026-12-10
 * @description 定义有序的批量文本向量请求。
 */
public record LlmEmbeddingRequest(List<String> inputs, Integer dimensions, Duration timeout) {
    static final int MAX_DIMENSIONS = 8192;

    public LlmEmbeddingRequest {
        inputs = List.copyOf(inputs);
        boolean invalidSize = dimensions != null && (dimensions < 1 || dimensions > MAX_DIMENSIONS);
        if (inputs.isEmpty() || invalidSize) {
            throw new IllegalArgumentException("向量请求的输入或维度无效");
        }
    }

    public LlmEmbeddingRequest(List<String> inputs, Integer dimensions) {
        this(inputs, dimensions, null);
    }

    public LlmEmbeddingRequest(List<String> inputs) {
        this(inputs, null);
    }
}
