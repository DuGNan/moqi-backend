package com.dugnan.moqi.llm;

import java.time.Duration;
import java.util.List;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * @author dgn
 * @date 2026-07-27
 * @description 描述与供应商无关的有序消息生成请求。
 */
public record LlmRequest(List<LlmMessage> messages, LlmOptions options,
        @JsonInclude(JsonInclude.Include.NON_EMPTY) List<LlmTool> tools,
        @JsonInclude(JsonInclude.Include.NON_NULL) Duration streamTimeout) {

    public LlmRequest(List<LlmMessage> messages, LlmOptions options) {
        this(messages, options, List.of(), null);
    }

    /**
     * 固化消息列表并补充默认生成选项。
     *
     * @param messages 有序消息列表
     * @param options 生成选项
     * @param tools 本次允许的函数声明
     * @param streamTimeout 可选流式总时限
     * @throws IllegalArgumentException 消息列表为空或流式时限无效
     */
    public LlmRequest {
        if (messages == null || messages.isEmpty()) {
            throw new IllegalArgumentException("messages 不能为空");
        }
        messages = List.copyOf(messages);
        options = options == null ? LlmOptions.defaults() : options;
        tools = tools == null ? List.of() : List.copyOf(tools);
        if (streamTimeout != null && streamTimeout.compareTo(Duration.ZERO) <= 0) {
            throw new IllegalArgumentException("流式调用时限必须为正数");
        }
    }
}
