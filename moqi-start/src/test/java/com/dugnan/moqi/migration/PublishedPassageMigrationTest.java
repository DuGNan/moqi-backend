package com.dugnan.moqi.migration;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;

/**
 * @author dgn
 * @date 2026-12-10
 * @description 校验修订切片的主键、全文索引、触发器与历史回填契约。
 */
class PublishedPassageMigrationTest {

    @Test
    void createsIndexAndMaintainsItOnRevisionWrites() throws IOException {
        String sql = new ClassPathResource("db/migration/V71__index_revision_passages.sql")
                .getContentAsString(StandardCharsets.UTF_8);
        assertThat(sql).contains("PRIMARY KEY (revision_id, start_offset)",
                "FULLTEXT KEY ft_revision_passage (passage_text) WITH PARSER ngram",
                "REFERENCES chapter_prose_revisions (id)", "ON DELETE CASCADE",
                "SUBSTRING(prose, pos, 320)", "LOCATE(CHAR(10), part)",
                "CREATE TRIGGER moqi_index_inserted_revision AFTER INSERT",
                "CREATE TRIGGER moqi_index_edited_revision AFTER UPDATE",
                "IF BINARY NEW.content_hash <> BINARY OLD.content_hash THEN",
                "DELETE FROM chapter_revision_passages WHERE revision_id = NEW.id",
                "CALL moqi_backfill_revision_passages();", "DROP PROCEDURE moqi_backfill_revision_passages;");
    }
}
