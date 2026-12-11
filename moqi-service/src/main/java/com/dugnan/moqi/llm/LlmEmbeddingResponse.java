package com.dugnan.moqi.llm;

import java.util.List;

/**
 * @author dgn
 * @date 2026-12-10
 * @description 封装按输入位置对齐的向量及调用用量。
 */
public record LlmEmbeddingResponse(List<float[]> embeddings, int dimensions, LlmResponseMetadata metadata) {
    public LlmEmbeddingResponse {
        embeddings = List.copyOf(embeddings);
    }
}
