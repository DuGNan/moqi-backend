package com.dugnan.moqi.llm;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeMap;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * @author dgn
 * @date 2026-12-13
 * @description 映射 DeepSeek 函数消息并在单次响应内按下标拼合交错的流式参数。
 */
final class DeepSeekToolProtocol {

    private static final String FUNCTION = "function";
    private static final String CALLS = "tool_calls";
    private final TreeMap<Integer, Parts> fragments = new TreeMap<>();

    static void write(ObjectNode body, LlmRequest request) {
        if (!request.tools().isEmpty()) {
            ArrayNode tools = body.putArray("tools");
            for (LlmTool tool : request.tools()) {
                ObjectNode definition = tools.addObject().put("type", FUNCTION).putObject(FUNCTION);
                definition.put("name", tool.name()).put("description", tool.description());
                definition.putPOJO("parameters", tool.parameters());
            }
        }
        Set<String> pending = new HashSet<>();
        for (int i = 0; i < request.messages().size(); i++) {
            LlmMessage message = request.messages().get(i);
            ObjectNode item = (ObjectNode) body.path("messages").get(i);
            if (message.role() == LlmRole.TOOL) {
                if (!pending.remove(message.toolCallId())) {
                    throw new LlmProviderException(LlmProviderError.REQUEST_REJECTED);
                }
                item.put("tool_call_id", message.toolCallId());
            } else if (!pending.isEmpty()) {
                throw new LlmProviderException(LlmProviderError.REQUEST_REJECTED);
            }
            if (!message.toolCalls().isEmpty()) {
                ArrayNode calls = item.putArray(CALLS);
                for (LlmToolCall call : message.toolCalls()) {
                    if (!pending.add(call.id())) {
                        throw new LlmProviderException(LlmProviderError.REQUEST_REJECTED);
                    }
                    calls.addObject().put("id", call.id()).put("type", FUNCTION).putObject(FUNCTION)
                            .put("name", call.name()).put("arguments", call.arguments());
                }
            }
        }
        if (!pending.isEmpty()) {
            throw new LlmProviderException(LlmProviderError.REQUEST_REJECTED);
        }
    }

    void accept(JsonNode calls, boolean stream) {
        if (calls == null || calls.isMissingNode() || calls.isNull()) {
            return;
        }
        if (!calls.isArray() || calls.size() > LlmToolCall.MAX_CALLS) {
            throw invalid();
        }
        for (int i = 0; i < calls.size(); i++) {
            JsonNode call = calls.get(i);
            JsonNode position = call.path("index");
            boolean validIndex = position.isIntegralNumber() && position.canConvertToInt();
            if (stream && !validIndex) {
                throw invalid();
            }
            int index = stream ? position.intValue() : i;
            if (index < 0 || index >= LlmToolCall.MAX_CALLS || !FUNCTION.equals(call.path("type").asText(FUNCTION))) {
                throw invalid();
            }
            fragments.computeIfAbsent(index, key -> new Parts()).append(call);
        }
    }

    List<LlmToolCall> finish(boolean enabled, String reason) {
        if (!CALLS.equals(reason) && fragments.isEmpty()) {
            return List.of();
        }
        if (!enabled || !CALLS.equals(reason) || fragments.isEmpty()) {
            throw invalid();
        }
        List<LlmToolCall> result = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        for (int i = 0; i < fragments.size(); i++) {
            Parts part = fragments.get(i);
            if (part == null || !ids.add(part.id)) {
                throw invalid();
            }
            result.add(new LlmToolCall(part.id, part.name, part.arguments.toString()));
        }
        return List.copyOf(result);
    }

    private static LlmProviderException invalid() {
        return new LlmProviderException(LlmProviderError.INVALID_RESPONSE);
    }

    private static final class Parts {
        private String id;
        private String name;
        private final StringBuilder arguments = new StringBuilder();

        private void append(JsonNode call) {
            JsonNode function = call.path(FUNCTION);
            id = field(id, call.path("id"));
            name = field(name, function.path("name"));
            JsonNode part = function.path("arguments");
            if (!part.isMissingNode() && !part.isNull()) {
                if (!part.isTextual() || arguments.length() + part.textValue().length() > LlmToolCall.MAX_ARGUMENTS) {
                    throw invalid();
                }
                arguments.append(part.textValue());
            }
        }

        private String field(String previous, JsonNode part) {
            if (part.isMissingNode() || part.isNull() || "".equals(part.textValue())) {
                return previous;
            }
            boolean changed = previous != null && !previous.equals(part.textValue());
            if (!part.isTextual() || changed) {
                throw invalid();
            }
            return part.textValue();
        }
    }
}
