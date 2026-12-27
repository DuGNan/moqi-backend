package com.dugnan.moqi.llm;

import java.util.Map;

import org.springframework.util.StringUtils;

/**
 * @author dgn
 * @date 2026-12-13
 * @description 提供与供应商无关的函数名称、用途及参数 JSON Schema。
 */
public record LlmTool(String name, String description, Map<String, Object> parameters) {

    public LlmTool {
        if (!StringUtils.hasText(name) || !StringUtils.hasText(description)) {
            throw new IllegalArgumentException("查询函数缺少名称或用途");
        }
        parameters = Map.copyOf(parameters);
    }
}
