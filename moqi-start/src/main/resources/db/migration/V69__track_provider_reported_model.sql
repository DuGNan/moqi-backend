ALTER TABLE llm_model_calls ADD COLUMN response_model VARCHAR(128) NULL COMMENT '供应商回报模型名，可能与请求和计价所用名称不同';
