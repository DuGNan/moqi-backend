package com.dugnan.moqi.chapter.workflow;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.dugnan.moqi.agent.dto.AgentRuntimeModels.AgentStepExecutionContext;
import com.dugnan.moqi.chapter.dto.GenerationEvaluationModels.EvaluationFinding;
import com.dugnan.moqi.chapter.entity.BoundedChapterRevisionEntity;
import com.dugnan.moqi.chapter.entity.ChapterGenerationEntity;
import com.dugnan.moqi.chapter.entity.ChapterGenerationEvaluationReportEntity;
import com.dugnan.moqi.chapter.mapper.BoundedChapterRevisionMapper;
import com.dugnan.moqi.chapter.mapper.ChapterGenerationEvaluationReportMapper;
import com.dugnan.moqi.chapter.mapper.ChapterGenerationMapper;
import com.dugnan.moqi.chapter.service.GenerationRetryMetadataResolver;
import com.dugnan.moqi.chapter.service.impl.GenerationEvaluationServiceImpl;
import com.dugnan.moqi.config.service.UserConfigService;
import com.dugnan.moqi.llm.LlmExecutionConfig;
import com.dugnan.moqi.llm.LlmProvider;
import com.dugnan.moqi.llm.LlmProviderFactory;
import com.dugnan.moqi.llm.LlmRequest;
import com.dugnan.moqi.llm.LlmResponse;

/**
 * @author dgn
 * @date 2026-12-09
 * @description 以真实事务和报告映射验证整章反思各分支、重放和初稿保留。
 */
class ChapterGenerationReflectionTransactionTest {
    private static final String INITIAL = "他收好信，独自走出码头。";
    private static final String REVISED = "他认出了旧友的印记，收好信，独自走出码头。";
    private static final String FINISH = "finalize_generation";
    private final ObjectMapper json = new ObjectMapper();
    private final LlmProvider provider = mock(LlmProvider.class);
    private JdbcTemplate jdbc;
    private ChapterGenerationReflectionCoordinator coordinator;
    private ChapterGenerationMapper generations;
    private GenerationEvaluationServiceImpl reports;
    private ChapterGenerationEntity generation;

    @BeforeEach
    void setUp() throws Exception {
        var data = new JdbcDataSource();
        data.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        jdbc = new JdbcTemplate(data);
        createTable("chapter_generations", ChapterGenerationEntity.class);
        createTable("chapter_generation_evaluation_reports", ChapterGenerationEvaluationReportEntity.class);
        createTable("bounded_chapter_revisions", BoundedChapterRevisionEntity.class);
        jdbc.execute("CREATE UNIQUE INDEX generation_round ON bounded_chapter_revisions(source_generation_id)");
        var config = new MybatisConfiguration();
        config.addMapper(ChapterGenerationMapper.class);
        config.addMapper(ChapterGenerationEvaluationReportMapper.class);
        config.addMapper(BoundedChapterRevisionMapper.class);
        var factory = new MybatisSqlSessionFactoryBean();
        factory.setDataSource(data);
        factory.setConfiguration(config);
        var session = new SqlSessionTemplate(factory.getObject());
        generations = session.getMapper(ChapterGenerationMapper.class);
        var revisions = session.getMapper(BoundedChapterRevisionMapper.class);
        reports = new GenerationEvaluationServiceImpl(generations, null,
                session.getMapper(ChapterGenerationEvaluationReportMapper.class), null, revisions, null, json,
                null, null, null, mock(GenerationRetryMetadataResolver.class));
        var providers = mock(LlmProviderFactory.class);
        var roles = mock(UserConfigService.class);
        when(roles.requireAvailableExecutionConfig(any())).thenReturn(mock(LlmExecutionConfig.class));
        when(providers.createObserved(any(), any())).thenReturn(provider);
        var evaluator = new GenerationEvaluationWorkflowDefinition(reports, providers, roles, json);
        coordinator = new ChapterGenerationReflectionCoordinator(reports, evaluator,
                mock(ChapterGenerationModelInvoker.class, org.mockito.Mockito.CALLS_REAL_METHODS),
                revisions, generations, providers, roles, json, new TransactionTemplate(new DataSourceTransactionManager(data)));
        generation = new ChapterGenerationEntity();
        generation.setWorkId(1L);
        generation.setChapterId(2L);
        generation.setGenerationStatus("running");
        generation.setGeneratedContent(INITIAL);
        generation.setGenerationModelCallId(17L);
        generation.setBasisSnapshotJson(json.writeValueAsString(Map.of("chapterGenerationBrief",
                Map.of("content", "结尾必须认出旧友印记", "hardConstraints", List.of(Map.of("requirement", "认出旧友印记"))))));
        generation.setVersion(0);
        generation.setDeleted(0);
        generations.insert(generation);
    }

    @Test
    void initialPassIsReusedAfterMaterialization() throws Exception {
        when(provider.generate(any())).thenReturn(evaluation(List.of()));
        assertThat(step("reflect_evaluate")).isEqualTo(FINISH);
        assertThat(step("reflect_evaluate")).isEqualTo(FINISH);
        preview();
        assertThat(reports.createAutomatic(2L, generation.getId()).conclusion()).isEqualTo("pass");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM bounded_chapter_revisions", Integer.class)).isZero();
        verify(provider).generate(any());
    }

    @Test
    void promotesExactlyOnePatchAfterIndependentPass() throws Exception {
        when(provider.generate(any())).thenReturn(evaluation(List.of(finding("hard_constraint_omission", 0.95))),
                patch(REVISED), evaluation(List.of()));
        assertThat(step("reflect_evaluate")).isEqualTo("reflect_revise");
        assertThat(step("reflect_revise")).isEqualTo("reflect_re_evaluate");
        assertThat(step("reflect_revise")).isEqualTo("reflect_re_evaluate");
        assertThat(current().getGeneratedContent()).isEqualTo(INITIAL);
        assertThat(step("reflect_re_evaluate")).isEqualTo(FINISH);
        assertThat(step("reflect_re_evaluate")).isEqualTo(FINISH);
        assertThat(current().getGeneratedContent()).isEqualTo(REVISED);
        assertThat(current().getGenerationModelCallId()).isEqualTo(17);
        assertThat(column("initial_content")).isEqualTo(INITIAL);
        assertThat(column("revised_content")).isEqualTo(REVISED);
        assertThat(column("revision_status")).isEqualTo("candidate_ready");
        preview();
        assertThat(reports.createAutomatic(2L, generation.getId()).revisionAttempt()).isOne();
        var requests = org.mockito.ArgumentCaptor.forClass(LlmRequest.class);
        verify(provider, times(3)).generate(requests.capture());
        assertThat(requests.getAllValues().get(1).messages().get(1).content())
                .contains("结尾必须认出旧友印记", INITIAL, "定位原句").doesNotContain("{", "hard_constraint_omission");
    }

    @Test
    void blockedReviewPreservesBothDraftsAndSelectsInitialReport() throws Exception {
        when(provider.generate(any())).thenReturn(evaluation(List.of(finding("hard_constraint_omission", 0.95))),
                patch(REVISED), evaluation(List.of(finding("planning_change", 1))));
        assertThat(step("reflect_evaluate")).isEqualTo("reflect_revise");
        assertThat(step("reflect_revise")).isEqualTo("reflect_re_evaluate");
        assertThat(step("reflect_re_evaluate")).isEqualTo(FINISH);
        assertThat(column("revision_status")).isEqualTo("needs_human");
        assertThat(column("revised_content")).isEqualTo(REVISED);
        assertThat(current().getGeneratedContent()).isEqualTo(INITIAL);
        preview();
        assertThat(reports.latest(2L, generation.getId(), null).revisionAttempt()).isZero();
        assertThat(reports.createAutomatic(2L, generation.getId()).conclusion()).isEqualTo("needs_revision");
        verify(provider, times(3)).generate(any());
    }

    @Test
    void promotionRollsBackIfAuditWriteFailsAndReusesReadyReview() throws Exception {
        when(provider.generate(any())).thenReturn(evaluation(List.of(finding("hard_constraint_omission", 0.95))),
                patch(REVISED), evaluation(List.of()));
        step("reflect_evaluate");
        step("reflect_revise");
        jdbc.execute("ALTER TABLE bounded_chapter_revisions ADD CONSTRAINT block_promotion "
                + "CHECK (revision_status <> 'candidate_ready')");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> step("reflect_re_evaluate"))
                .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
        assertThat(current().getGeneratedContent()).isEqualTo(INITIAL);
        assertThat(column("revision_status")).isEqualTo("re_evaluating");
        jdbc.execute("ALTER TABLE bounded_chapter_revisions DROP CONSTRAINT block_promotion");
        assertThat(step("reflect_re_evaluate")).isEqualTo(FINISH);
        assertThat(current().getGeneratedContent()).isEqualTo(REVISED);
        verify(provider, times(3)).generate(any());
    }

    @Test
    void invalidPatchFallsBackWithoutSecondRound() throws Exception {
        when(provider.generate(any())).thenReturn(evaluation(List.of(finding("hard_constraint_omission", 0.95))),
                patch("# 标题"));
        assertThat(step("reflect_evaluate")).isEqualTo("reflect_revise");
        assertThat(step("reflect_revise")).isEqualTo(FINISH);
        assertThat(step("reflect_revise")).isEqualTo(FINISH);
        assertThat(column("stop_reason")).isEqualTo("auto_revision_failed_fallback_initial");
        assertThat(column("revised_content")).isEqualTo("# 标题");
        assertThat(current().getGeneratedContent()).isEqualTo(INITIAL);
        verify(provider, times(2)).generate(any());
    }

    @Test
    void failedReevaluationKeepsBothDraftsAndLinksFailedReport() throws Exception {
        when(provider.generate(any())).thenReturn(evaluation(List.of(finding("hard_constraint_omission", 0.95))),
                patch(REVISED)).thenThrow(new IllegalStateException("评价响应不可读"));
        assertThat(step("reflect_evaluate")).isEqualTo("reflect_revise");
        assertThat(step("reflect_revise")).isEqualTo("reflect_re_evaluate");
        assertThat(step("reflect_re_evaluate")).isEqualTo(FINISH);
        assertThat(column("stop_reason")).isEqualTo("re_evaluation_failed");
        assertThat(column("result_report_id")).isNotNull();
        assertThat(column("revised_content")).isEqualTo(REVISED);
        assertThat(current().getGeneratedContent()).isEqualTo(INITIAL);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"source_conflict", "planning_change", "low", "budget"})
    void humanBoundaryNeverCallsProseModel(String category) throws Exception {
        EvaluationFinding finding = finding(category, "low".equals(category) ? 0.65 : 0.95);
        when(provider.generate(any())).thenReturn(evaluation(java.util.Collections.nCopies("budget".equals(category) ? 11 : 1, finding)));
        assertThat(step("reflect_evaluate")).isEqualTo(FINISH);
        assertThat(column("revision_status")).isEqualTo("needs_human");
        assertThat(column("revision_attempt")).isEqualTo("0");
        verify(provider).generate(any());
    }

    private EvaluationFinding finding(String category, double confidence) {
        return new EvaluationFinding("ending", category, "blocking", confidence, "llm", null,
                "独自走出码头。", null, "结尾缺少辨认", "补上辨认动作", "认出旧友印记", "结尾", true, true);
    }

    private LlmResponse evaluation(List<EvaluationFinding> findings) {
        return new LlmResponse(null, json.valueToTree(Map.of("findings", findings)), null);
    }

    private LlmResponse patch(String content) {
        return new LlmResponse(null, json.valueToTree(Map.of("revisionContent", content)), null);
    }

    private String step(String step) {
        return coordinator.execute(step, current(), new AgentStepExecutionContext(1L, 2L, step, 1, "test",
                Map.of("generationId", generation.getId()), Map.of(), Map.of(), null)).nextStepKey();
    }

    private ChapterGenerationEntity current() {
        return generations.selectById(generation.getId());
    }

    private String column(String column) {
        return jdbc.queryForObject("SELECT " + column + " FROM bounded_chapter_revisions", String.class);
    }

    private void preview() {
        jdbc.update("UPDATE chapter_generations SET generation_status='preview', version=version+1 WHERE id=?", generation.getId());
    }

    private void createTable(String table, Class<?> entityType) {
        List<String> columns = new ArrayList<>();
        for (Class<?> type = entityType; type != Object.class; type = type.getSuperclass()) {
            for (Field field : type.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers())) {
                    continue;
                }
                String name = field.getName().replaceAll("([a-z])([A-Z])", "$1_$2").toLowerCase();
                String sqlType = field.getType() == Long.class ? "BIGINT"
                        : field.getType() == Integer.class ? "INT"
                        : field.getType() == String.class ? "VARCHAR(100000)" : "TIMESTAMP";
                columns.add("id".equals(name) ? "id BIGINT AUTO_INCREMENT PRIMARY KEY" : name + " " + sqlType);
            }
        }
        jdbc.execute("CREATE TABLE " + table + " (" + String.join(", ", columns) + ")");
    }
}
