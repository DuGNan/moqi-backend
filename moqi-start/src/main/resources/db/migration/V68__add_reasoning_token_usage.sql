ALTER TABLE llm_model_calls ADD COLUMN reasoning_tokens INT NULL COMMENT '供应商返回的输出推理 token 子集';
