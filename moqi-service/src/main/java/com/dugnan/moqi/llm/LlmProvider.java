package com.dugnan.moqi.llm;

import java.util.function.Consumer;

/**
 * @author dgn
 * @date 2026-07-22
 * @description 定义可替换的大模型调用边界。
 */
public interface LlmProvider {

    /**
     * 按输入顺序生成文本向量。
     *
     * @param request 一批文本
     * @return 与输入对齐的向量及用量
     */
    default LlmEmbeddingResponse embed(LlmEmbeddingRequest request) {
        throw new LlmProviderException(LlmProviderError.UNSUPPORTED_CAPABILITY);
    }

    /**
     * 生成模型回复。
     *
     * @param request 模型请求
     * @return 模型回复
     */
    LlmResponse generate(LlmRequest request);

    /**
     * 将业务正文送给诊断消费者。支持结构化响应的实现应在解析前调用消费者。
     *
     * @param request 模型请求
     * @param rawOutput 诊断正文消费者
     * @return 模型回复
     */
    default LlmResponse generate(LlmRequest request, Consumer<String> rawOutput) {
        LlmResponse response = generate(request);
        if (response != null) {
            rawOutput.accept(response.content());
        }
        return response;
    }

    /**
     * 流式生成模型回复。
     *
     * @param request 模型请求
     * @param consumer 文本增量消费者
     * @return 可取消并可等待终态的调用句柄
     */
    LlmStreamCall stream(LlmRequest request, Consumer<LlmStreamEvent> consumer);

    /**
     * 返回当前实现真实接入的能力。
     *
     * @return Provider 能力
     */
    LlmProviderCapabilities capabilities();

    /**
     * 发送最小请求验证当前 Provider 可用性。
     */
    void testConnection();
}
