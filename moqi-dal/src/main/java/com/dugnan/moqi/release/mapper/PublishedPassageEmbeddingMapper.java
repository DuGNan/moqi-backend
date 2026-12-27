package com.dugnan.moqi.release.mapper;

import java.util.List;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/**
 * @author dgn
 * @date 2026-12-10
 * @description 在生效发布和章节截点内加载向量，并校验原文哈希后批量写入。
 */
public interface PublishedPassageEmbeddingMapper {
    String PASSAGES = PublishedPassageMapper.RELEASE_JOINS + """
                JOIN chapter_revision_passages p ON p.revision_id = rev.id
            """;
    String MATCH_MODEL = """
                chapter_revision_passage_embeddings e ON e.revision_id = p.revision_id
                    AND e.start_offset = p.start_offset AND e.model_key = #{modelKey}
                    AND e.content_hash = rev.content_hash
            """;

    /**
     * 读取当前可见且尚缺模型向量的段落。
     *
     * @param workId 作品标识
     * @param chapterNo 可见章节截点
     * @param modelKey 向量模型标识
     * @param limit 本批段落上限
     * @return 缺失段落及内容哈希
     */
    @Select("""
            SELECT rev.id AS revisionId, p.start_offset AS startOffset, rev.content_hash AS contentHash,
                   p.passage_text AS text
            """ + PASSAGES + " LEFT JOIN " + MATCH_MODEL + PublishedPassageMapper.VISIBLE_CHAPTERS + """
                AND e.revision_id IS NULL ORDER BY rc.chapter_no, p.start_offset, rev.id LIMIT #{limit}
            """)
    List<Missing> selectMissingVisiblePassages(@Param("workId") long workId, @Param("chapterNo") int chapterNo,
            @Param("modelKey") String modelKey, @Param("limit") int limit);

    /**
     * 统计当前作品与章节截点尚缺的模型向量。
     * @param workId 作品标识
     * @param chapterNo 可见章节截点
     * @param modelKey 向量模型标识
     * @return 未索引段落数
     */
    @Select("SELECT COUNT(*) " + PASSAGES + " LEFT JOIN " + MATCH_MODEL + PublishedPassageMapper.VISIBLE_CHAPTERS
            + " AND e.revision_id IS NULL")
    int countMissing(@Param("workId") long workId, @Param("chapterNo") int chapterNo,
            @Param("modelKey") String modelKey);

    String VECTORS = """
            SELECT rel.id AS releaseId, w.id AS workId, ch.id AS chapterId, rc.chapter_no AS chapterNo,
                   rev.id AS revisionId, rev.revision_no AS revisionNo, p.start_offset AS startOffset,
                   p.start_offset + CHAR_LENGTH(p.passage_text) AS endOffset, p.passage_text AS text,
                   e.dimensions, e.vector_f16 AS vector
            """ + PASSAGES + " JOIN " + MATCH_MODEL + PublishedPassageMapper.VISIBLE_CHAPTERS;

    /**
     * 读取属于同一生效修订和模型的所有向量。
     *
     * @param workId 作品标识
     * @param chapterNo 可见章节截点
     * @param modelKey 向量模型标识
     * @return 可见的段落向量及出处
     */
    @Select(VECTORS)
    List<VectorRow> selectVisibleEmbeddings(@Param("workId") long workId, @Param("chapterNo") int chapterNo,
            @Param("modelKey") String modelKey);

    /**
     * 只读已建索引，多取一行用于判断是否超过补查预算。
     *
     * @param workId 任务所属作品
     * @param chapterNo 可见章节上限
     * @param releaseId 冻结的生效发布
     * @param modelKey 已配置的向量模型
     * @return 范围内的已有向量与正文出处
     */
    @Select(VECTORS + " AND rel.id = #{releaseId} ORDER BY rc.chapter_no, rev.id, p.start_offset LIMIT 4097")
    @Options(timeout = 2)
    List<VectorRow> frozenVectors(@Param("workId") long workId, @Param("chapterNo") int chapterNo,
            @Param("releaseId") long releaseId, @Param("modelKey") String modelKey);

    /**
     * 在原文与哈希仍匹配时幂等写入整批向量。
     *
     * @param modelKey 向量模型标识
     * @param rows 与输入位置对齐的向量
     * @return 实际新增行数
     */
    @Insert("""
            <script>
            INSERT IGNORE INTO chapter_revision_passage_embeddings
                (revision_id, start_offset, model_key, content_hash, dimensions, vector_f16)
            SELECT batch.rev_id, batch.pos, #{modelKey}, batch.hash_value, batch.dims, batch.vec
            FROM (
                <foreach collection="rows" item="row" separator=" UNION ALL ">
                    SELECT #{row.revisionId} AS rev_id, #{row.startOffset} AS pos, #{row.contentHash} AS hash_value,
                        #{row.text} AS source_text, #{row.dimensions} AS dims, #{row.vector} AS vec
                </foreach>
            ) batch JOIN chapter_prose_revisions rev ON rev.id = batch.rev_id
                AND CAST(rev.content_hash AS BINARY) = CAST(batch.hash_value AS BINARY)
            JOIN chapter_revision_passages p ON p.revision_id = rev.id AND p.start_offset = batch.pos
                AND CAST(p.passage_text AS BINARY) = CAST(batch.source_text AS BINARY)
            </script>
            """)
    int insertIgnoreBatch(@Param("modelKey") String modelKey, @Param("rows") List<Embedding> rows);

    record Missing(long revisionId, int startOffset, String contentHash, String text) {
    }

    record Embedding(long revisionId, int startOffset, String contentHash, String text, int dimensions, byte[] vector) {
    }

    record VectorRow(long releaseId, long workId, long chapterId, int chapterNo, long revisionId, int revisionNo,
            int startOffset, int endOffset, String text, int dimensions, byte[] vector) {
    }
}
