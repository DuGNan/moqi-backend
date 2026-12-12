package com.dugnan.moqi.migration;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;

/**
 * @author dgn
 * @date 2026-12-10
 * @description 核对向量旁表坐标、级联外键、模型索引及中文注释。
 */
class PublishedPassageEmbeddingMigrationTest {
    @Test
    void bindsModelVectorsToExistingSlices() throws IOException {
        String sql = new ClassPathResource("db/migration/V72__add_revision_passage_embeddings.sql")
                .getContentAsString(StandardCharsets.UTF_8);
        assertThat(sql).contains("PRIMARY KEY (revision_id, start_offset, model_key)",
                "REFERENCES chapter_revision_passages (revision_id, start_offset) ON DELETE CASCADE",
                "idx_passage_embedding_model_rev (model_key, revision_id)", "vector_f16 BLOB",
                "正文修订标识", "归一化向量维度", "正文修订段落向量索引");
    }
}
