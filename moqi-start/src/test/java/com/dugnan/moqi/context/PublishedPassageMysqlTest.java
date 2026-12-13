package com.dugnan.moqi.context;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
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
import com.dugnan.moqi.release.mapper.PublishedPassageEmbeddingMapper;
import com.dugnan.moqi.release.mapper.PublishedPassageEmbeddingMapper.Embedding;
import com.dugnan.moqi.release.mapper.StoryToolMapper;
import com.dugnan.moqi.release.mapper.StoryToolMapper.Scope;
import com.dugnan.moqi.release.mapper.StoryToolMapper.Source;

/**
 * @author dgn
 * @date 2026-12-10
 * @description 使用指定 QA MySQL 的真实分段、知识来源和发布切换验证跨章召回与只读补查边界。
 */
@EnabledIfEnvironmentVariable(named = "MOQI_208_MYSQL_DATABASE",
        matches = "moqi_(?:(?:issue|qa)_208(?:_[a-z0-9_]+)?|qa_225_[0-9a-f]{7,40})")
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
                var sources = session.getMapper(StoryToolMapper.class);
                assertThat(sources.current(work, foreign)).isNull();
                Scope frozen = sources.current(work, first);
                assertThat(frozen).isEqualTo(new Scope(work, first, r1, 1));
                assertThat(retriever.lookup(frozen, query, null, Duration.ofSeconds(2)))
                        .extracting(PublishedPassageRecall.Passage::revisionId).containsExactly(v1);
                switchRelease(connection, work, r1, v1, r2, v2);
                assertThat(retriever.lookup(frozen, query, null, Duration.ofSeconds(2))).isEmpty();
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
    void limitsKnowledgeToTheBoundReleaseRevisionChapterAndWork() throws SQLException {
        try (SqlSession session = session(false)) {
            Connection db = session.getConnection();
            try {
                long work = work(db);
                long other = work(db);
                long current = release(db, work, 2, true);
                long foreignRelease = release(db, other, 1, true);
                long visible = knowledge(db, work, current, 2, "旧港");
                knowledge(db, work, current, 9, "未来");
                knowledge(db, other, foreignRelease, 2, "别书");
                update(db, "UPDATE works SET current_story_release_id=? WHERE id=?", current, work);
                update(db, "UPDATE works SET current_story_release_id=? WHERE id=?", foreignRelease, other);
                long outside = revision(db, work, visible, 2, "废弃修订", "superseded");
                long old = release(db, work, 1, false);
                link(db, old, work, visible, 2, outside);
                long unbound = insert(db, """
                        INSERT INTO setting_entries(work_id,setting_type,name,content,source_chapter_id)
                        VALUES(?,'character','阿南','未绑定设定',?)
                        """, work, visible);
                var mapper = session.getMapper(StoryToolMapper.class);
                Scope scope = mapper.current(work, visible);
                assertThat(mapper.cards(scope, "阿南")).extracting(Source::excerpt).containsExactly("阿南：旧港");
                assertThat(mapper.cards(scope, "南先生")).extracting(Source::excerpt).containsExactly("阿南：旧港");
                assertThat(mapper.summary(scope, 2)).extracting(Source::excerpt).containsExactly("旧港摘要");
                assertThat(mapper.summary(scope, 9)).isEmpty();
                assertThat(mapper.openThreads(scope)).extracting(Source::excerpt).containsExactly("旧港原句");
                bindKnowledge(db, work, old, visible, outside, "setting", unbound);
                assertThat(mapper.cards(scope, "阿南")).extracting(Source::excerpt).containsExactly("阿南：旧港");
                update(db, "UPDATE story_release_knowledge_sources SET prose_revision_id=? WHERE release_id=?",
                        outside, current);
                assertThat(mapper.cards(scope, "阿南")).isEmpty();
                assertThat(mapper.summary(scope, 2)).isEmpty();
                assertThat(mapper.openThreads(scope)).isEmpty();
            } finally {
                session.rollback(true);
            }
        }
    }

    private long knowledge(Connection db, long work, long release, int number, String prefix) throws SQLException {
        long chapter = chapter(db, work, number);
        long revision = revision(db, work, chapter, 1, prefix + "原句。", "published");
        link(db, release, work, chapter, number, revision);
        long card = insert(db, """
                INSERT INTO setting_entries(work_id,setting_type,name,aliases_json,content,source_chapter_id)
                VALUES(?,'character','阿南',JSON_ARRAY('南先生'),?,?)
                """, work, prefix, chapter);
        long summary = insert(db, """
                INSERT INTO chapter_summaries(work_id,chapter_id,summary,summary_status)
                VALUES(?,?,?,'confirmed')
                """, work, chapter, prefix + "摘要");
        long thread = insert(db, """
                INSERT INTO foreshadowing_items(work_id,source_chapter_id,title,description,source_text)
                VALUES(?,?,'不应返回的标题','不应返回的回收计划',?)
                """, work, chapter, prefix + "原句");
        bindKnowledge(db, work, release, chapter, revision, "setting", card);
        bindKnowledge(db, work, release, chapter, revision, "chapter_summary", summary);
        bindKnowledge(db, work, release, chapter, revision, "foreshadowing", thread);
        return chapter;
    }

    private void bindKnowledge(Connection db, long work, long release, long chapter, long revision,
            String type, long id) throws SQLException {
        update(db, """
                INSERT INTO story_release_knowledge_sources(work_id,release_id,chapter_id,prose_revision_id,
                    knowledge_type,knowledge_id,source_status,active_marker) VALUES(?,?,?,?,?,?,'current',1)
                """, work, release, chapter, revision, type, id);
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

    @Test
    void hybridRanksOnlyVisibleVectorsAcrossSwitchAndRollback() throws SQLException {
        try (SqlSession session = session()) {
            Connection db = session.getConnection();
            long work = work(db);
            long foreign = work(db);
            try {
                long chapter = chapter(db, work, 1);
                long first = revision(db, work, chapter, 1, "祭扫旧坟", "published");
                long next = revision(db, work, chapter, 2, "拜访故友", "superseded");
                long current = release(db, work, 1, true);
                long alternate = release(db, work, 2, false);
                link(db, current, work, chapter, 1, first);
                link(db, alternate, work, chapter, 1, next);
                publish(db, work, current, 9, "未来远游");
                long other = release(db, foreign, 1, true);
                publish(db, foreign, other, 1, "他乡立碑");
                update(db, "UPDATE works SET current_story_release_id=? WHERE id=?", current, work);
                update(db, "UPDATE works SET current_story_release_id=? WHERE id=?", other, foreign);
                var vectors = session.getMapper(PublishedPassageEmbeddingMapper.class);
                var original = vectors.selectMissingVisiblePassages(work, 3, "qa:model", 1).get(0);
                byte[] encoded = Float16VectorCodec.encodeNormalized(new float[]{1});
                var stale = new Embedding(first, 0, original.contentHash(), original.text(), 1, encoded);
                update(db, "UPDATE chapter_prose_revisions SET content=?,content_hash=SHA2(?,256) WHERE id=?",
                        "家人旧照", "家人旧照", first);
                assertThat(vectors.insertIgnoreBatch("qa:model", List.of(stale))).isZero();
                update(db, "UPDATE chapter_prose_revisions SET content=?,content_hash=SHA2(?,256) WHERE id=?",
                        original.text(), original.text(), first);
                float[] query = {1f};
                for (long visibleWork : List.of(work, foreign)) {
                    storeVisibleVectors(vectors, visibleWork, query);
                }
                assertThat(vectors.frozenVectors(work, 3, current, "qa:model"))
                        .extracting(PublishedPassageEmbeddingMapper.VectorRow::revisionId).containsExactly(first);
                assertThat(vectors.frozenVectors(work, 3, alternate, "qa:model")).isEmpty();
                SemanticPassageIndex semantic = (w, cutoff, q) -> {
                    var visible = vectors.selectVisibleEmbeddings(w, cutoff, "qa:model");
                    return new SemanticPassageIndex.Result(new PublishedPassageRecall.SemanticSummary(
                            "active", "qa:model", visible.size(), 0, q), MysqlSemanticPassageIndex.rank(query, visible));
                };
                var hybrid = new PublishedPassageRetriever(session.getMapper(PublishedPassageMapper.class),
                        new ObjectMapper(), semantic);
                assertThat(hybrid.retrieve(work, 3, "节日").top5()).extracting(PublishedPassageRecall.Passage::revisionId)
                        .containsExactly(first);
                switchRelease(db, work, current, first, alternate, next);
                storeVisibleVectors(vectors, work, query);
                assertThat(hybrid.retrieve(work, 3, "节日").top5()).extracting(PublishedPassageRecall.Passage::revisionId)
                        .containsExactly(next);
                switchRelease(db, work, alternate, next, current, first);
                assertThat(hybrid.retrieve(work, 3, "节日").top5()).extracting(PublishedPassageRecall.Passage::revisionId)
                        .containsExactly(first);
            } finally {
                removeWork(db, foreign);
                removeWork(db, work);
            }
        }
    }

    private void storeVisibleVectors(PublishedPassageEmbeddingMapper mapper, long work, float[] unit) {
        var rows = mapper.selectMissingVisiblePassages(work, 100, "qa:model", 32).stream()
                .map(p -> new Embedding(p.revisionId(), p.startOffset(), p.contentHash(), p.text(),
                        unit.length, Float16VectorCodec.encodeNormalized(unit))).toList();
        assertThat(mapper.insertIgnoreBatch("qa:model", rows)).isEqualTo(rows.size());
        assertThat(mapper.insertIgnoreBatch("qa:model", rows)).isZero();
    }

    private SqlSession session() {
        return session(true);
    }

    private SqlSession session(boolean autoCommit) {
        String schema = System.getenv("MOQI_208_MYSQL_DATABASE");
        String url = "jdbc:mysql://127.0.0.1:3306/" + schema + "?allowPublicKeyRetrieval=true&useSSL=false";
        var dataSource = new UnpooledDataSource("com.mysql.cj.jdbc.Driver", url,
                System.getenv().getOrDefault("MOQI_208_MYSQL_USER", "root"),
                System.getenv().getOrDefault("MOQI_208_MYSQL_PASSWORD", ""));
        var configuration = new Configuration(new Environment("test", new JdbcTransactionFactory(), dataSource));
        configuration.setLocalCacheScope(LocalCacheScope.STATEMENT);
        configuration.addMapper(PublishedPassageMapper.class);
        configuration.addMapper(PublishedPassageEmbeddingMapper.class);
        configuration.addMapper(StoryToolMapper.class);
        return new SqlSessionFactoryBuilder().build(configuration).openSession(autoCommit);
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
