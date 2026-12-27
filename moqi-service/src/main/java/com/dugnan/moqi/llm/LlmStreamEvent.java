package com.dugnan.moqi.llm;

import java.util.List;

/**
 * @author dgn
 * @date 2026-07-27
 * @description 定义流式调用中的文本、完整函数调用、元数据和完成事件。
 */
public sealed interface LlmStreamEvent {

    record TextDelta(String text) implements LlmStreamEvent {
    }

    record ToolCalls(List<LlmToolCall> calls) implements LlmStreamEvent {
        public ToolCalls {
            calls = List.copyOf(calls);
        }
    }

    record Metadata(LlmResponseMetadata metadata) implements LlmStreamEvent {
    }

    record Completed(LlmResponseMetadata metadata) implements LlmStreamEvent {
    }
}
