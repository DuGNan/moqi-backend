package com.dugnan.moqi.llm;

import java.util.List;

import com.fasterxml.jackson.annotation.JsonInclude;
import org.springframework.util.StringUtils;

/**
 * @author dgn
 * @date 2026-07-27
 * @description 表示有序的对话消息、助手函数调用或关联的工具结果。
 */
public record LlmMessage(LlmRole role, String content,
        @JsonInclude(JsonInclude.Include.NON_EMPTY) List<LlmToolCall> toolCalls,
        @JsonInclude(JsonInclude.Include.NON_NULL) String toolCallId) {

    public LlmMessage(LlmRole role, String content) {
        this(role, content, List.of(), null);
    }

    public static LlmMessage calls(List<LlmToolCall> calls) {
        return new LlmMessage(LlmRole.ASSISTANT, null, calls, null);
    }

    public static LlmMessage result(String id, String content) {
        return new LlmMessage(LlmRole.TOOL, content, List.of(), id);
    }

    /**
     * 仅助手发起函数调用时允许文本为空。
     *
     * @param role 消息角色
     * @param content 消息内容
     * @param toolCalls 助手提出的函数调用
     * @param toolCallId 返回结果对应的调用标识
     * @throws IllegalArgumentException 消息内容、角色或调用关联不合法
     */
    public LlmMessage {
        if (role == null) {
            throw new IllegalArgumentException("消息角色不能为空");
        }
        toolCalls = toolCalls == null ? List.of() : List.copyOf(toolCalls);
        if (!toolCalls.isEmpty() && role != LlmRole.ASSISTANT) {
            throw new IllegalArgumentException("只有助手消息可以发起查询");
        }
        if (role == LlmRole.TOOL ? !StringUtils.hasText(toolCallId) : toolCallId != null) {
            throw new IllegalArgumentException("查询结果必须与调用一一对应");
        }
        if (toolCalls.isEmpty() && !StringUtils.hasText(content)) {
            throw new IllegalArgumentException("消息内容不能为空");
        }
    }
}
