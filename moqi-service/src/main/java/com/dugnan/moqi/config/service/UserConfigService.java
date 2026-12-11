package com.dugnan.moqi.config.service;

import java.util.Optional;

import com.dugnan.moqi.config.dto.UserConfigModels.ModelStatus;
import com.dugnan.moqi.config.dto.UserConfigModels.UpdateUserConfigRequest;
import com.dugnan.moqi.config.dto.UserConfigModels.UserConfigDetail;
import com.dugnan.moqi.config.dto.UserConfigModels.UserConfigSaved;
import com.dugnan.moqi.llm.LlmExecutionConfig;
import com.dugnan.moqi.llm.LlmProviderRuntimeConfig;
import com.dugnan.moqi.llm.ModelTaskRole;

/**
 * @author dgn
 * @date 2026-07-18
 * @description 定义当前用户配置和离线模型状态查询能力。
 */
public interface UserConfigService {

    /**
     * 查询独立配置且连接检测成功的向量角色。
     *
     * @return 可用向量配置或空
     */
    default Optional<LlmExecutionConfig> findAvailableEmbeddingConfig() {
        return Optional.empty();
    }

    /**
     * 读取当前用户指定配置。
     *
     * @param configKey 配置键
     * @return 配置详情
     */
    UserConfigDetail getConfig(String configKey);

    /**
     * 按基础版本保存当前用户配置。
     *
     * @param configKey 配置键
     * @param request 保存请求
     * @return 保存结果
     */
    UserConfigSaved updateConfig(String configKey, UpdateUserConfigRequest request);

    /**
     * 读取不触发网络请求的模型配置状态。
     *
     * @return 模型状态
     */
    ModelStatus getModelStatus();

    /**
     * 按当前配置版本测试模型连接并持久化结果。
     *
     * @param baseVersion 配置基础版本
     * @return 测试后的模型状态
     */
    ModelStatus testModelConnection(Integer baseVersion);

    /**
     * 验证指定角色的连接并保存版本化结果。
     * @param configKey 模型配置键
     * @param baseVersion 当前版本
     * @return 测试结果
     */
    ModelStatus testModelConnection(String configKey, Integer baseVersion);

    /**
     * 获取已配置且已通过连接测试的供应商无关运行时配置。
     *
     * @return 运行时配置
     */
    LlmProviderRuntimeConfig requireAvailableModelConfig();

    /**
     * 获取一次执行所需的敏感配置及其可持久化安全描述。
     *
     * @return 模型执行配置
     */
    LlmExecutionConfig requireAvailableExecutionConfig();

    /**
     * 解析工作流角色的已验证配置；未启用单独路由时返回默认配置。
     * @param role 工作流角色
     * @return 实际执行配置
     */
    LlmExecutionConfig requireAvailableExecutionConfig(ModelTaskRole role);
}
