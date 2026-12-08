package com.dugnan.moqi.knowledge;

import java.util.Iterator;
import java.util.Map;
import java.util.Set;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import com.dugnan.moqi.common.api.ErrorCode;
import com.dugnan.moqi.common.exception.BusinessException;

/**
 * @author dgn
 * @date 2026-12-08
 * @description 校验并逐字段合并作者确认的设定属性，保留存量扩展字段。
 */
public final class SettingAttributes {

    private static final Set<String> FIELDS = Set.of("gender", "pronoun", "lifeStatus", "currentState",
            "characterKnowledge", "affiliation", "storyRole", "prohibitedInference", "firstAppearanceExplanation");

    private SettingAttributes() {
    }

    public static String merge(ObjectMapper mapper, String stored, JsonNode patch) {
        if (patch == null || patch.isNull()) {
            return stored == null ? "{}" : stored;
        }
        if (!patch.isObject()) {
            throw invalid();
        }
        try {
            JsonNode current = stored == null ? mapper.createObjectNode() : mapper.readTree(stored);
            if (!(current instanceof ObjectNode merged) || !supportedVersion(merged) || !supportedVersion(patch)) {
                throw invalid();
            }
            Iterator<Map.Entry<String, JsonNode>> fields = patch.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> entry = fields.next();
                if ("schemaVersion".equals(entry.getKey())) {
                    continue;
                }
                JsonNode value = entry.getValue();
                if (!FIELDS.contains(entry.getKey()) || !value.isTextual()
                        || value.textValue().isBlank() || value.textValue().length() > 1000) {
                    throw invalid();
                }
                merged.put(entry.getKey(), value.textValue().strip());
            }
            merged.put("schemaVersion", 1);
            return mapper.writeValueAsString(merged);
        } catch (JsonProcessingException exception) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "设定属性 JSON 无效", exception);
        }
    }

    private static boolean supportedVersion(JsonNode attributes) {
        JsonNode version = attributes.get("schemaVersion");
        return version == null || version.isIntegralNumber() && "1".equals(version.asText());
    }

    private static BusinessException invalid() {
        return new BusinessException(ErrorCode.BAD_REQUEST, "设定属性版本、字段或文本值无效");
    }
}
