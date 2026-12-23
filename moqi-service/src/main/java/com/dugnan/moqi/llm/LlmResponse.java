package com.dugnan.moqi.llm;

import java.util.List;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;

/**
 * @author dgn
 * @date 2026-07-27
 * @description 描述供应商无关的文本、结构化结果或完整函数调用及其元数据。
 */
public record LlmResponse(
        String content,
        JsonNode structuredContent,
        LlmResponseMetadata metadata,
        @JsonInclude(JsonInclude.Include.NON_EMPTY) List<LlmToolCall> toolCalls) {

    public LlmResponse(String content, JsonNode structuredContent, LlmResponseMetadata metadata) {
        this(content, structuredContent, metadata, List.of());
    }

    public LlmResponse {
        toolCalls = toolCalls == null ? List.of() : List.copyOf(toolCalls);
    }
}
