package com.dugnan.moqi.chapter.workflow;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import com.dugnan.moqi.agent.dto.AgentRuntimeModels.AgentStepExecutionContext;
import com.dugnan.moqi.agent.dto.AgentRuntimeModels.AgentStepResult;
import com.dugnan.moqi.chapter.dto.GenerationEvaluationModels.EvaluationFinding;
import com.dugnan.moqi.chapter.dto.GenerationEvaluationModels.EvaluationReportView;
import com.dugnan.moqi.chapter.entity.BoundedChapterRevisionEntity;
import com.dugnan.moqi.chapter.entity.ChapterGenerationEntity;
import com.dugnan.moqi.chapter.mapper.BoundedChapterRevisionMapper;
import com.dugnan.moqi.chapter.mapper.ChapterGenerationMapper;
import com.dugnan.moqi.chapter.service.impl.GenerationEvaluationServiceImpl;
import com.dugnan.moqi.config.service.UserConfigService;
import com.dugnan.moqi.llm.LlmCallContext;
import com.dugnan.moqi.llm.LlmMessage;
import com.dugnan.moqi.llm.LlmOptions;
import com.dugnan.moqi.llm.LlmProvider;
import com.dugnan.moqi.llm.LlmProviderException;
import com.dugnan.moqi.llm.LlmProviderFactory;
import com.dugnan.moqi.llm.LlmRequest;
import com.dugnan.moqi.llm.LlmResponse;
import com.dugnan.moqi.llm.LlmResponseFormat;
import com.dugnan.moqi.llm.LlmRole;
import com.dugnan.moqi.llm.ModelTaskRole;

/**
 * @author dgn
 * @date 2026-12-09
 * @description 在整章候选物化前冻结修订单、执行唯一一次定向修补并按独立复评结果原子晋升。
 */
@Component
public class ChapterGenerationReflectionCoordinator {
    static final String EVALUATE = "reflect_evaluate";
    static final String REVISE = "reflect_revise";
    static final String REVIEW = "reflect_re_evaluate";
    private static final String FINISH = ChapterGenerationStepPlanner.FINALIZE;
    private static final String HUMAN = "needs_human";
    private static final String REVIEWING = "re_evaluating";
    private static final String RUNNING = "running";
    private static final String READY = "ready";
    private static final String QUEUED = "queued";
    private static final String REVISION_ATTEMPT = "revision_attempt";
    private static final String REVISION_CONTENT = "revisionContent";
    private static final int MAX_LENGTH = 50000;
    private static final double MIN_LENGTH_RATIO = 0.6D;
    private static final int MAX_FINDINGS = 10;
    private final GenerationEvaluationServiceImpl reports;
    private final GenerationEvaluationWorkflowDefinition evaluator;
    private final ChapterGenerationModelInvoker prose;
    private final BoundedChapterRevisionMapper revisions;
    private final ChapterGenerationMapper generations;
    private final LlmProviderFactory providers;
    private final UserConfigService configs;
    private final ObjectMapper json;
    private final TransactionTemplate transactions;

    private static final Logger LOGGER = LoggerFactory.getLogger(ChapterGenerationReflectionCoordinator.class);

    public ChapterGenerationReflectionCoordinator(
            GenerationEvaluationServiceImpl reports,
            GenerationEvaluationWorkflowDefinition evaluator,
            ChapterGenerationModelInvoker prose,
            BoundedChapterRevisionMapper revisions,
            ChapterGenerationMapper generations,
            LlmProviderFactory providers,
            UserConfigService configs,
            ObjectMapper json,
            TransactionTemplate transactions) {
        this.reports = reports;
        this.evaluator = evaluator;
        this.prose = prose;
        this.revisions = revisions;
        this.generations = generations;
        this.providers = providers;
        this.configs = configs;
        this.json = json;
        this.transactions = transactions;
    }

    static boolean isStep(String step) {
        return EVALUATE.equals(step) || REVISE.equals(step) || REVIEW.equals(step);
    }

    AgentStepResult execute(String step, ChapterGenerationEntity generation, AgentStepExecutionContext context) {
        BoundedChapterRevisionEntity revision = revisions.selectOne(new LambdaQueryWrapper<BoundedChapterRevisionEntity>()
                .eq(BoundedChapterRevisionEntity::getSourceGenerationId, generation.getId()));
        String next = FINISH;
        if (revision == null && EVALUATE.equals(step)) {
            next = evaluateInitial(generation, context);
        } else if (revision != null && BoundedChapterRevisionEntity.AUTO_REFLECTION.equals(revision.getTriggerMode())) {
            if (RUNNING.equals(revision.getRevisionStatus()) && !REVIEW.equals(step)) {
                next = EVALUATE.equals(step) ? REVISE : revise(generation, revision, context);
            } else if (REVIEWING.equals(revision.getRevisionStatus())) {
                if (REVIEW.equals(step)) {
                    review(generation, revision, context);
                } else {
                    next = REVIEW;
                }
            }
        }
        return AgentStepResult.completed(Map.of("generationId", generation.getId()), Map.of(), next);
    }

    private EvaluationReportView evaluate(ChapterGenerationEntity generation, int attempt,
            AgentStepExecutionContext context) {
        EvaluationReportView report = reports.reflectionReport(generation.getId(), attempt);
        if (QUEUED.equals(report.reportStatus()) || RUNNING.equals(report.reportStatus())) {
            try {
                evaluator.evaluateReflection(report.id(), context);
            } catch (RuntimeException failure) {
                LOGGER.warn("整章反思评价失败 reportId={} type={}", report.id(), failure.getClass().getSimpleName());
                reports.fail(report.id());
            }
            return reports.get(generation.getChapterId(), generation.getId(), report.id());
        }
        return report;
    }

    static boolean accepted(EvaluationReportView report) {
        return READY.equals(report.reportStatus())
                && ("pass".equals(report.conclusion()) || "warning".equals(report.conclusion()))
                && report.findings().stream().noneMatch(f -> Boolean.TRUE.equals(f.blocksAcceptance()));
    }

    private String evaluateInitial(ChapterGenerationEntity generation, AgentStepExecutionContext context) {
        EvaluationReportView report = evaluate(generation, 0, context);
        if (accepted(report)) {
            return FINISH;
        }
        List<EvaluationFinding> blocking = report.findings().stream()
                .filter(f -> Boolean.TRUE.equals(f.blocksAcceptance())).toList();
        String stop = stopReason(report, blocking, generation.getGeneratedContent());
        BoundedChapterRevisionEntity revision = new BoundedChapterRevisionEntity();
        revision.setTriggerMode(BoundedChapterRevisionEntity.AUTO_REFLECTION);
        revision.setIdempotencyKey("auto-reflection:" + generation.getId());
        revision.setChapterId(generation.getChapterId());
        revision.setWorkId(generation.getWorkId());
        revision.setAiTaskId(generation.getAiTaskId());
        revision.setAgentRunId(context.runId());
        revision.setSourceGenerationId(generation.getId());
        revision.setSourceReportId(report.id());
        revision.setRevisionAttempt(0);
        revision.setInitialContent(generation.getGeneratedContent());
        revision.setSourceContentHash(report.contentHash());
        revision.setRevisionStatus(stop == null ? RUNNING : HUMAN);
        revision.setStopReason(stop);
        revision.setFindingKeysJson(serialize(blocking.stream().map(EvaluationFinding::issueKey).toList()));
        revision.setRevisionBriefJson(serialize(Map.of("instructions", instructions(blocking))));
        revision.setDeleted(0);
        revision.setVersion(0);
        revisions.insert(revision);
        return stop == null ? REVISE : FINISH;
    }

    static String stopReason(EvaluationReportView report, List<EvaluationFinding> findings, String content) {
        if (!READY.equals(report.reportStatus()) || findings.isEmpty()) {
            return "initial_evaluation_failed";
        }
        if (findings.size() > MAX_FINDINGS) {
            return "finding_budget_exceeded";
        }
        for (EvaluationFinding finding : findings) {
            if (Set.of("source_conflict", "planning_change", "authority_change").contains(finding.category())) {
                return finding.category();
            }
            if (!Boolean.TRUE.equals(finding.suitableForAutoRevision()) || finding.confidence() < 0.8D
                    || finding.evidenceRange() == null || finding.evidenceRange().isBlank()
                    || !content.contains(finding.evidenceRange())) {
                return "requires_human_decision";
            }
        }
        return "needs_revision".equals(report.conclusion()) ? null : "requires_human_decision";
    }

    private String instructions(List<EvaluationFinding> findings) {
        StringBuilder text = new StringBuilder();
        for (EvaluationFinding finding : findings) {
            text.append("\n问题：").append(finding.summary()).append("\n定位原句：").append(finding.evidenceRange());
            if (finding.violatedSource() != null) {
                text.append("\n依据：").append(finding.violatedSource());
            }
            if (finding.suggestedAction() != null) {
                text.append("\n修补建议：").append(finding.suggestedAction());
            }
        }
        return text.toString();
    }

    private String revise(ChapterGenerationEntity generation, BoundedChapterRevisionEntity revision,
            AgentStepExecutionContext context) {
        // 发出请求前持久化占位。进程中断且响应不明时交人工，避免另一次正文修补。
        if (revisions.update(null, update(revision, RUNNING).eq(REVISION_ATTEMPT, 0).set(REVISION_ATTEMPT, 1)) != 1) {
            fallback(revision);
            return FINISH;
        }
        Long callId = null;
        String proposed = null;
        String content;
        try {
            LlmResponse response = requestRevision(generation, revision, context);
            callId = response.metadata() == null ? null : response.metadata().modelCallId();
            var output = response.structuredContent();
            if (output == null || output.size() != 1 || !output.path(REVISION_CONTENT).isTextual()) {
                throw new IllegalArgumentException("修订正文格式无效");
            }
            proposed = output.path(REVISION_CONTENT).textValue();
            content = prose.requireProse(proposed);
            if (content.equals(revision.getInitialContent()) || content.length() > MAX_LENGTH
                    || content.length() < revision.getInitialContent().length() * MIN_LENGTH_RATIO) {
                throw new IllegalArgumentException("修订内容未变化或篇幅越界");
            }
        } catch (RuntimeException | JsonProcessingException failure) {
            LOGGER.warn("整章修补回退 revisionId={} type={}", revision.getId(), failure.getClass().getSimpleName());
            var change = update(revision, RUNNING).set("revision_status", HUMAN)
                    .set("revision_model_call_id", callId).set("stop_reason", "auto_revision_failed_fallback_initial");
            if (proposed != null) {
                change.set("revised_content", proposed).set("result_content_hash", sha256(proposed));
            }
            revisions.update(null, change);
            return FINISH;
        }
        int changed = revisions.update(null, update(revision, RUNNING).set("revision_status", REVIEWING)
                .set("revised_content", content).set("result_content_hash", sha256(content))
                .set("revision_model_call_id", callId));
        return changed == 1 ? REVIEW : FINISH;
    }

    private void fallback(BoundedChapterRevisionEntity revision) {
        revisions.update(null, update(revision, RUNNING).set("revision_status", HUMAN)
                .set("stop_reason", "auto_revision_failed_fallback_initial"));
    }

    private LlmResponse requestRevision(ChapterGenerationEntity generation, BoundedChapterRevisionEntity revision,
            AgentStepExecutionContext context) throws JsonProcessingException {
        var config = configs.requireAvailableExecutionConfig(ModelTaskRole.PROSE_GENERATION);
        LlmProvider provider = providers.createObserved(config, LlmCallContext.builder(
                SceneNovelGenerationWorkflowDefinition.WORKFLOW_TYPE, REVISE)
                .workId(generation.getWorkId()).chapterId(generation.getChapterId()).aiTaskId(generation.getAiTaskId())
                .agentStepId(context.stepId()).agentRunId(context.runId()).logicalCallId("reflection:" + revision.getId())
                .sourceFingerprint(revision.getSourceContentHash()).promptTemplateVersion("auto-bounded-chapter-revision-v1").build());
        String brief = json.readTree(generation.getBasisSnapshotJson()).path("chapterGenerationBrief").path("content").asText();
        String instructions = json.readTree(revision.getRevisionBriefJson()).path("instructions").asText();
        LlmRequest request = new LlmRequest(List.of(new LlmMessage(LlmRole.SYSTEM, """
                只在定位原句与必要的上下文衔接处修补，补足遗漏的发现。保留无关段落的句式、节奏、视角和文学细节。
                遵守冻结的创作依据，严禁改动规划、添加总结陈词或解释。以 JSON 对象返回，revisionContent 填完整小说正文。
                """), new LlmMessage(LlmRole.USER, "创作依据\n" + brief + "\n\n初稿\n" + revision.getInitialContent()
                + "\n\n修补事项\n" + instructions)), new LlmOptions(8192, null, List.of(), LlmResponseFormat.JSON_OBJECT));
        try {
            return provider.generate(request);
        } catch (LlmProviderException.EmptyCompletionException empty) {
            return provider.generate(request);
        }
    }

    private void review(ChapterGenerationEntity generation, BoundedChapterRevisionEntity revision,
            AgentStepExecutionContext context) {
        EvaluationReportView report = evaluate(generation, 1, context);
        transactions.executeWithoutResult(status -> {
            var change = update(revision, REVIEWING).set("result_report_id", report.id());
            if (accepted(report)) {
                int changed = generations.update(null, new UpdateWrapper<ChapterGenerationEntity>()
                        .eq("id", generation.getId()).eq("generation_status", RUNNING).eq("version", generation.getVersion())
                        .set("generated_content", revision.getRevisedContent()).set("word_count", revision.getRevisedContent().length())
                        .setSql("version = version + 1"));
                if (changed != 1) {
                    throw new IllegalStateException("修订晋升时生成状态已变化");
                }
                change.set("result_generation_id", generation.getId()).set("revision_status", "candidate_ready")
                        .set("stop_reason", "automatic_round_limit_reached");
            } else {
                change.set("revision_status", HUMAN).set("stop_reason", READY.equals(report.reportStatus())
                        ? "re_evaluation_requires_human" : "re_evaluation_failed");
            }
            if (revisions.update(null, change) != 1) {
                throw new IllegalStateException("修订裁决时审计状态已变化");
            }
        });
    }

    private UpdateWrapper<BoundedChapterRevisionEntity> update(BoundedChapterRevisionEntity revision, String status) {
        return new UpdateWrapper<BoundedChapterRevisionEntity>().eq("id", revision.getId()).eq("revision_status", status)
                .setSql("version = version + 1");
    }

    private String serialize(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("无法冻结修订任务书", failure);
        }
    }

    private String sha256(String content) {
        return org.apache.commons.codec.digest.DigestUtils.sha256Hex(content.getBytes(StandardCharsets.UTF_8));
    }
}
