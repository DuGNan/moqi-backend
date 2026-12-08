CREATE TABLE llm_eval_output_evidence (
    call_id BIGINT NOT NULL COMMENT '关联模型调用账本的单次尝试',
    output_text MEDIUMTEXT NOT NULL COMMENT '隔离评测库中的模型业务正文',
    truncated BOOLEAN NOT NULL COMMENT '输出超过采集上限',
    redacted BOOLEAN NOT NULL COMMENT '输出中的当前调用凭据已脱敏',
    PRIMARY KEY (call_id),
    CONSTRAINT fk_llm_eval_output_call FOREIGN KEY (call_id) REFERENCES llm_model_calls (id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='本地小说评测模型输出证据';
