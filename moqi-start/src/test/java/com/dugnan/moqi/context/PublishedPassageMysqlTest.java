package com.dugnan.moqi.context;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.UUID;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.ibatis.datasource.unpooled.UnpooledDataSource;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.LocalCacheScope;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import com.dugnan.moqi.release.mapper.PublishedPassageMapper;

/**
 * @author dgn
 * @date 2026-12-10
 * @description 在指定 QA MySQL 上通过真实分段索引和发布版本切换验证跨章召回边界。
 */
@EnabledIfEnvironmentVariable(named = "MOQI_208_MYSQL_DATABASE", matches = "moqi_(?:issue|qa)_208(?:_[a-z0-9_]+)?")
class PublishedPassageMysqlTest {

    @Test
    void retrievesOnlyTheEffectiveWorkRevisionAndStoryTimeIncludingAfterRollback() throws SQLException {
        try (SqlSession session = session()) {
            Connection connection = session.getConnection();
            var retriever = new PublishedPassageRetriever(session.getMapper(PublishedPassageMapper.class),
                    new ObjectMapper());
            long work = work(connection);
            long otherWork = work(connection);
            try {
                long first = chapter(connection, work, 1);
                long future = chapter(connection, work, 18);
                long foreign = chapter(connection, otherWork, 1);
                String prefix = "旧港潮声。".repeat(80) + "🗝\r\n";
                String original = "黄铜钥匙交给了瞭望员。";
                long v1 = revision(connection, work, first, 1, prefix + original, "published");
                long v2 = revision(connection, work, first, 2, "黄铜钥匙交给了测绘员。", "superseded");
                long v3 = revision(connection, work, first, 3, "黄铜钥匙交给了医师。", "draft");
                long late = revision(connection, work, future, 1, "黄铜钥匙交给了城主。", "published");
                long foreignId = revision(connection, otherWork, foreign, 1, "黄铜钥匙交给了守桥人。", "published");
                long r1 = release(connection, work, 1, true);
                long r2 = release(connection, work, 2, false);
                long other = release(connection, otherWork, 1, true);
                link(connection, r1, work, first, 1, v1);
                link(connection, r1, work, future, 18, late);
                link(connection, r2, work, first, 1, v2);
                link(connection, other, otherWork, foreign, 1, foreignId);
                update(connection, "UPDATE works SET current_story_release_id=? WHERE id=?", other, otherWork);

                String query = "谁拿到了黄铜钥匙？";
                assertThat(retriever.retrieve(work, 3, query).top5()).isEmpty();
                update(connection, "UPDATE works SET current_story_release_id=? WHERE id=?", r1, work);
                var firstRanking = retriever.retrieve(work, 3, query).top5();
                assertThat(firstRanking).singleElement().satisfies(hit -> {
                    assertThat(hit.text()).isEqualTo(original);
                    assertThat(hit.startOffset()).isEqualTo(prefix.codePointCount(0, prefix.length()));
                    assertThat(hit.revisionId()).isEqualTo(v1);
                    assertThat(hit.rank()).isOne();
                });
                assertThat(retriever.retrieve(work, 18, query).top5())
                        .extracting(PublishedPassageRecall.Passage::revisionId)
                        .containsExactlyInAnyOrder(v1, late);
                switchRelease(connection, work, r1, v1, r2, v2);
                assertThat(retriever.retrieve(work, 3, query).top5())
                        .extracting(PublishedPassageRecall.Passage::revisionId)
                        .containsExactly(v2).doesNotContain(v3, late, foreignId);
                switchRelease(connection, work, r2, v2, r1, v1);
                assertThat(retriever.retrieve(work, 3, query).top5()).isEqualTo(firstRanking);
            } finally {
                removeWork(connection, otherWork);
                removeWork(connection, work);
            }
        }
    }

    @Test
    void fillsPronounOnlyGenerationWithDistinctCharacterHistoriesInsideTheEffectiveRelease() throws SQLException {
        try (SqlSession session = session()) {
            Connection db = session.getConnection();
            var retriever = new PublishedPassageRetriever(session.getMapper(PublishedPassageMapper.class),
                    new ObjectMapper());
            long work = work(db);
            long otherWork = work(db);
            try {
                long release = release(db, work, 1, true);
                long other = release(db, otherWork, 1, true);
                String task = "她们轮流歇息。";
                String ending = "程槐问：“歇会儿？”午后沈栎点头。";
                String personal = "程槐只能用左手敲钟。";
                long oldChapter = chapter(db, work, 1);
                long old = revision(db, work, oldChapter, 1, "海雾沉沉。".repeat(10000) + "\n" + personal, "published");
                link(db, release, work, oldChapter, 1, old);
                long retired = revision(db, work, oldChapter, 2, "程槐双手都能敲钟。", "superseded");
                publish(db, work, release, 2, "沈栎只能辨认近处的旗号。");
                for (int chapter = 3; chapter <= 8; chapter++) {
                    publish(db, work, release, chapter, "程槐陪沈栎检查第" + chapter + "间库房。");
                }
                long direct = publish(db, work, release, 9, "轮流记账是管事的主意。");
                long previous = publish(db, work, release, 10, ending);
                long current = publish(db, work, release, 11, "程槐更换了铜锤。");
                long future = publish(db, work, release, 12, "沈栎弄丢了望远镜。");
                long foreign = publish(db, otherWork, other, 1, "程槐走向新钟。");
                update(db, "UPDATE works SET current_story_release_id=? WHERE id=?", release, work);
                update(db, "UPDATE works SET current_story_release_id=? WHERE id=?", other, otherWork);
                var result = retriever.retrieveForGeneration(work, 11, task, List.of(), ending);
                assertThat(result.top5()).hasSize(5);
                assertThat(result.top5().get(0).revisionId()).isEqualTo(direct);
                assertThat(result.top5()).extracting(PublishedPassageRecall.Passage::revisionId)
                        .contains(old).doesNotContain(previous, current, future, foreign, retired);
                assertThat(result.top5()).extracting(PublishedPassageRecall.Passage::text).contains(personal);
                assertThat(result.continuity().basis()).isEqualTo("previous_ending_recurring_subjects");
                assertThat(result.continuity().directCount()).isEqualTo(1);
                assertThat(result.continuity().anchors()).extracting(PublishedPassageRecall.Cue::term)
                        .containsExactlyInAnyOrder("程槐", "沈栎");
                assertThat(result.continuity().matches()).anyMatch(match -> match.anchors().equals(List.of("程槐")));
                assertThat(retriever.retrieveForGeneration(work, 11, task, List.of(), "陌客说起了旧时光。")
                        .continuity()).isNull();
                assertThat(retriever.retrieveForGeneration(work, 11, task, List.of(), "程槐说这是未采纳草稿。")
                        .continuity()).isNull();
                assertThat(retriever.retrieveForGeneration(work, 11, "描写海浪", List.of(), ending).continuity()).isNull();
                assertThat(retriever.retrieveForGeneration(work, 11, task,
                        List.of("程槐", "沈栎", "阿远", "小余"), ending).continuity()).isNull();
                assertThat(retriever.retrieveForGeneration(work, 11, task, List.of("小余"), ending)
                        .continuity()).isNull();
                for (String name : List.of("程槐", "程先生")) {
                    update(db, "INSERT INTO setting_entries(work_id,setting_type,name,aliases_json,content) "
                            + "VALUES(?,'character',?,JSON_ARRAY('程槐'),'值班员')", work, name);
                }
                var ambiguous = retriever.retrieveForGeneration(work, 11, task, List.of("程槐"), ending);
                assertThat(ambiguous.continuity()).isNull();
                update(db, "UPDATE setting_entries SET source_chapter_id=(SELECT chapter_id FROM "
                        + "chapter_prose_revisions WHERE id=?) WHERE work_id=? AND name='程先生'", future, work);
                assertThat(retriever.retrieveForGeneration(work, 11, task, List.of("程槐"), ending)
                        .continuity().basis()).isEqualTo("scene_participants");
                long alternate = release(db, work, 2, false);
                link(db, alternate, work, oldChapter, 1, retired);
                switchRelease(db, work, release, old, alternate, retired);
                assertThat(retriever.retrieveForGeneration(work, 11, task, List.of(), ending).top5()).isEmpty();
                switchRelease(db, work, alternate, retired, release, old);
                update(db, "DELETE FROM setting_entries WHERE work_id=?", work);
                assertThat(retriever.retrieveForGeneration(work, 11, task, List.of(), ending)).isEqualTo(result);
            } finally {
                removeWork(db, otherWork);
                removeWork(db, work);
            }
        }
    }

    private SqlSession session() {
        String schema = System.getenv("MOQI_208_MYSQL_DATABASE");
        String url = "jdbc:mysql://127.0.0.1:3306/" + schema + "?allowPublicKeyRetrieval=true&useSSL=false";
        var dataSource = new UnpooledDataSource("com.mysql.cj.jdbc.Driver", url,
                System.getenv().getOrDefault("MOQI_208_MYSQL_USER", "root"),
                System.getenv().getOrDefault("MOQI_208_MYSQL_PASSWORD", ""));
        var configuration = new Configuration(new Environment("test", new JdbcTransactionFactory(), dataSource));
        configuration.setLocalCacheScope(LocalCacheScope.STATEMENT);
        configuration.addMapper(PublishedPassageMapper.class);
        return new SqlSessionFactoryBuilder().build(configuration).openSession(true);
    }

    private long publish(Connection db, long work, long release, int number, String text) throws SQLException {
        long chapter = chapter(db, work, number);
        long revision = revision(db, work, chapter, 1, text, "published");
        link(db, release, work, chapter, number, revision);
        return revision;
    }

    private long work(Connection db) throws SQLException {
        return insert(db, "INSERT INTO works(title) VALUES (?)", "QA208-passages-" + UUID.randomUUID());
    }

    private long chapter(Connection db, long work, int number) throws SQLException {
        return insert(db, "INSERT INTO chapters(work_id,title,chapter_no,content) VALUES(?,'测试',?,'')", work, number);
    }

    private long revision(Connection db, long work, long chapter, int no, String text, String status)
            throws SQLException {
        return insert(db, """
                INSERT INTO chapter_prose_revisions(work_id,chapter_id,revision_no,revision_origin,revision_status,
                    content,content_hash,idempotency_key,created_by) VALUES(?,?,?,'manual',?,?,SHA2(?,256),?,'qa')
                """, work, chapter, no, status, text, text, "qa-" + no);
    }

    private long release(Connection db, long work, int no, boolean current) throws SQLException {
        return insert(db, """
                INSERT INTO story_releases(work_id,release_no,release_status,current_marker,release_hash,
                    idempotency_key,confirmed_by,confirmed_at) VALUES(?,?,?,?,SHA2(?,256),?,'qa',NOW())
                """, work, no, current ? "current" : "superseded", current ? 1 : null, "release-" + no, "qa-" + no);
    }

    private void link(Connection db, long release, long work, long chapter, int no, long revision) throws SQLException {
        update(db, """
                INSERT INTO story_release_chapters(release_id,work_id,chapter_id,chapter_no,
                    prose_revision_id,content_hash)
                SELECT ?,?,?,?,?,content_hash FROM chapter_prose_revisions WHERE id=?
                """, release, work, chapter, no, revision, revision);
    }

    private void switchRelease(Connection db, long work, long oldRelease, long oldRevision, long newRelease,
            long newRevision) throws SQLException {
        update(db, "UPDATE story_releases SET current_marker=NULL, release_status='superseded' WHERE id=?", oldRelease);
        update(db, "UPDATE story_releases SET current_marker=1, release_status='current' WHERE id=?", newRelease);
        update(db, "UPDATE chapter_prose_revisions SET revision_status='superseded' WHERE id=?", oldRevision);
        update(db, "UPDATE chapter_prose_revisions SET revision_status='published' WHERE id=?", newRevision);
        update(db, "UPDATE works SET current_story_release_id=? WHERE id=?", newRelease, work);
    }

    private void removeWork(Connection db, long work) throws SQLException {
        update(db, "DELETE FROM setting_entries WHERE work_id=?", work);
        update(db, "UPDATE works SET current_story_release_id=NULL WHERE id=?", work);
        update(db, "DELETE FROM story_release_chapters WHERE work_id=?", work);
        update(db, "DELETE FROM story_releases WHERE work_id=?", work);
        update(db, "DELETE FROM chapter_prose_revisions WHERE work_id=?", work);
        update(db, "DELETE FROM chapters WHERE work_id=?", work);
        update(db, "DELETE FROM works WHERE id=?", work);
    }

    private long insert(Connection db, String sql, Object... args) throws SQLException {
        try (PreparedStatement stmt = db.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
            bind(stmt, args);
            stmt.executeUpdate();
            try (ResultSet keys = stmt.getGeneratedKeys()) {
                assertThat(keys.next()).isTrue();
                return keys.getLong(1);
            }
        }
    }

    private void update(Connection db, String sql, Object... args) throws SQLException {
        try (PreparedStatement stmt = db.prepareStatement(sql)) {
            bind(stmt, args);
            stmt.executeUpdate();
        }
    }

    private void bind(PreparedStatement stmt, Object[] args) throws SQLException {
        for (int i = 0; i < args.length; i++) {
            stmt.setObject(i + 1, args[i]);
        }
    }
}
