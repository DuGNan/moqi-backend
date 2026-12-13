package com.dugnan.moqi.release.mapper;

import java.util.List;

import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/**
 * @author dgn
 * @date 2026-12-13
 * @description 从生效发布和明确绑定的知识来源中只读查询指定故事时点的资料。
 */
public interface StoryToolMapper {

    String CURRENT_KNOWLEDGE = PublishedPassageMapper.RELEASE_JOINS + """
            JOIN story_release_knowledge_sources k ON k.release_id = rel.id AND k.work_id = w.id
                AND k.chapter_id = ch.id AND k.prose_revision_id = rev.id AND k.deleted = 0
                AND k.active_marker = 1 AND k.source_status = 'current'
            """;
    String VISIBLE = """
            WHERE w.id = #{scope.workId} AND rel.id = #{scope.releaseId} AND w.deleted = 0
                AND ch.chapter_no <= #{scope.maxChapterNo} AND rc.chapter_no <= #{scope.maxChapterNo}
                AND a.deleted = 0
            """;
    String ORIGIN = """
            SELECT a.id AS sourceId, a.version AS sourceVersion, rc.chapter_no AS chapterNo,
                   rev.id AS revisionId, rev.revision_no AS revisionNo,
            """;

    /**
     * 只接受当前任务实际所属的作品与章节。
     *
     * @param workId 任务所属作品
     * @param chapterId 任务所在章节
     * @return 作品的生效发布与当前章号，归属无效或无发布时为空
     */
    @Select("""
            SELECT w.id AS workId, ch.id AS chapterId, rel.id AS releaseId, ch.chapter_no AS maxChapterNo
            FROM works w JOIN chapters ch ON ch.work_id = w.id
            JOIN story_releases rel ON rel.id = w.current_story_release_id AND rel.work_id = w.id
            WHERE w.id = #{workId} AND ch.id = #{chapterId} AND ch.chapter_no > 0
                AND w.deleted = 0 AND ch.deleted = 0 AND rel.current_marker = 1 AND rel.deleted = 0
                AND rel.release_status = 'current'
            """)
    @Options(timeout = 2)
    Scope current(@Param("workId") long workId, @Param("chapterId") long chapterId);

    /**
     * 名称与别名精确匹配。
     *
     * @param scope 服务端冻结的故事范围
     * @param name 待查姓名或别名
     * @return 有发布来源的正式设定与版本
     */
    @Select(ORIGIN + """
            LEFT(CONCAT(a.name, '：', a.content), 480) AS excerpt
            """ + CURRENT_KNOWLEDGE + """
            JOIN setting_entries a ON a.id = k.knowledge_id AND a.work_id = w.id AND a.source_chapter_id = ch.id
                AND k.knowledge_type = 'setting' AND a.entry_status = 'active'
            """ + VISIBLE + """
                AND (a.name = #{name} OR JSON_CONTAINS(a.aliases_json, JSON_QUOTE(#{name})))
            ORDER BY rc.chapter_no DESC, a.id DESC LIMIT 2
            """)
    @Options(timeout = 2)
    List<Source> cards(@Param("scope") Scope scope, @Param("name") String name);

    /**
     * 章节号仅用于在既定范围内精确查找，不能改变可见上限。
     *
     * @param scope 服务端冻结的故事范围
     * @param number 指定章节号
     * @return 该章已确认的摘要及版本
     */
    @Select(ORIGIN + """
            LEFT(a.summary, 640) AS excerpt
            """ + CURRENT_KNOWLEDGE + """
            JOIN chapter_summaries a ON a.id = k.knowledge_id AND a.work_id = w.id AND a.chapter_id = ch.id
                AND k.knowledge_type = 'chapter_summary' AND a.summary_status = 'confirmed'
            """ + VISIBLE + """
                AND rc.chapter_no = #{number} AND ch.chapter_no = #{number}
            ORDER BY a.id DESC LIMIT 1
            """)
    @Options(timeout = 2)
    List<Source> summary(@Param("scope") Scope scope, @Param("number") int number);

    /**
     * 排除后续规划、回收状态和回收章节。
     *
     * @param scope 服务端冻结的故事范围
     * @return 可在已发布正文中定位的埋设原句及版本
     */
    @Select(ORIGIN + """
            LEFT(a.source_text, 240) AS excerpt
            """ + CURRENT_KNOWLEDGE + """
            JOIN foreshadowing_items a ON a.id = k.knowledge_id AND a.work_id = w.id
                AND a.source_chapter_id = ch.id AND k.knowledge_type = 'foreshadowing'
            """ + VISIBLE + """
                AND a.status IN ('planted', 'pending_payoff')
                AND a.actual_payoff_chapter_id IS NULL AND CHAR_LENGTH(TRIM(a.source_text)) > 0
                AND LOCATE(BINARY a.source_text, BINARY rev.content) > 0
            ORDER BY rc.chapter_no DESC, a.id DESC LIMIT 3
            """)
    @Options(timeout = 2)
    List<Source> openThreads(@Param("scope") Scope scope);

    record Scope(long workId, long chapterId, long releaseId, int maxChapterNo) {
    }

    record Source(long sourceId, int sourceVersion, int chapterNo, long revisionId, int revisionNo, String excerpt) {
    }
}
