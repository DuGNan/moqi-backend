package com.dugnan.moqi.llm;

/**
 * @author dgn
 * @date 2026-07-22
 * @description 封装仅携带安全错误分类和中文消息的 Provider 异常。
 */
public class LlmProviderException extends RuntimeException {

    /** 供应商正常结束生成，但消息中的业务正文为空。 */
    public static final class EmptyCompletionException extends LlmProviderException {

        public EmptyCompletionException(LlmResponseMetadata metadata) {
            super(LlmProviderError.INVALID_RESPONSE, metadata);
        }
    }

    private final LlmProviderError error;
    private final LlmResponseMetadata metadata;

    /**
     * 使用安全 Provider 错误分类创建异常。
     *
     * @param error Provider 错误分类
     */
    public LlmProviderException(LlmProviderError error) {
        this(error, null);
    }

    public LlmProviderException(LlmProviderError error, LlmResponseMetadata metadata) {
        super(error.safeMessage());
        this.metadata = metadata;
        this.error = error;
    }

    /**
     * 获取 Provider 错误分类。
     *
     * @return Provider 错误分类
     */
    public LlmProviderError getError() {
        return error;
    }

    public LlmResponseMetadata metadata() {
        return metadata;
    }
}
