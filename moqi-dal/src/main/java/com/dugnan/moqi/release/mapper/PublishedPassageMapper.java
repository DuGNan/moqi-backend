package com.dugnan.moqi.release.mapper;

import java.util.List;

import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/**
 * @author dgn
 * @date 2026-12-10
 * @description 按当前发布版本、章节截点和查询短语返回相关的正式正文片段。
 */
public interface PublishedPassageMapper {

    /**
     * 读取调用方事务所见的当前发布指针，用于核对跨事务计算的语义候选。
     * @param workId 作品标识
     * @return 生效发布标识
     */
    @Select("SELECT current_story_release_id FROM works WHERE id = #{workId} AND deleted = 0")
    Long visibleReleaseId(@Param("workId") long workId);

    /** 各检索路径共用同一生效发布、作品、章节截点和版本校验。 */
    String RELEASE_JOINS = """
                FROM works w
                JOIN story_releases rel ON rel.id = w.current_story_release_id AND rel.work_id = w.id
                    AND rel.current_marker = 1 AND rel.deleted = 0
                JOIN story_release_chapters rc ON rc.release_id = rel.id AND rc.work_id = w.id AND rc.deleted = 0
                JOIN chapters ch ON ch.id = rc.chapter_id AND ch.work_id = w.id AND ch.deleted = 0
                JOIN chapter_prose_revisions rev ON rev.id = rc.prose_revision_id AND rev.chapter_id = ch.id
                    AND rev.work_id = w.id AND rev.content_hash = rc.content_hash AND rev.deleted = 0
                    AND rev.revision_status = 'published'
            """;

    /** 作品有效性与故事截点，当前章号与发布章号都须可见。 */
    String VISIBLE_CHAPTERS = """
                WHERE w.id = #{workId} AND w.deleted = 0 AND rc.chapter_no <= #{chapterNo}
                    AND ch.chapter_no <= #{chapterNo}
            """;

    /** 发布可见范围内的全文索引查询。 */
    String VISIBLE_PASSAGES = RELEASE_JOINS + """
                JOIN chapter_revision_passages p ON p.revision_id = rev.id
            """ + VISIBLE_CHAPTERS + """
                    AND MATCH(p.passage_text) AGAINST(#{expression} IN BOOLEAN MODE)
            """;

    String SEARCH_HITS = """
            WITH hits AS (
                SELECT rel.id AS releaseId, rc.work_id AS workId, rc.chapter_id AS chapterId,
                       rc.chapter_no AS chapterNo, rev.id AS revisionId, rev.revision_no AS revisionNo,
                       p.start_offset AS startOffset, p.start_offset + CHAR_LENGTH(p.passage_text) AS endOffset,
                       p.passage_text AS text,
                       (SELECT SUM(CHAR_LENGTH(t.term) * CHAR_LENGTH(t.term))
                        FROM JSON_TABLE(#{termJson}, '$[*]' COLUMNS(term VARCHAR(64) PATH '$')) t
                        WHERE LOCATE(t.term, p.passage_text) > 0) AS score
            """ + VISIBLE_PASSAGES;
    String RANK_HITS = """
            ), copies AS (
                SELECT hits.*, ROW_NUMBER() OVER (
                    PARTITION BY BINARY text ORDER BY chapterNo DESC, revisionId DESC, startOffset) AS copyNo
                FROM hits WHERE score > 0
            )
            SELECT releaseId, workId, chapterId, chapterNo, revisionId, revisionNo,
                   startOffset, endOffset, text, score FROM copies WHERE copyNo = 1
            ORDER BY score DESC, chapterNo DESC, startOffset, revisionId LIMIT #{limit}
            """;

    /**
     * 读取指定作品在故事截点内得分最高的生效正文。
     *
     * @param workId 作品标识
     * @param chapterNo 可见章节号上限
     * @param termJson 用于局部相关度评分的去重词组列表
     * @param expression 由同组词条构成的全文索引查询
     * @param limit 候选窗口大小
     * @return 按分数和稳定位置排序的修订原文
     */
    @Select(SEARCH_HITS + RANK_HITS)
    List<Hit> searchTop(@Param("workId") long workId, @Param("chapterNo") int chapterNo,
            @Param("termJson") String termJson, @Param("expression") String expression, @Param("limit") int limit);

    /**
     * 后续补查只在首次绑定的发布仍生效时取证。
     *
     * @param workId 任务所属作品
     * @param chapterNo 可见章节上限
     * @param releaseId 冻结的生效发布
     * @param termJson 参与评分的去重检索词
     * @param expression 同组检索词的全文索引表达式
     * @param limit 检索窗口上限
     * @return 按分数和原文位置排序的可见片段
     */
    @Select(SEARCH_HITS + " AND rel.id = #{releaseId} " + RANK_HITS)
    @Options(timeout = 2)
    List<Hit> searchFrozen(@Param("workId") long workId, @Param("chapterNo") int chapterNo,
            @Param("releaseId") long releaseId, @Param("termJson") String termJson,
            @Param("expression") String expression, @Param("limit") int limit);

    /**
     * 使用五条窗口的词法基线。
     *
     * @param workId 作品标识
     * @param chapterNo 可见章节截点
     * @param termJson 词组列表
     * @param expression 全文索引表达式
     * @return 前五条段落
     */
    default List<Hit> search(long workId, int chapterNo, String termJson, String expression) {
        return searchTop(workId, chapterNo, termJson, expression, 5);
    }

    /**
     * 在截点内核实参与者或上章称呼的跨章出现次数，排除正式人物卡的重名与别名歧义。
     *
     * @param workId 作品标识
     * @param chapterNo 已完成章节上限
     * @param terms 候选称呼
     * @param expression 对应全文短语
     * @param minimumChapters 最少独立章节数
     * @param ending 用于确认隐式称呼来自生效发布的上章结尾
     * @return 已发布原文中可验证的称呼与覆盖章数
     */
    @Select("""
            WITH previous AS (
                SELECT RIGHT(REGEXP_REPLACE(rev.content, '[[:space:]]+$', ''), CHAR_LENGTH(#{ending})) AS tail
            """ + RELEASE_JOINS + VISIBLE_CHAPTERS + """
                ORDER BY rc.chapter_no DESC, ch.id DESC LIMIT 1
            ), cues AS (
                SELECT t.ord, t.term FROM JSON_TABLE(#{terms}, '$[*]' COLUMNS (
                    ord FOR ORDINALITY, term VARCHAR(64) PATH '$')) t
                WHERE (SELECT COUNT(*) FROM setting_entries s WHERE s.work_id = #{workId}
                    AND s.setting_type = 'character' AND s.entry_status = 'active' AND s.deleted = 0
                    AND (s.source_chapter_id IS NULL OR EXISTS (
                        SELECT 1 FROM chapters origin WHERE origin.id = s.source_chapter_id
                            AND origin.work_id = s.work_id
                            AND origin.deleted = 0 AND origin.chapter_no <= #{chapterNo}))
                    AND (s.name = t.term OR JSON_CONTAINS(s.aliases_json, JSON_QUOTE(t.term)))) <= 1
                    AND (#{minimumChapters} = 1 OR EXISTS (SELECT 1 FROM previous WHERE BINARY tail = BINARY #{ending}))
            ), visible AS (
                SELECT rel.id AS releaseId, ch.id AS chapterId, p.passage_text AS text
            """ + VISIBLE_PASSAGES + """
            )
            SELECT v.releaseId, c.term, COUNT(DISTINCT v.chapterId) AS chapters
            FROM cues c JOIN visible v ON LOCATE(BINARY c.term, BINARY v.text) > 0
            GROUP BY v.releaseId, c.term, c.ord HAVING chapters >= #{minimumChapters}
            ORDER BY chapters DESC, CHAR_LENGTH(c.term) DESC, c.ord
            """)
    List<Anchor> anchors(@Param("workId") long workId, @Param("chapterNo") int chapterNo,
            @Param("terms") String terms, @Param("expression") String expression,
            @Param("minimumChapters") int minimumChapters, @Param("ending") String ending);

    /**
     * 按单人或多人同段出现分组轮取过去正文，优先保留各人物独立经历的证据。
     *
     * @param workId 作品标识
     * @param chapterNo 已完成章节上限
     * @param releaseId 核实称呼时的正式版本
     * @param terms 已核实的称呼
     * @param expression 对应全文短语
     * @param ending 已有的上章结尾
     * @param directTexts 已直接命中的原文
     * @param limit 余下名额
     * @return 按组合轮次、人数、章号及原文位置排序的正文；score 为匹配称呼的位集合
     */
    @Select("""
            WITH hits AS (
                SELECT rel.id AS releaseId, rc.work_id AS workId, rc.chapter_id AS chapterId,
                       rc.chapter_no AS chapterNo, rev.id AS revisionId, rev.revision_no AS revisionNo,
                       p.start_offset AS startOffset, p.start_offset + CHAR_LENGTH(p.passage_text) AS endOffset,
                       p.passage_text AS text,
                       (SELECT BIT_OR(1 << (t.ord - 1)) FROM JSON_TABLE(#{terms}, '$[*]' COLUMNS (
                            ord FOR ORDINALITY, term VARCHAR(64) PATH '$')) t
                        WHERE LOCATE(BINARY t.term, BINARY p.passage_text) > 0) AS score
            """ + VISIBLE_PASSAGES + """
                    AND rel.id = #{releaseId} AND LOCATE(BINARY p.passage_text, BINARY #{ending}) = 0
                    AND NOT JSON_CONTAINS(#{directTexts}, JSON_QUOTE(p.passage_text))
            ), copies AS (
                SELECT hits.*, ROW_NUMBER() OVER (
                    PARTITION BY BINARY text ORDER BY chapterNo DESC, revisionId DESC, startOffset) AS copyNo
                FROM hits WHERE score > 0
            ), groups_ranked AS (
                SELECT copies.*, ROW_NUMBER() OVER (
                    PARTITION BY score ORDER BY chapterNo DESC, startOffset, revisionId) AS groupRank
                FROM copies WHERE copyNo = 1
            )
            SELECT releaseId, workId, chapterId, chapterNo, revisionId, revisionNo,
                   startOffset, endOffset, text, score FROM groups_ranked
            ORDER BY groupRank, BIT_COUNT(score), chapterNo DESC, startOffset, revisionId LIMIT #{limit}
            """)
    List<Hit> continuity(@Param("workId") long workId, @Param("chapterNo") int chapterNo,
            @Param("releaseId") long releaseId, @Param("terms") String terms,
            @Param("expression") String expression, @Param("ending") String ending,
            @Param("directTexts") String directTexts, @Param("limit") int limit);

    /** 称呼在同一生效发布、同一故事时点的原文支持度。 */
    record Anchor(long releaseId, String term, int chapters) {
    }

    /** 正式正文坐标是当前发布映射对应修订的零基 Unicode 字符半开区间。 */
    record Hit(long releaseId, long workId, long chapterId, int chapterNo, long revisionId,
            int revisionNo, int startOffset, int endOffset, String text, int score) {
    }
}
