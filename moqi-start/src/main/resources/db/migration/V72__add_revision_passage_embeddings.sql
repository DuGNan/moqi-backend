CREATE TABLE chapter_revision_passage_embeddings (
    revision_id BIGINT NOT NULL COMMENT '正文修订标识',
    start_offset INT UNSIGNED NOT NULL COMMENT '段落在修订原文中的零基字符偏移',
    model_key VARCHAR(160) COLLATE utf8mb4_bin NOT NULL COMMENT '向量模型标识（供应商及模型）',
    content_hash CHAR(64) NOT NULL COMMENT '修订正文 SHA-256 哈希',
    dimensions SMALLINT UNSIGNED NOT NULL COMMENT '归一化向量维度',
    vector_f16 BLOB NOT NULL COMMENT '小端序 IEEE 754 binary16 单位向量字节流',
    gmt_create DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    PRIMARY KEY (revision_id, start_offset, model_key),
    KEY idx_passage_embedding_model_rev (model_key, revision_id),
    CONSTRAINT fk_passage_embedding_passage FOREIGN KEY (revision_id, start_offset)
        REFERENCES chapter_revision_passages (revision_id, start_offset) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='正文修订段落向量索引';
