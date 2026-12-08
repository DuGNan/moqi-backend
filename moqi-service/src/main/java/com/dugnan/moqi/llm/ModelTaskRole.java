package com.dugnan.moqi.llm;

/**
 * @author dgn
 * @date 2026-12-08
 * @description 工作流可选择的模型配置角色。
 */
public enum ModelTaskRole {
    /** 常规交互与提取。 */
    DISCUSSION_FAST,
    /** 作者选择的深入讨论。 */
    DISCUSSION_DEEP,
    /** 规划与容量推演。 */
    PLANNING_REASONING,
    /** 正文写作与修订。 */
    PROSE_GENERATION,
    /** 审校与影响分析。 */
    EVALUATION_REASONING,
    /** 检索用向量模型。 */
    EMBEDDING;

    public String configKey() {
        return "model.role." + name().toLowerCase(java.util.Locale.ROOT);
    }
}
