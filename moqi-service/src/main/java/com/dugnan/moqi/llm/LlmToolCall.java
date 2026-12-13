package com.dugnan.moqi.llm;

import org.springframework.util.StringUtils;

/**
 * @author dgn
 * @date 2026-12-13
 * @description 保留一条完整函数调用的关联标识、名称与待服务端校验的参数。
 */
public record LlmToolCall(String id, String name, String arguments) {

    static final int MAX_ARGUMENTS = 2048;
    static final int MAX_CALLS = 8;
    private static final int MAX_ID = 128;
    private static final int MAX_NAME = 64;

    public LlmToolCall {
        if (!StringUtils.hasText(id) || id.length() > MAX_ID || !StringUtils.hasText(name)
                || name.length() > MAX_NAME || arguments == null || arguments.length() > MAX_ARGUMENTS) {
            throw new LlmProviderException(LlmProviderError.INVALID_RESPONSE);
        }
    }
}
