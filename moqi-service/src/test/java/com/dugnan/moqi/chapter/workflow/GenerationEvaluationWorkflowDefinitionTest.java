package com.dugnan.moqi.chapter.workflow;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import com.dugnan.moqi.agent.AgentRunCallRegistry;
import com.dugnan.moqi.agent.dto.AgentRuntimeModels.AgentStepExecutionContext;
import com.dugnan.moqi.agent.dto.AgentRuntimeModels.AgentStepResult;
import com.dugnan.moqi.chapter.dto.GenerationEvaluationModels.EvaluationFinding;
import com.dugnan.moqi.chapter.service.impl.GenerationEvaluationServiceImpl;
import com.dugnan.moqi.chapter.service.impl.GenerationEvaluationServiceImpl.EvaluationCallOwnership;
import com.dugnan.moqi.config.service.UserConfigService;
import com.dugnan.moqi.context.StoryToolJournal;
import com.dugnan.moqi.context.StoryToolLoop;
import com.dugnan.moqi.llm.LlmCallContext;
import com.dugnan.moqi.llm.LlmExecutionConfig;
import com.dugnan.moqi.llm.LlmProvider;
import com.dugnan.moqi.llm.LlmProviderException;
import com.dugnan.moqi.llm.LlmProviderFactory;
import com.dugnan.moqi.llm.LlmRequest;
import com.dugnan.moqi.llm.LlmResponse;
import com.dugnan.moqi.llm.ModelTaskRole;
import org.mockito.ArgumentCaptor;

/**
 * @author dgn
 * @date 2026-08-05
 * @description 验证正文评价工作流使用结构化 Provider 输出而不写入正文。
 */
class GenerationEvaluationWorkflowDefinitionTest {

    @Test
    void exposesBoundEvidenceOnlyInTheIndependentEvaluationAndItsAudit() throws Exception {
        String reference = "正文-76:0";
        String response = validFinding("null", "\"第1段\"", "\"warning\"")
                .replace("\"storyFactRef\":null", "\"storyFactRef\":\"" + reference + "\"");
        Harness harness = harness("{\"sceneId\":null,\"generationContent\":\"小沈到家了。\"}", response);
        when(harness.service().callOwnership(9L)).thenReturn(new EvaluationCallOwnership(21L, 22L, 23L));
        when(harness.service().validateSemanticFindings(org.mockito.ArgumentMatchers.eq(9L),
                org.mockito.ArgumentMatchers.anyList())).thenAnswer(invocation -> invocation.getArgument(1));
        StoryToolLoop tools = mock(StoryToolLoop.class);
        harness.workflow().setToolLoop(tools);
        when(tools.enabled()).thenReturn(true);
        var evidence = new StoryToolJournal.Evidence(reference, 76, 4, 2, 2, 0, 5, "第4章第2版：他出发了。");
        when(tools.lookup(any(), any())).thenReturn(new StoryToolLoop.Result("verified", List.of(evidence)));

        AgentStepResult result = harness.workflow().execute("semantic_evaluate", registeredContext());

        verify(tools).evaluationContext("小沈到家了。");
        ArgumentCaptor<StoryToolLoop.Job> job = ArgumentCaptor.forClass(StoryToolLoop.Job.class);
        verify(tools).lookup(job.capture(), any());
        assertThat(job.getValue().stage()).isEqualTo(StoryToolJournal.Stage.EVALUATION);
        assertThat(job.getValue().key()).isEqualTo(StoryToolJournal.evaluation(9L));
        assertThat(job.getValue().owner().aiTaskId()).isEqualTo(23L);
        assertThat(job.getValue().owner().agentStepId()).isEqualTo(2L);
        assertThat(result.outputSummary()).containsEntry("toolTraceHash", "verified")
                .containsEntry("toolEvidenceCount", 1);
        assertThat(result.outputSummary().toString()).doesNotContain(evidence.text());
        List<?> findings = (List<?>) result.checkpointState().get("findings");
        assertThat(((EvaluationFinding) findings.get(0)).storyFactRef()).isEqualTo(reference);
        var request = ArgumentCaptor.forClass(LlmRequest.class);
        verify(harness.provider()).generate(request.capture());
        assertThat(request.getValue().messages().toString()).contains(reference, evidence.text());
        assertThat(request.getValue().tools()).isEmpty();
    }

    @Test
    void wholeChapterReflectionNeverOpensAStoryLookup() throws Exception {
        Harness harness = harness("{\"generationContent\":\"候选\"}", "{\"findings\":[]}");
        StoryToolLoop tools = mock(StoryToolLoop.class);
        harness.workflow().setToolLoop(tools);
        harness.workflow().evaluateReflection(9L, registeredContext());
        verifyNoInteractions(tools);
        verify(harness.service()).complete(9L, List.of());
    }

    @Test
    void reEvaluationReadsFrozenEvidenceWithoutStartingAnotherPlanner() throws Exception {
        Harness harness = harness("{}", "{\"findings\":[]}");
        when(harness.service().revisedSemanticSource(9L)).thenReturn("{\"generationContent\":\"修订候选\"}");
        when(harness.service().callOwnership(9L)).thenReturn(new EvaluationCallOwnership(21L, 22L, 23L));
        StoryToolLoop tools = mock(StoryToolLoop.class);
        harness.workflow().setToolLoop(tools);
        when(tools.enabled()).thenReturn(true);
        when(tools.lookup(any(), any())).thenReturn(StoryToolLoop.Result.empty());
        harness.workflow().execute("re_evaluate", registeredContext());
        ArgumentCaptor<StoryToolLoop.Job> job = ArgumentCaptor.forClass(StoryToolLoop.Job.class);
        verify(tools).lookup(job.capture(), org.mockito.ArgumentMatchers.eq(List.of()));
        assertThat(job.getValue().canceled().getAsBoolean()).isTrue();
    }

    private AgentStepExecutionContext registeredContext() {
        return new AgentStepExecutionContext(1L, 2L, "semantic_evaluate", 1, "effect",
                Map.of("reportId", 9L), Map.of("findings", List.of()), Map.of(), new AgentRunCallRegistry());
    }

    @Test
    void bindsPersistedReportOwnershipToSemanticEvaluationCall() throws Exception {
        Harness harness = harness("{\"sceneId\":null}", "{\"findings\":[]}");
        when(harness.service().callOwnership(9L)).thenReturn(new EvaluationCallOwnership(21L, 22L, 23L));
        when(harness.service().validateSemanticFindings(org.mockito.ArgumentMatchers.eq(9L),
                org.mockito.ArgumentMatchers.anyList())).thenAnswer(invocation -> invocation.getArgument(1));

        harness.workflow().execute("semantic_evaluate", context());

        ArgumentCaptor<LlmCallContext> contextCaptor = ArgumentCaptor.forClass(LlmCallContext.class);
        verify(harness.providerFactory()).createObserved(any(), contextCaptor.capture());
        LlmCallContext callContext = contextCaptor.getValue();
        assertThat(callContext.workId()).isEqualTo(21L);
        assertThat(callContext.chapterId()).isEqualTo(22L);
        assertThat(callContext.aiTaskId()).isEqualTo(23L);
        assertThat(callContext.agentRunId()).isEqualTo(1L);
        assertThat(callContext.agentStepId()).isEqualTo(2L);
        assertThat(callContext.operationType()).isEqualTo("semantic_evaluate");
    }

    @Test
    void bindsTheSamePersistedOwnershipToRevisionCall() throws Exception {
        Harness harness = harness("{\"sceneId\":null}", "{\"revisionContent\":\"修订正文\"}");
        when(harness.service().callOwnership(9L)).thenReturn(new EvaluationCallOwnership(21L, 22L, 23L));
        when(harness.service().sourceFingerprint(9L)).thenReturn("source-fingerprint");
        when(harness.service().revisionInput(org.mockito.ArgumentMatchers.eq(9L),
                org.mockito.ArgumentMatchers.anyList())).thenReturn(Map.of("content", "候选正文"));

        harness.workflow().execute("revise_candidate", new AgentStepExecutionContext(3L, 4L,
                "revise_candidate", 2, "effect", Map.of("reportId", 9L),
                Map.of("findings", List.of()), Map.of(), null));

        ArgumentCaptor<LlmCallContext> contextCaptor = ArgumentCaptor.forClass(LlmCallContext.class);
        verify(harness.providerFactory()).createObserved(any(), contextCaptor.capture());
        LlmCallContext callContext = contextCaptor.getValue();
        assertThat(callContext.workId()).isEqualTo(21L);
        assertThat(callContext.chapterId()).isEqualTo(22L);
        assertThat(callContext.aiTaskId()).isEqualTo(23L);
        assertThat(callContext.agentRunId()).isEqualTo(3L);
        assertThat(callContext.agentStepId()).isEqualTo(4L);
        assertThat(callContext.operationType()).isEqualTo("revise_candidate");
    }

    @Test
    void evaluatesStructuredFindingsWithFakeProvider() throws Exception {
        ObjectMapper objectMapper = new ObjectMapper();
        GenerationEvaluationServiceImpl service = mock(GenerationEvaluationServiceImpl.class);
        LlmProviderFactory providerFactory = mock(LlmProviderFactory.class);
        UserConfigService userConfigService = mock(UserConfigService.class);
        LlmProvider provider = mock(LlmProvider.class);
        LlmExecutionConfig config = mock(LlmExecutionConfig.class);
        when(userConfigService.requireAvailableExecutionConfig(ModelTaskRole.EVALUATION_REASONING)).thenReturn(config);
        when(providerFactory.createObserved(any(), any())).thenReturn(provider);
        when(service.semanticSource(9L)).thenReturn("{\"sceneId\":7,\"scene\":\"draft\"}");
        EvaluationFinding finding = new EvaluationFinding("causality-1", "causality", "warning", 0.9D, "llm", 7L,
                "第1段", null, "因果衔接不足", "人工检查");
        when(service.validateSemanticFindings(org.mockito.ArgumentMatchers.eq(9L),
                org.mockito.ArgumentMatchers.anyList())).thenReturn(List.of(finding));
        when(provider.generate(any())).thenReturn(new LlmResponse(null,
                objectMapper.readTree("{\"findings\":[{\"issueKey\":\"causality-1\",\"category\":\"causality\","
                        + "\"severity\":\"warning\",\"confidence\":0.9,\"source\":\"llm\",\"generationSceneId\":7,"
                        + "\"evidenceRange\":\"第1段\",\"storyFactRef\":null,\"summary\":\"因果衔接不足\","
                        + "\"suggestedAction\":\"人工检查\",\"violatedSource\":null,\"impactScope\":null,"
                        + "\"blocksAcceptance\":false,\"suitableForAutoRevision\":false}]}"), null));
        GenerationEvaluationWorkflowDefinition workflow = new GenerationEvaluationWorkflowDefinition(service, providerFactory,
                userConfigService, objectMapper);

        AgentStepResult result = workflow.execute("semantic_evaluate", new AgentStepExecutionContext(1L, 2L,
                "semantic_evaluate", 1, "effect", Map.of("reportId", 9L), Map.of("findings", List.of()), Map.of(), null));

        assertThat(result.nextStepKey()).isEqualTo("finalize");
        assertThat((List<?>) result.checkpointState().get("findings")).hasSize(1);
        ArgumentCaptor<LlmRequest> requestCaptor = ArgumentCaptor.forClass(LlmRequest.class);
        verify(provider).generate(requestCaptor.capture());
        assertThat(requestCaptor.getValue().messages().get(0).content())
                .contains("0.0 到 1.0 之间的 JSON 数字")
                .contains("禁止输出 low、medium、high 等文本")
                .contains("evidenceRange 必须是 JSON 字符串或 null")
                .contains("只能填写输入 sourceSnapshot.sceneId")
                .contains("必须是 JSON 布尔值", "先逐条核对", "hard_constraint_omission", "本应承载", "source_conflict", "planning_change");
    }

    @Test
    void neverBranchesIntoAutomaticRevision() throws Exception {
        ObjectMapper objectMapper = new ObjectMapper();
        GenerationEvaluationServiceImpl service = mock(GenerationEvaluationServiceImpl.class);
        LlmProviderFactory providerFactory = mock(LlmProviderFactory.class);
        UserConfigService userConfigService = mock(UserConfigService.class);
        LlmProvider provider = mock(LlmProvider.class);
        when(userConfigService.requireAvailableExecutionConfig(ModelTaskRole.EVALUATION_REASONING)).thenReturn(mock(LlmExecutionConfig.class));
        when(providerFactory.createObserved(any(), any())).thenReturn(provider);
        EvaluationFinding finding = new EvaluationFinding("causality-1", "causality", "blocking", 0.95D,
                "llm", null, "第2段", null, "因果跳跃", "交给后续有界修订", "Brief 必需事件", "第2段",
                true, true);
        when(service.semanticSource(9L)).thenReturn("{\"chapter\":\"draft\"}");
        when(service.validateSemanticFindings(org.mockito.ArgumentMatchers.eq(9L),
                org.mockito.ArgumentMatchers.anyList())).thenReturn(List.of(finding));
        when(provider.generate(any())).thenReturn(new LlmResponse(null, objectMapper.valueToTree(Map.of("findings", List.of(finding))), null));
        GenerationEvaluationWorkflowDefinition workflow = new GenerationEvaluationWorkflowDefinition(service, providerFactory,
                userConfigService, objectMapper);

        AgentStepResult result = workflow.execute("semantic_evaluate", new AgentStepExecutionContext(1L, 2L,
                "semantic_evaluate", 1, "effect", Map.of("reportId", 9L), Map.of("findings", List.of()), Map.of(), null));

        assertThat(result.nextStepKey()).isEqualTo("finalize");
        org.mockito.Mockito.verify(service, org.mockito.Mockito.never())
                .persistRevision(any(), any(), any());
    }

    @Test
    void rejectsInvalidStructuredEvaluationOutput() throws Exception {
        ObjectMapper objectMapper = new ObjectMapper();
        GenerationEvaluationServiceImpl service = mock(GenerationEvaluationServiceImpl.class);
        LlmProviderFactory providerFactory = mock(LlmProviderFactory.class);
        UserConfigService userConfigService = mock(UserConfigService.class);
        LlmProvider provider = mock(LlmProvider.class);
        when(userConfigService.requireAvailableExecutionConfig(ModelTaskRole.EVALUATION_REASONING)).thenReturn(mock(LlmExecutionConfig.class));
        when(providerFactory.createObserved(any(), any())).thenReturn(provider);
        when(provider.generate(any())).thenReturn(new LlmResponse(null, objectMapper.readTree("{\"content\":\"错误字段\"}"), null));
        when(service.semanticSource(9L)).thenReturn("{\"chapter\":\"draft\"}");
        GenerationEvaluationWorkflowDefinition workflow = new GenerationEvaluationWorkflowDefinition(service, providerFactory,
                userConfigService, objectMapper);

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> workflow.execute("semantic_evaluate",
                new AgentStepExecutionContext(1L, 2L, "semantic_evaluate", 1, "effect", Map.of("reportId", 9L),
                        Map.of("findings", List.of()), Map.of(), null))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void normalizesBoundedEquivalentEvidenceObjectAndWholeChapterSceneKey() throws Exception {
        Harness harness = harness("{\"sceneId\":null,\"generationContent\":\"正文\"}", """
                {"findings":[{"issueKey":"continuity-1","category":"continuity","severity":"blocking",
                "confidence":0.91,"source":"llm","generationSceneId":"scene-1",
                "evidenceRange":{"text":"第 3 段","startOffset":20,"endOffset":30},"storyFactRef":null,
                "summary":"状态不连续","suggestedAction":"人工核对","violatedSource":"冻结上下文",
                "impactScope":"第 3 段","blocksAcceptance":true,"suitableForAutoRevision":false}]}
                """);
        when(harness.service().validateSemanticFindings(org.mockito.ArgumentMatchers.eq(9L),
                org.mockito.ArgumentMatchers.anyList())).thenAnswer(invocation -> invocation.getArgument(1));

        AgentStepResult result = harness.workflow().execute("semantic_evaluate", context());

        @SuppressWarnings("unchecked")
        List<EvaluationFinding> findings = (List<EvaluationFinding>) result.checkpointState().get("findings");
        assertThat(findings.get(0).generationSceneId()).isNull();
        assertThat(findings.get(0).evidenceRange()).isEqualTo("第 3 段");
        assertThat(result.outputSummary()).containsEntry("normalizedFieldCount", 2);
        assertThat((List<String>) result.outputSummary().get("normalizedFieldPaths"))
                .containsExactly("findings[0].generationSceneId", "findings[0].evidenceRange");
    }

    @Test
    void rejectsSceneKeyWhenEvaluationIsBoundToRealSceneId() throws Exception {
        Harness harness = harness("{\"sceneId\":7}", validFinding("\"scene-1\"", "\"第1段\"", "\"warning\""));

        org.assertj.core.api.Assertions.assertThatThrownBy(
                () -> harness.workflow().execute("semantic_evaluate", context()))
                .isInstanceOf(GenerationEvaluationWorkflowDefinition.EvaluationOutputException.class)
                .hasMessageContaining("findings[0].generationSceneId")
                .hasMessageContaining("type_mismatch");
    }

    @Test
    void removesUnverifiedFactReferenceAndDisablesUnsafeAutoRevision() throws Exception {
        Harness harness = harness("{\"sceneId\":null}", """
                {"findings":[{"issueKey":"style-1","category":"style","severity":"warning",
                "confidence":0.7,"source":"llm","generationSceneId":null,"evidenceRange":"第1段",
                "storyFactRef":"model-invented-ref","summary":"重复","suggestedAction":"人工检查",
                "violatedSource":null,"impactScope":null,"blocksAcceptance":false,
                "suitableForAutoRevision":true}]}
                """);
        when(harness.service().validateSemanticFindings(org.mockito.ArgumentMatchers.eq(9L),
                org.mockito.ArgumentMatchers.anyList())).thenAnswer(invocation -> invocation.getArgument(1));

        AgentStepResult result = harness.workflow().execute("semantic_evaluate", context());

        @SuppressWarnings("unchecked")
        List<EvaluationFinding> findings = (List<EvaluationFinding>) result.checkpointState().get("findings");
        assertThat(findings.get(0).storyFactRef()).isNull();
        assertThat(findings.get(0).suitableForAutoRevision()).isFalse();
        assertThat((List<String>) result.outputSummary().get("normalizedFieldPaths"))
                .containsExactly("findings[0].storyFactRef", "findings[0].suitableForAutoRevision");
    }

    @Test
    void rejectsMissingFieldWithSafePathAndCategory() throws Exception {
        Harness harness = harness("{\"sceneId\":null}", """
                {"findings":[{"issueKey":"style-1","category":"style","severity":"warning",
                "confidence":0.7,"source":"llm","generationSceneId":null,"evidenceRange":"第1段",
                "storyFactRef":null,"summary":"重复","suggestedAction":"人工检查","violatedSource":null,
                "impactScope":null,"blocksAcceptance":false}]}
                """);

        org.assertj.core.api.Assertions.assertThatThrownBy(
                () -> harness.workflow().execute("semantic_evaluate", context()))
                .isInstanceOf(GenerationEvaluationWorkflowDefinition.EvaluationOutputException.class)
                .hasMessageContaining("findings[0].suitableForAutoRevision")
                .hasMessageContaining("missing_field");
    }

    @Test
    void rejectsInvalidEnumWithoutAcceptingValidSiblingFinding() throws Exception {
        Harness harness = harness("{\"sceneId\":null}", """
                {"findings":[
                {"issueKey":"ok","category":"style","severity":"warning","confidence":0.7,"source":"llm",
                "generationSceneId":null,"evidenceRange":"第1段","storyFactRef":null,"summary":"重复",
                "suggestedAction":"人工检查","violatedSource":null,"impactScope":null,
                "blocksAcceptance":false,"suitableForAutoRevision":false},
                {"issueKey":"bad","category":"style","severity":"critical","confidence":0.9,"source":"llm",
                "generationSceneId":null,"evidenceRange":"第2段","storyFactRef":null,"summary":"错误枚举",
                "suggestedAction":"人工检查","violatedSource":null,"impactScope":null,
                "blocksAcceptance":false,"suitableForAutoRevision":false}]}
                """);

        org.assertj.core.api.Assertions.assertThatThrownBy(
                () -> harness.workflow().execute("semantic_evaluate", context()))
                .isInstanceOf(GenerationEvaluationWorkflowDefinition.EvaluationOutputException.class)
                .hasMessageContaining("findings[1].severity")
                .hasMessageContaining("invalid_enum");
        verify(harness.service(), org.mockito.Mockito.never()).validateSemanticFindings(any(), any());
    }

    @Test
    void applyFailurePersistsSafeOutputClassification() {
        GenerationEvaluationServiceImpl service = mock(GenerationEvaluationServiceImpl.class);
        GenerationEvaluationWorkflowDefinition workflow = new GenerationEvaluationWorkflowDefinition(service,
                mock(LlmProviderFactory.class), mock(UserConfigService.class), new ObjectMapper());

        workflow.applyFailure("semantic_evaluate", context(),
                new GenerationEvaluationWorkflowDefinition.EvaluationOutputException(
                        "type_mismatch", "findings[0].evidenceRange"));

        verify(service).fail(9L, "evaluation_output_type_mismatch",
                "评价输出字段 findings[0].evidenceRange 不符合安全契约，候选保持不可采纳");
    }

    @Test
    void recoversFromOneEmptyCompletionWithTheSameRequest() throws Exception {
        Harness harness = harness("{}", "{\"findings\":[]}");
        LlmResponse valid = new LlmResponse(null, new ObjectMapper().readTree("{\"findings\":[]}"), null);
        when(harness.provider().generate(any())).thenThrow(new LlmProviderException.EmptyCompletionException(null))
                .thenReturn(valid);

        assertThat(harness.workflow().execute("semantic_evaluate", context()).nextStepKey()).isEqualTo("finalize");
        ArgumentCaptor<LlmRequest> requests = ArgumentCaptor.forClass(LlmRequest.class);
        verify(harness.provider(), org.mockito.Mockito.times(2)).generate(requests.capture());
        assertThat(requests.getAllValues().get(1)).isSameAs(requests.getAllValues().get(0));
    }

    @Test
    void repeatedEmptyCompletionStillFails() throws Exception {
        Harness harness = harness("{}", "{\"findings\":[]}");
        when(harness.provider().generate(any())).thenThrow(new LlmProviderException.EmptyCompletionException(null));

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> harness.workflow().execute("semantic_evaluate", context()))
                .isInstanceOf(LlmProviderException.EmptyCompletionException.class);
        verify(harness.provider(), org.mockito.Mockito.times(2)).generate(any());
        verify(harness.service(), org.mockito.Mockito.never()).validateSemanticFindings(any(), any());
    }

    private Harness harness(String source, String output) throws Exception {
        ObjectMapper objectMapper = new ObjectMapper();
        GenerationEvaluationServiceImpl service = mock(GenerationEvaluationServiceImpl.class);
        LlmProviderFactory providerFactory = mock(LlmProviderFactory.class);
        UserConfigService userConfigService = mock(UserConfigService.class);
        LlmProvider provider = mock(LlmProvider.class);
        when(userConfigService.requireAvailableExecutionConfig(ModelTaskRole.EVALUATION_REASONING)).thenReturn(mock(LlmExecutionConfig.class));
        when(providerFactory.createObserved(any(), any())).thenReturn(provider);
        when(service.semanticSource(9L)).thenReturn(source);
        when(provider.generate(any())).thenReturn(new LlmResponse(null, objectMapper.readTree(output), null));
        return new Harness(new GenerationEvaluationWorkflowDefinition(service, providerFactory,
                userConfigService, objectMapper), service, providerFactory, provider);
    }

    private AgentStepExecutionContext context() {
        return new AgentStepExecutionContext(1L, 2L, "semantic_evaluate", 1, "effect",
                Map.of("reportId", 9L), Map.of("findings", List.of()), Map.of(), null);
    }

    private String validFinding(String sceneId, String evidenceRange, String severity) {
        return "{\"findings\":[{\"issueKey\":\"style-1\",\"category\":\"style\",\"severity\":" + severity
                + ",\"confidence\":0.7,\"source\":\"llm\",\"generationSceneId\":" + sceneId
                + ",\"evidenceRange\":" + evidenceRange + ",\"storyFactRef\":null,\"summary\":\"重复\","
                + "\"suggestedAction\":\"人工检查\",\"violatedSource\":null,\"impactScope\":null,"
                + "\"blocksAcceptance\":false,\"suitableForAutoRevision\":false}]}";
    }

    private record Harness(
            GenerationEvaluationWorkflowDefinition workflow,
            GenerationEvaluationServiceImpl service,
            LlmProviderFactory providerFactory, LlmProvider provider) {
    }
}
