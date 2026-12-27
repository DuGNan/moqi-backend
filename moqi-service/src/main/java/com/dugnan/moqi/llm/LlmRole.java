package com.dugnan.moqi.llm;

/**
 * @author dgn
 * @date 2026-07-27
 * @description 定义供应商无关的模型消息角色。
 */
public enum LlmRole {
    /** 系统指令。 */
    SYSTEM,
    /** 用户消息。 */
    USER,
    /** 助手历史消息。 */
    ASSISTANT,
    /** 由服务端执行并与助手调用关联的查询结果。 */
    TOOL
}
