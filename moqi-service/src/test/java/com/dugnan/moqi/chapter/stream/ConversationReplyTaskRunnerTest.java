package com.dugnan.moqi.chapter.stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.List;

import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.dugnan.moqi.chapter.entity.AiTaskEntity;
import com.dugnan.moqi.chapter.entity.ChapterConversationMessageEntity;
import com.dugnan.moqi.chapter.mapper.AiTaskMapper;
import com.dugnan.moqi.chapter.mapper.ChapterConversationMessageMapper;
import com.dugnan.moqi.chapter.policy.ChapterDiscussionPromptV12;
import com.dugnan.moqi.chapter.policy.ConversationReplyTaskInputV1;
import com.dugnan.moqi.chapter.policy.ReplyDepth;
import com.dugnan.moqi.chapter.policy.ReplyMode;
import com.dugnan.moqi.chapter.policy.ReplyScope;
import com.dugnan.moqi.config.service.UserConfigService;
import com.dugnan.moqi.context.StoryContextBuildCommand;
import com.dugnan.moqi.context.StoryContextItem;
import com.dugnan.moqi.context.StoryContextProfile;
import com.dugnan.moqi.context.StoryContextSnapshot;
import com.dugnan.moqi.context.StoryContextSourceType;
import com.dugnan.moqi.context.StoryContextTaskBindingService;
import com.dugnan.moqi.context.StoryToolJournal;
import com.dugnan.moqi.context.StoryToolLoop;
import com.dugnan.moqi.llm.LlmCallContext;
import com.dugnan.moqi.llm.LlmExecutionConfig;
import com.dugnan.moqi.llm.LlmProvider;
import com.dugnan.moqi.llm.LlmExecutionConfigDescriptor;
import com.dugnan.moqi.llm.LlmProviderError;
import com.dugnan.moqi.llm.LlmMessage;
import com.dugnan.moqi.llm.LlmProviderFactory;
import com.dugnan.moqi.llm.LlmProviderRuntimeConfig;
import com.dugnan.moqi.llm.LlmProviderCapabilities;
import com.dugnan.moqi.llm.LlmRequest;
import com.dugnan.moqi.llm.LlmResponseFormat;
import com.dugnan.moqi.llm.LlmResponseMetadata;
import com.dugnan.moqi.llm.LlmRole;
import com.dugnan.moqi.llm.LlmStreamCall;
import com.dugnan.moqi.llm.LlmStreamCallRegistry;
import com.dugnan.moqi.llm.LlmStreamEvent;
import com.dugnan.moqi.llm.LlmStreamResult;
import com.dugnan.moqi.llm.LlmStreamStatus;
import com.dugnan.moqi.llm.ModelTaskRole;

/**
 * @author dgn
 * @date 2026-07-22
 * @description 验证章节讨论任务使用 Provider V2 流事件并持久化成功回复。
 */
@ExtendWith(MockitoExtension.class)
class ConversationReplyTaskRunnerTest {

    @Mock
    private AiTaskMapper taskMapper;
    @Mock
    private ChapterConversationMessageMapper messageMapper;
    @Mock
    private UserConfigService userConfigService;
    @Mock
    private LlmProviderFactory providerFactory;
    @Mock
    private LlmProvider provider;
    @Mock
    private ApplicationEventPublisher eventPublisher;
    @Mock
    private StoryContextTaskBindingService contextBindingService;
    @BeforeEach
    void setUpObservedProvider() {
        lenient().when(userConfigService.requireAvailableExecutionConfig(org.mockito.ArgumentMatchers.any(ModelTaskRole.class)))
                .thenReturn(executionConfig("deepseek-v4-flash"));
        lenient().when(providerFactory.createObserved(any(), any())).thenReturn(provider);
        lenient().when(messageMapper.selectById(11L)).thenReturn(userMessage());
    }

    @Test
    void streamsReplyThenPersistsAssistantMessage() {
        AiTaskEntity task = task("queued", 0);
        when(taskMapper.selectById(12L)).thenReturn(task);
        when(taskMapper.update(any(), any())).thenReturn(1);
        lenient().when(messageMapper.selectList(any())).thenReturn(List.of(userMessage()));
        lenient().when(userConfigService.requireAvailableModelConfig())
                .thenReturn(new LlmProviderRuntimeConfig(
                        "deepseek",
                        "https://api.deepseek.com",
                        "test-key",
                        "deepseek-v4-flash"));
        when(providerFactory.create(any())).thenReturn(provider);
        org.mockito.Mockito.doAnswer(invocation -> {
            java.util.function.Consumer<LlmStreamEvent> consumer = invocation.getArgument(1);
            consumer.accept(new LlmStreamEvent.TextDelta("第一段"));
            consumer.accept(new LlmStreamEvent.TextDelta("第二段"));
            return new CompletedCall();
        }).when(provider).stream(any(), any());
        when(messageMapper.insert(any(ChapterConversationMessageEntity.class))).thenAnswer(invocation -> {
            ChapterConversationMessageEntity message = invocation.getArgument(0);
            message.setId(99L);
            return 1;
        });

        new ConversationReplyTaskRunner(
                taskMapper,
                messageMapper,
                userConfigService,
                providerFactory,
                new ConversationReplyPersistenceService(taskMapper, messageMapper),
                eventPublisher,
                new LlmStreamCallRegistry()).run(12L);

        ArgumentCaptor<ChapterConversationMessageEntity> messageCaptor =
                ArgumentCaptor.forClass(ChapterConversationMessageEntity.class);
        verify(messageMapper).insert(messageCaptor.capture());
        assertThat(messageCaptor.getValue().getMessageRole()).isEqualTo("assistant");
        assertThat(messageCaptor.getValue().getContent()).isEqualTo("第一段第二段");
        verify(eventPublisher).publishEvent(ChapterReplyEvent.completed(2L, 12L, 8L, 99L));
    }

    @Test
    void ignoresLateDeltaAndDoesNotPersistAfterCancellation() {
        AiTaskEntity task = task("queued", 0);
        AiTaskEntity canceling = task("canceling", 2);
        LlmStreamCallRegistry callRegistry = new LlmStreamCallRegistry();
        when(taskMapper.selectById(12L)).thenReturn(task, canceling, canceling);
        when(taskMapper.update(any(), any())).thenReturn(1);
        lenient().when(messageMapper.selectList(any())).thenReturn(List.of(userMessage()));
        lenient().when(userConfigService.requireAvailableModelConfig())
                .thenReturn(new LlmProviderRuntimeConfig(
                        "deepseek",
                        "https://api.deepseek.com",
                        "test-key",
                        "deepseek-v4-flash"));
        when(providerFactory.create(any())).thenReturn(provider);
        org.mockito.Mockito.doAnswer(invocation -> {
            java.util.function.Consumer<LlmStreamEvent> consumer = invocation.getArgument(1);
            callRegistry.cancel(12L);
            consumer.accept(new LlmStreamEvent.TextDelta("取消后的迟到增量"));
            return new CanceledCall();
        }).when(provider).stream(any(), any());

        new ConversationReplyTaskRunner(
                taskMapper,
                messageMapper,
                userConfigService,
                providerFactory,
                new ConversationReplyPersistenceService(taskMapper, messageMapper),
                eventPublisher,
                callRegistry).run(12L);

        verify(messageMapper, never()).insert(any(ChapterConversationMessageEntity.class));
        verify(eventPublisher, never()).publishEvent(
                ChapterReplyEvent.delta(2L, 12L, "取消后的迟到增量"));
        verify(eventPublisher).publishEvent(ChapterReplyEvent.canceled(2L, 12L, null));
        assertThat(callRegistry.isCancellationRequested(12L)).isFalse();
    }

    @Test
    void persistsVisiblePartialReplyBeforePublishingCanceled() {
        AiTaskEntity task = task("queued", 0);
        AiTaskEntity canceling = task("canceling", 2);
        when(taskMapper.selectById(12L)).thenReturn(task, canceling, canceling);
        when(taskMapper.update(any(), any())).thenReturn(1);
        lenient().when(messageMapper.selectList(any())).thenReturn(List.of(userMessage()));
        when(providerFactory.create(any())).thenReturn(provider);
        org.mockito.Mockito.doAnswer(invocation -> {
            java.util.function.Consumer<LlmStreamEvent> consumer = invocation.getArgument(1);
            consumer.accept(new LlmStreamEvent.TextDelta("已经展示的部分"));
            return new CanceledCall();
        }).when(provider).stream(any(), any());
        when(messageMapper.insert(any(ChapterConversationMessageEntity.class))).thenAnswer(invocation -> {
            ChapterConversationMessageEntity message = invocation.getArgument(0);
            message.setId(100L);
            return 1;
        });

        new ConversationReplyTaskRunner(
                taskMapper,
                messageMapper,
                userConfigService,
                providerFactory,
                new ConversationReplyPersistenceService(taskMapper, messageMapper),
                eventPublisher,
                new LlmStreamCallRegistry()).run(12L);

        ArgumentCaptor<ChapterConversationMessageEntity> messageCaptor =
                ArgumentCaptor.forClass(ChapterConversationMessageEntity.class);
        verify(messageMapper).insert(messageCaptor.capture());
        assertThat(messageCaptor.getValue().getContent()).isEqualTo("已经展示的部分");
        assertThat(messageCaptor.getValue().getGenerationStatus()).isEqualTo("stopped");
        verify(eventPublisher).publishEvent(ChapterReplyEvent.canceled(2L, 12L, 100L));
    }

    /**
     * 验证 Runner 只消费任务创建时的策略快照，并据此区分规划和正文预算。
     */
    @Test
    void consumesPersistedPolicySnapshot() {
        AiTaskEntity task = task("queued", 0);
        task.setTaskInputJson("""
                {
                  "schemaVersion":1,
                  "messageId":11,
                  "conversationId":8,
                  "replyMode":"plan",
                  "replyDepth":"deep",
                  "replyScope":{
                    "primaryIntent":"build_plan",
                    "targetType":"chapter_plan",
                    "targetReference":null,
                    "allowedChanges":"requested_plan",
                    "maxCandidates":1,
                    "allowNewTerms":true
                  },
                  "controlSource":"conversation",
                  "policyVersion":"chapter-reply-policy-v1",
                  "contextAuthorityVersion":"story-context-authority-v2",
                  "convergenceApplied":false
                }
                """);
        when(taskMapper.selectById(12L)).thenReturn(task);
        when(taskMapper.update(any(), any())).thenReturn(1);
        lenient().when(messageMapper.selectList(any())).thenReturn(List.of(userMessage()));
        lenient().when(userConfigService.requireAvailableModelConfig())
                .thenReturn(new LlmProviderRuntimeConfig(
                        "deepseek",
                        "https://api.deepseek.com",
                        "test-key",
                        "deepseek-v4-flash"));
        when(providerFactory.create(any())).thenReturn(provider);
        when(provider.stream(any(), any())).thenReturn(new CompletedCall());
        when(messageMapper.insert(any(ChapterConversationMessageEntity.class))).thenAnswer(invocation -> {
            ChapterConversationMessageEntity message = invocation.getArgument(0);
            message.setId(99L);
            return 1;
        });

        new ConversationReplyTaskRunner(
                taskMapper,
                messageMapper,
                userConfigService,
                providerFactory,
                new ConversationReplyPersistenceService(taskMapper, messageMapper),
                eventPublisher,
                new LlmStreamCallRegistry()).run(12L);

        ArgumentCaptor<LlmRequest> requestCaptor = ArgumentCaptor.forClass(LlmRequest.class);
        verify(provider).stream(requestCaptor.capture(), any());
        assertThat(requestCaptor.getValue().options().maxOutputTokens()).isEqualTo(4096);
        assertThat(requestCaptor.getValue().messages().get(0).content())
                .contains("结构化规划")
                .contains("不生成正文")
                .contains("不得宣称已经确认");
    }

    /**
     * 验证模型审计只保存策略安全摘要，不保存用户正文或完整 Prompt。
     */
    @Test
    void auditsSafePolicySummaryWithoutPrompt() {
        AiTaskEntity task = task("queued", 0);
        task.setTaskInputJson("""
                {
                  "schemaVersion":1,
                  "messageId":11,
                  "conversationId":8,
                  "replyMode":"compare",
                  "replyDepth":"brief",
                  "replyScope":{
                    "primaryIntent":"compare_candidates",
                    "targetType":"current_discussion",
                    "targetReference":"不要写入审计的用户范围文本",
                    "allowedChanges":"candidate_summaries",
                    "maxCandidates":3,
                    "allowNewTerms":false
                  },
                  "controlSource":"message",
                  "policyVersion":"chapter-reply-policy-v1",
                  "contextAuthorityVersion":"story-context-authority-v2",
                  "convergenceApplied":false
                }
                """);
        when(taskMapper.selectById(12L)).thenReturn(task);
        when(taskMapper.update(any(), any())).thenReturn(1);
        lenient().when(messageMapper.selectList(any())).thenReturn(List.of(userMessage()));
        lenient().when(userConfigService.requireAvailableModelConfig())
                .thenReturn(new LlmProviderRuntimeConfig(
                        "deepseek",
                        "https://api.deepseek.com",
                        "test-key",
                        "deepseek-v4-flash"));
        when(providerFactory.create(any())).thenReturn(provider);
        when(provider.stream(any(), any())).thenReturn(new CompletedCall());
        when(messageMapper.insert(any(ChapterConversationMessageEntity.class))).thenAnswer(invocation -> {
            ChapterConversationMessageEntity message = invocation.getArgument(0);
            message.setId(99L);
            return 1;
        });
        new ConversationReplyTaskRunner(
                taskMapper,
                messageMapper,
                userConfigService,
                providerFactory,
                new ConversationReplyPersistenceService(taskMapper, messageMapper),
                eventPublisher,
                new LlmStreamCallRegistry(),
                null,
                null,
                new ObjectMapper()).run(12L);

        ArgumentCaptor<LlmCallContext> contextCaptor = ArgumentCaptor.forClass(LlmCallContext.class);
        verify(providerFactory).createObserved(any(), contextCaptor.capture());
        LlmCallContext context = contextCaptor.getValue();
        assertThat(context.aiTaskId()).isEqualTo(12L);
        assertThat(context.conversationId()).isEqualTo(8L);
        assertThat(context.replyMode()).isEqualTo("compare");
        assertThat(context.replyDepth()).isEqualTo("brief");
        assertThat(context.replyScopeSummary())
                .contains("compare_candidates")
                .doesNotContain("不要写入审计")
                .doesNotContain("请讨论本章目标");
    }

    /**
     * 验证 Provider 失败只发布安全错误且不持久化不完整回复。
     */
    @Test
    void recordsSafeProviderFailureWithoutPartialReply() {
        AiTaskEntity task = task("queued", 0);
        when(taskMapper.selectById(12L)).thenReturn(task);
        when(taskMapper.update(any(), any())).thenReturn(1);
        lenient().when(messageMapper.selectList(any())).thenReturn(List.of(userMessage()));
        lenient().when(userConfigService.requireAvailableModelConfig())
                .thenReturn(new LlmProviderRuntimeConfig(
                        "deepseek",
                        "https://api.deepseek.com",
                        "test-key",
                        "deepseek-v4-flash"));
        when(providerFactory.create(any())).thenReturn(provider);
        when(provider.stream(any(), any())).thenReturn(new FailedCall());
        new ConversationReplyTaskRunner(
                taskMapper,
                messageMapper,
                userConfigService,
                providerFactory,
                new ConversationReplyPersistenceService(taskMapper, messageMapper),
                eventPublisher,
                new LlmStreamCallRegistry(),
                null,
                null,
                new ObjectMapper()).run(12L);

        verify(messageMapper, never()).insert(any(ChapterConversationMessageEntity.class));
        ArgumentCaptor<Object> eventCaptor = ArgumentCaptor.forClass(Object.class);
        verify(eventPublisher, org.mockito.Mockito.atLeastOnce()).publishEvent(eventCaptor.capture());
        ChapterReplyEvent failedEvent = eventCaptor.getAllValues().stream()
                .filter(ChapterReplyEvent.class::isInstance)
                .map(ChapterReplyEvent.class::cast)
                .filter(event -> "reply.failed".equals(event.type()))
                .findFirst()
                .orElseThrow();
        assertThat(failedEvent.errorCode()).isEqualTo("SERVICE_UNAVAILABLE");
        assertThat(failedEvent.errorMessage()).isEqualTo("依赖服务暂时不可用");
        assertThat(failedEvent.failure().diagnosticRef()).matches("diag_[0-9a-f]{32}");
        assertThat(failedEvent.failure().category()).isEqualTo("service_unavailable");
    }

    /**
     * 验证总结达到输出上限时整轮失败，不保存可能遗漏内容的半截总结。
     */
    @Test
    void rejectsTruncatedSummaryInsteadOfPersistingPartialContent() {
        AiTaskEntity task = task("queued", 0);
        task.setTaskInputJson("""
                {
                  "schemaVersion":3,
                  "messageId":11,
                  "conversationId":8,
                  "replyMode":"converge",
                  "replyDepth":"brief",
                  "replyScope":{
                    "primaryIntent":"converge_consensus",
                    "targetType":"current_discussion",
                    "targetReference":null,
                    "allowedChanges":"confirmed_and_pending_summary",
                    "maxCandidates":1,
                    "allowNewTerms":false
                  },
                  "controlSource":"message",
                  "policyVersion":"chapter-reply-policy-v5",
                  "contextAuthorityVersion":"story-context-authority-v2",
                  "convergenceApplied":true,
                  "deferredReplyDepth":null
                }
                """);
        when(taskMapper.selectById(12L)).thenReturn(task);
        when(taskMapper.update(any(), any())).thenReturn(1);
        when(providerFactory.create(any())).thenReturn(provider);
        org.mockito.Mockito.doAnswer(invocation -> {
            java.util.function.Consumer<LlmStreamEvent> consumer = invocation.getArgument(1);
            consumer.accept(new LlmStreamEvent.TextDelta("尚未完整的总结"));
            return new CompletedCall(new LlmResponseMetadata(
                    "deepseek", "test-model", "max_tokens", 100, 200, 300, "request-1"));
        }).when(provider).stream(any(), any());

        new ConversationReplyTaskRunner(
                taskMapper, messageMapper, userConfigService, providerFactory,
                new ConversationReplyPersistenceService(taskMapper, messageMapper),
                eventPublisher, new LlmStreamCallRegistry(), null, null, new ObjectMapper()).run(12L);

        verify(messageMapper, never()).insert(any(ChapterConversationMessageEntity.class));
        ArgumentCaptor<Object> eventCaptor = ArgumentCaptor.forClass(Object.class);
        verify(eventPublisher, org.mockito.Mockito.atLeastOnce()).publishEvent(eventCaptor.capture());
        ChapterReplyEvent failedEvent = eventCaptor.getAllValues().stream()
                .filter(ChapterReplyEvent.class::isInstance)
                .map(ChapterReplyEvent.class::cast)
                .filter(event -> "reply.failed".equals(event.type()))
                .findFirst()
                .orElseThrow();
        assertThat(failedEvent.errorCode()).isEqualTo("CONVERSATION_REPLY_TRUNCATED");
    }

    /**
     * 验证无法恢复的结构化输出不会把原始 JSON 暴露为助手消息。
     */
    @Test
    void failsMalformedStructuredOutputWithoutPersistingRawJson() {
        AiTaskEntity task = task("queued", 0);
        task.setTaskInputJson("""
                {
                  "schemaVersion":3,
                  "messageId":11,
                  "conversationId":8,
                  "replyMode":"compare",
                  "replyDepth":"balanced",
                  "replyScope":{
                    "primaryIntent":"compare_candidates",
                    "targetType":"current_discussion",
                    "targetReference":null,
                    "allowedChanges":"candidate_summaries",
                    "maxCandidates":1,
                    "allowNewTerms":false
                  },
                  "controlSource":"message",
                  "policyVersion":"chapter-reply-policy-v5",
                  "contextAuthorityVersion":"story-context-authority-v2",
                  "convergenceApplied":false,
                  "deferredReplyDepth":null
                }
                """);
        when(taskMapper.selectById(12L)).thenReturn(task);
        when(taskMapper.update(any(), any())).thenReturn(1);
        when(providerFactory.create(any())).thenReturn(provider);
        org.mockito.Mockito.doAnswer(invocation -> {
            java.util.function.Consumer<LlmStreamEvent> consumer = invocation.getArgument(1);
            consumer.accept(new LlmStreamEvent.TextDelta("{\"回复\":"));
            return new CompletedCall();
        }).when(provider).stream(any(), any());

        new ConversationReplyTaskRunner(
                taskMapper, messageMapper, userConfigService, providerFactory,
                new ConversationReplyPersistenceService(taskMapper, messageMapper),
                eventPublisher, new LlmStreamCallRegistry(), null, null, new ObjectMapper()).run(12L);

        verify(messageMapper, never()).insert(any(ChapterConversationMessageEntity.class));
        ArgumentCaptor<Object> eventCaptor = ArgumentCaptor.forClass(Object.class);
        verify(eventPublisher, org.mockito.Mockito.atLeastOnce()).publishEvent(eventCaptor.capture());
        ChapterReplyEvent failedEvent = eventCaptor.getAllValues().stream()
                .filter(ChapterReplyEvent.class::isInstance)
                .map(ChapterReplyEvent.class::cast)
                .filter(event -> "reply.failed".equals(event.type()))
                .findFirst()
                .orElseThrow();
        assertThat(failedEvent.errorCode()).isEqualTo("CONVERSATION_REPLY_JSON_INVALID");
    }

    /**
     * 验证 V5 总结按当前上下文消息数提高输出预算，采用深度仍保持简洁。
     */
    @Test
    void expandsSummaryBudgetWithoutChangingResolvedDepth() {
        AiTaskEntity task = task("queued", 0);
        task.setTaskInputJson("""
                {
                  "schemaVersion":3,
                  "messageId":11,
                  "conversationId":8,
                  "replyMode":"converge",
                  "replyDepth":"brief",
                  "replyScope":{
                    "primaryIntent":"converge_consensus",
                    "targetType":"current_discussion",
                    "targetReference":null,
                    "allowedChanges":"confirmed_and_pending_summary",
                    "maxCandidates":1,
                    "allowNewTerms":false
                  },
                  "controlSource":"message",
                  "policyVersion":"chapter-reply-policy-v5",
                  "contextAuthorityVersion":"story-context-authority-v2",
                  "convergenceApplied":true,
                  "deferredReplyDepth":null
                }
                """);
        when(taskMapper.selectById(12L)).thenReturn(task);
        when(taskMapper.update(any(), any())).thenReturn(1);
        when(messageMapper.selectCount(any())).thenReturn(20L);
        when(providerFactory.create(any())).thenReturn(provider);
        when(provider.stream(any(), any())).thenReturn(new CompletedCall());
        when(messageMapper.insert(any(ChapterConversationMessageEntity.class))).thenAnswer(invocation -> {
            ChapterConversationMessageEntity message = invocation.getArgument(0);
            message.setId(99L);
            return 1;
        });

        new ConversationReplyTaskRunner(
                taskMapper, messageMapper, userConfigService, providerFactory,
                new ConversationReplyPersistenceService(taskMapper, messageMapper),
                eventPublisher, new LlmStreamCallRegistry(), null, null, new ObjectMapper()).run(12L);

        ArgumentCaptor<LlmRequest> requestCaptor = ArgumentCaptor.forClass(LlmRequest.class);
        verify(provider).stream(requestCaptor.capture(), any());
        assertThat(requestCaptor.getValue().options().maxOutputTokens()).isEqualTo(2816);
        ArgumentCaptor<LlmCallContext> contextCaptor = ArgumentCaptor.forClass(LlmCallContext.class);
        verify(providerFactory).createObserved(any(), contextCaptor.capture());
        assertThat(contextCaptor.getValue().replyDepth()).isEqualTo("brief");
    }

    @Test
    @SuppressWarnings({"rawtypes", "unchecked"})
    void retryQueueRejectionKeepsExistingDiagnosticReference() {
        AiTaskEntity task = task("queued", 4);
        task.setDiagnosticRef("diag_existing_reply_ref");
        when(taskMapper.selectById(12L)).thenReturn(task);
        when(taskMapper.update(any(), any())).thenReturn(1);

        new ConversationReplyTaskRunner(
                taskMapper, messageMapper, userConfigService, providerFactory,
                new ConversationReplyPersistenceService(taskMapper, messageMapper), eventPublisher,
                new LlmStreamCallRegistry(), null, null, new ObjectMapper()).reject(12L);

        ArgumentCaptor<UpdateWrapper<AiTaskEntity>> updateCaptor =
                ArgumentCaptor.forClass((Class) UpdateWrapper.class);
        verify(taskMapper).update(any(), updateCaptor.capture());
        assertThat(updateCaptor.getValue().getParamNameValuePairs().values())
                .contains("diag_existing_reply_ref");
        ArgumentCaptor<Object> eventCaptor = ArgumentCaptor.forClass(Object.class);
        verify(eventPublisher).publishEvent(eventCaptor.capture());
        assertThat(((ChapterReplyEvent) eventCaptor.getValue()).failure().diagnosticRef())
                .isEqualTo("diag_existing_reply_ref");
    }

    @Test
    void shorterSentenceReviewOnlyLimitsImplicitThinkingWithNoAdditionalMaterial() {
        var implicit = new LlmProviderRuntimeConfig("deepseek", "https://api.deepseek.com", "test-key", "model");
        var bound = new StoryToolLoop.Result("bound", List.of());
        var reference = new StoryToolJournal.Evidence("正文-1", 1, 2, 1, 1, 0, 5, "第2章第1版：交给宋遥。");
        var extra = new StoryToolLoop.Result("added", List.of(reference));
        String draft = "可".repeat(127) + "𠮷";
        assertThat(ConversationReplyTaskRunner.sentenceBudget(8192, ReplyDepth.BALANCED, implicit, bound, draft))
                .isEqualTo(4096);
        assertThat(ConversationReplyTaskRunner.sentenceBudget(2048, ReplyDepth.BALANCED, implicit, bound, draft))
                .isEqualTo(2048);
        assertThat(ConversationReplyTaskRunner.sentenceBudget(8192, ReplyDepth.BALANCED, implicit, bound, draft + "字"))
                .isEqualTo(8192);
        assertThat(ConversationReplyTaskRunner.sentenceBudget(8192, ReplyDepth.DEEP, implicit, bound, draft))
                .isEqualTo(8192);
        assertThat(ConversationReplyTaskRunner.sentenceBudget(8192, ReplyDepth.BALANCED, implicit, extra, draft))
                .isEqualTo(8192);
        assertThat(ConversationReplyTaskRunner.sentenceBudget(8192, ReplyDepth.BALANCED, implicit,
                StoryToolLoop.Result.empty(), draft)).isEqualTo(8192);
        String baseUrl = "https://example.org";
        for (var configured : List.of(
                new LlmProviderRuntimeConfig("deepseek", baseUrl, "test", "model", true, false, null),
                new LlmProviderRuntimeConfig("deepseek", baseUrl, "test", "model", false, false, null),
                new LlmProviderRuntimeConfig("deepseek", baseUrl, "test", "model", null, false, "high"),
                new LlmProviderRuntimeConfig("other", baseUrl, "test", "model"))) {
            assertThat(ConversationReplyTaskRunner.sentenceBudget(8192, ReplyDepth.BALANCED, configured, bound, draft))
                    .isEqualTo(8192);
        }
    }

    @Test
    void emptyStorySearchDoesNotOverwriteDiscussionHistoryOrDiscardActualEvidence() {
        var history = new LlmMessage(LlmRole.ASSISTANT, "我提过一种解释，他想道歉。");
        var question = new LlmMessage(LlmRole.USER, "哪些理由已经写定？哪些是我们之前聊过的？");
        var original = new LlmRequest(List.of(new LlmMessage(LlmRole.USER, "还有其他解释吗？"),
                history, question), null);
        var miss = new StoryToolLoop.Result("empty", List.of(), true);
        var recalled = discussionRequest(original, miss);
        assertThat(recalled.messages()).endsWith(original.messages().toArray(LlmMessage[]::new));
        assertThat(recalled.messages().get(0).role()).isEqualTo(LlmRole.SYSTEM);
        assertThat(recalled.messages().get(0).content()).contains("核对记录", "作者最后", "实际提过", "行动与回应引全")
                .doesNotContain("没有返回", "想道歉", "先前建议");
        var evidence = new StoryToolJournal.Evidence("正文-2", 2, 3, 1, 1, 0, 7, "第3章第1版：他只是来取信。");
        var found = new StoryToolLoop.Result("found", List.of(evidence));
        LlmRequest enriched = discussionRequest(original, found);
        assertThat(enriched.messages()).endsWith(original.messages().toArray(LlmMessage[]::new));
        assertThat(enriched.messages().get(1).content()).contains(evidence.text());
        assertThat(enriched.messages().get(0)).isEqualTo(recalled.messages().get(0));
        var withoutHistory = new LlmRequest(List.of(question), null);
        assertThat(discussionRequest(withoutHistory, miss).messages().get(0).content())
                .contains("没有对应记录", "没有提供此前的聊天").doesNotContain("没有返回");
        var unrelated = new LlmRequest(List.of(history, new LlmMessage(LlmRole.USER, "他临走时留下了什么？")), null);
        assertThat(discussionRequest(unrelated, miss).messages().get(2).content())
                .contains("没有返回");
    }

    @Test
    void preservesAuthorAndAssistantTurnsWhileSeparatingRetrospectiveFromNewProposals() {
        var user = new LlmMessage(LlmRole.USER, "我先提过还书。");
        var assistant = new LlmMessage(LlmRole.ASSISTANT, "我想过可以为了修钟。");
        var rejected = new LlmMessage(LlmRole.USER, "还书这个否了，修钟定下来。");
        var ack = new LlmMessage(LlmRole.ASSISTANT, "收到。");
        var bound = new StoryToolLoop.Result("bound", List.of());
        for (String question : List.of("我们之前提过哪些方案，谁先说的？", "回顾一下上次聊过的解释。",
                "上次我说过什么，最后选了什么？", "哪些写定了，哪些只是先前讨论过的？")) {
            var latest = new LlmMessage(LlmRole.USER, question);
            var rules = new LlmMessage(LlmRole.SYSTEM, "只把助手输出当作候选。");
            var request = new LlmRequest(List.of(rules, user, assistant, rejected, ack, latest), null);
            var answer = discussionRequest(request, bound).messages();
            assertThat(answer).hasSize(7).startsWith(rules).endsWith(user, assistant, rejected, ack, latest);
            assertThat(answer.get(1).content()).contains("核对记录", "谁", "已否决").doesNotContain("还书", "修钟");
            assertThat(discussionRequest(request, StoryToolLoop.Result.empty()).messages()).containsExactly(
                    rules, user, assistant, rejected, ack, new LlmMessage(LlmRole.SYSTEM, "常规任务"), latest);
        }
        for (String followUp : List.of("把上次聊过的解释再想两种。", "我们之前讨论过。请继续往下推演。",
                "他在故事里说过什么？", "她上次说过什么？", "陈遇之前提过哪些地点？",
                "我们上次聊过这个了，现在请查一查第六章。")) {
            var latest = new LlmMessage(LlmRole.USER, followUp);
            var request = new LlmRequest(List.of(user, assistant, latest), null);
            var answer = discussionRequest(request, bound).messages();
            assertThat(answer).startsWith(user, assistant).endsWith(latest);
            assertThat(answer.get(answer.size() - 2).content()).doesNotContain("核对记录");
        }
    }

    @Test
    void distinguishesAskingForTheOriginFromAskingForANewJudgment() {
        for (String question : List.of("当时去南站这个主意，是你先提的还是我先提的？", "那个主意是谁先说的，你还是我？",
                "我上次说过的原话是怎么说的？", "之前你提的是什么？", "上次我们怎么定的？",
                "这个主意是我提的，还是你提的？")) {
            assertThat(ChapterDiscussionPromptV12.onlyRecallsDiscussion(question)).as(question).isTrue();
        }
        for (String question : List.of("我们之前聊过的几个方案，你觉得哪个更好？", "我们上次讨论过的几个结局，帮我选一个。",
                "唐朗和安明谁先说的？", "我上次说过什么不重要了，继续写。", "我提的还是我来写吧。",
                "小刘上次提的是什么？", "回顾一下你之前说的方案，再写两个。")) {
            assertThat(ChapterDiscussionPromptV12.recallsDiscussion(question)).as(question).isFalse();
        }
    }

    @Test
    void pureDiscussionAndMixedStoryQuestionsUseDifferentSources() {
        assertThat(ChapterDiscussionPromptV12.onlyRecallsDiscussion("我们上次讨论过哪些方案？")).isTrue();
        assertThat(ChapterDiscussionPromptV12.onlyRecallsDiscussion("哪些已写定，哪些只是之前讨论过？")).isFalse();
        assertThat(ChapterDiscussionPromptV12.onlyRecallsDiscussion("我们之前讨论过的结局，正文里有什么依据？")).isFalse();
        var recall = new LlmMessage(LlmRole.USER, "我们之前提过哪些办法？谁先提的？");
        var request = new LlmRequest(List.of(new LlmMessage(LlmRole.ASSISTANT, "提过先打个电话。"), recall), null);
        var bound = new StoryToolLoop.Result("bound", List.of());
        assertThat(discussionRequest(request, bound).messages().get(0).content())
                .contains("只问此前的讨论", "聊天顺序", "能摘出原话", "有后续才说后续", "首提者")
                .doesNotContain("没有提供此前的聊天");
        var multi = new LlmMessage(LlmRole.USER, "他把什么交给我了？后来还剩多少？");
        assertThat(discussionRequest(new LlmRequest(List.of(multi), null), bound).messages().get(1).content())
                .contains("逐一回答", "具体", "名称和数目");
    }

    @Test
    void usesVerbatimAnswersOnlyForDirectDetailsWhileKeepingJudgmentAndMissingEvidence() {
        for (String question : List.of("开会那天谁最先到？", "查第二次通信的寄件人和回信。", "出门后看见了什么？")) {
            assertThat(ChapterDiscussionPromptV12.storyEvidenceRule(false, question))
                    .contains("照录完整原句", "第几章第几版", "紧接着的回应", "没有交代的说无法确定");
            assertThat(ChapterDiscussionPromptV12.storyEvidenceRule(true, question))
                    .contains("仍以已有资料为准", "前提本身也无法确认");
        }
        for (String question : List.of("能让他当场说出谁去了会场吗？", "让谁先到更合适？", "她为什么没去？",
                "接下来应该写什么？", "谁先到了？之后来了几个人？", "再想两个方案，分别有什么效果？")) {
            assertThat(ChapterDiscussionPromptV12.storyEvidenceRule(false, question))
                    .contains("当时是否知情", "连续动作", "判断要和理由一致").doesNotContain("不展开读感");
        }
    }

    private LlmRequest discussionRequest(LlmRequest request, StoryToolLoop.Result extra) {
        var scope = new ReplyScope("explore_direction", "current_discussion", null, "discussion_expansion", 1, false);
        var input = new ConversationReplyTaskInputV1(ConversationReplyTaskInputV1.SCHEMA_VERSION, 11L, 8L,
                ReplyMode.EXPLORE, ReplyDepth.BALANCED, scope, "system", ChapterDiscussionPromptV12.POLICY_VERSION,
                ConversationReplyTaskInputV1.AUTHORITY_VERSION, false, null, null, false, false, null, null,
                null, null, null);
        List<StoryContextItem> items = new ArrayList<>();
        items.add(new StoryContextItem(StoryContextSourceType.TASK_RULE, "task", null, null,
                "SYSTEM", "常规任务", true, 0, 0, 10, 10, null));
        for (int i = 0; i < request.messages().size(); i++) {
            LlmMessage message = request.messages().get(i);
            StoryContextSourceType type = message.role() == LlmRole.SYSTEM
                    ? StoryContextSourceType.SYSTEM_RULE : StoryContextSourceType.CONVERSATION_TURN;
            if (i == request.messages().size() - 1) {
                type = StoryContextSourceType.USER_INPUT;
            }
            items.add(new StoryContextItem(type, "turn-" + i, null, null, message.role().name(), message.content(),
                    true, 0, i + 1, 10, 10, null));
        }
        var snapshot = new StoryContextSnapshot(88L, "discussion", 1L, 2L, 8L, StoryContextProfile.CHAPTER_DISCUSSION,
                2, 1, 65536, 2048, 40000, 120, "hash", items, List.of(), null);
        return ConversationReplyTaskRunner.request(snapshot, input, extra);
    }

    @Test
    void boundLookupKeepsTheLastAuthorMessageAndDistinguishesPartialEvidenceFromNoBinding() {
        LlmMessage author = new LlmMessage(LlmRole.USER, "交给谁了？后来寄到了哪里？");
        LlmRequest original = new LlmRequest(List.of(new LlmMessage(LlmRole.SYSTEM, "资料"), author), null);
        assertThat(ConversationReplyTaskRunner.supplement(original, StoryToolLoop.Result.empty(), null))
                .isSameAs(original);
        var empty = new StoryToolLoop.Result("bound", List.of());
        var unanswered = ConversationReplyTaskRunner.supplement(original, empty, null);
        assertThat(unanswered.messages()).extracting(LlmMessage::role)
                .containsExactly(LlmRole.SYSTEM, LlmRole.SYSTEM, LlmRole.USER);
        assertThat(unanswered.messages().get(1).content())
                .contains("分别", "没有交代", "知情", "动作、对象和方向", "逐字", "转述").doesNotContain("没有返回");
        assertThat(unanswered.messages().get(1).content())
                .contains("最后写明", "连续动作", "判断要和理由一致", "完整原句", "时间");
        var noHits = ConversationReplyTaskRunner.supplement(original,
                new StoryToolLoop.Result("miss", List.of(), true), null);
        assertThat(noHits.messages().get(1).content())
                .contains("没有返回", "前提", "本身也无法确认", "无关", "同一件事", "查找过程");
        assertThat(noHits.messages().get(1).content()).startsWith(unanswered.messages().get(1).content())
                .contains("仍以已有资料为准", "有记录时", "没有相关记录时", "动作不等于动机", "填入前提和细节");
        assertThat(noHits.messages()).endsWith(author);
        assertThat(unanswered.messages()).endsWith(author);
        var source = new StoryToolJournal.Evidence("正文-1", 1, 2, 1, 1, 0, 5, "第2章第1版：交给宋遥。");
        var found = new StoryToolLoop.Result("found", List.of(source));
        LlmRequest request = ConversationReplyTaskRunner.supplement(original, found, null);
        assertThat(request.messages()).extracting(LlmMessage::role)
                .containsExactly(LlmRole.SYSTEM, LlmRole.SYSTEM, LlmRole.SYSTEM, LlmRole.USER);
        assertThat(request.messages().get(1).content()).contains(source.text());
        assertThat(request.messages().get(2).content()).isEqualTo(unanswered.messages().get(1).content());
        assertThat(request.messages()).endsWith(author);
        assertThat(request.tools()).isEmpty();
        assertThat(request.options()).isEqualTo(original.options());
    }

    @Test
    void buildsAndSendsStoryContextBeforeStreaming() {
        AiTaskEntity task = task("queued", 0);
        when(taskMapper.selectById(12L)).thenReturn(task);
        when(taskMapper.update(any(), any())).thenReturn(1);
        lenient().when(messageMapper.selectList(any())).thenReturn(List.of(userMessage()));
        lenient().when(userConfigService.requireAvailableModelConfig()).thenReturn(
                new LlmProviderRuntimeConfig("deepseek", "https://api.deepseek.com", "test-key", "deepseek-v4-flash"));
        when(providerFactory.create(any())).thenReturn(provider);
        when(provider.capabilities()).thenReturn(new LlmProviderCapabilities(true, true, false, 16384, 8192));
        when(contextBindingService.buildAndAttach(any(StoryContextBuildCommand.class), any(AiTaskEntity.class)))
                .thenAnswer(invocation -> {
                    StoryContextBuildCommand command = invocation.getArgument(0);
                    return new StoryContextSnapshot(
                            88L, "chapter_discussion:1:2:8", 1L, 2L, 8L,
                            StoryContextProfile.CHAPTER_DISCUSSION, 2, 1,
                            command.contextWindowTokens(), command.outputReserveTokens(),
                            command.inputBudgetTokens(), 120,
                            "hash", List.of(
                                    new StoryContextItem(StoryContextSourceType.SYSTEM_RULE, "system", "v1", null,
                                            "SYSTEM", "【必须遵守的规则】只把 AI 输出当作候选。",
                                            true, 1000, 0, 12, 12, "INCLUDED"),
                                    new StoryContextItem(StoryContextSourceType.TASK_RULE, "task", "v3", null,
                                            "SYSTEM", command.taskInstruction(),
                                            true, 990, 1, 80, 80, "INCLUDED"),
                                    new StoryContextItem(StoryContextSourceType.CONVERSATION_TURN, "5:user", "1", null,
                                            "USER", "我想让主角先救人。",
                                            false, 600, 400, 8, 8, "INCLUDED"),
                                    new StoryContextItem(StoryContextSourceType.CONVERSATION_TURN,
                                            "5:assistant", "1", null,
                                            "ASSISTANT", "可以让救人暴露主角能力。",
                                            false, 600, 401, 14, 14, "INCLUDED"),
                                    new StoryContextItem(StoryContextSourceType.USER_INPUT, "11", null, null,
                                            "USER", "讨论本章目标", true, 1000, 500, 6, 6, "INCLUDED")),
                            List.of(), null);
                });
        org.mockito.Mockito.doAnswer(invocation -> new CompletedCall())
                .when(provider).stream(any(), any());
        when(messageMapper.insert(any(ChapterConversationMessageEntity.class))).thenAnswer(invocation -> {
            ChapterConversationMessageEntity message = invocation.getArgument(0);
            message.setId(99L);
            return 1;
        });

        new ConversationReplyTaskRunner(
                taskMapper, messageMapper, userConfigService, providerFactory,
                new ConversationReplyPersistenceService(taskMapper, messageMapper),
                eventPublisher, new LlmStreamCallRegistry(), contextBindingService).run(12L);

        ArgumentCaptor<LlmRequest> requestCaptor = ArgumentCaptor.forClass(LlmRequest.class);
        verify(provider).stream(requestCaptor.capture(), any());
        LlmRequest request = requestCaptor.getValue();
        assertThat(request.messages()).extracting(message -> message.role())
                .containsExactly(LlmRole.SYSTEM, LlmRole.SYSTEM, LlmRole.USER,
                        LlmRole.ASSISTANT, LlmRole.USER);
        ArgumentCaptor<StoryContextBuildCommand> commandCaptor = ArgumentCaptor.forClass(StoryContextBuildCommand.class);
        verify(contextBindingService).buildAndAttach(commandCaptor.capture(), any(AiTaskEntity.class));
        assertThat(commandCaptor.getValue().taskInstruction()).contains("沿作者当前想法继续讨论", "作者换一个答案");
        assertThat(request.messages()).extracting(message -> message.content())
                .containsExactly(
                        "【必须遵守的规则】只把 AI 输出当作候选。",
                        commandCaptor.getValue().taskInstruction(),
                        "我想让主角先救人。",
                        "可以让救人暴露主角能力。",
                        "讨论本章目标");
        assertThat(request.options().maxOutputTokens()).isEqualTo(1536);
        org.mockito.Mockito.verify(contextBindingService)
                .buildAndAttach(any(StoryContextBuildCommand.class), any(AiTaskEntity.class));
    }

    @Test
    void sendsFrozenProseObjectContextInProviderMessageSnapshot() {
        AiTaskEntity task = task("queued", 0);
        task.setTaskInputJson("""
                {"schemaVersion":3,"messageId":11,"conversationId":8,
                 "replyMode":"explore","replyDepth":"brief",
                 "replyScope":{"primaryIntent":"discuss","targetType":"current_discussion",
                 "targetReference":null,"allowedChanges":"discussion","maxCandidates":1,"allowNewTerms":true},
                 "controlSource":"message","policyVersion":"chapter-reply-policy-v1",
                 "contextAuthorityVersion":"story-context-authority-v2","convergenceApplied":false,
                 "proseObjectId":"candidate:16811","proseObjectVersion":4,
                 "proseContentHash":"frozen-hash",
                 "proseTargetText":"当前讨论对象：候选 1\\n来源：正式正文的有界改写\\n正文：冻结候选内容"}
                """);
        when(taskMapper.selectById(12L)).thenReturn(task);
        when(taskMapper.update(any(), any())).thenReturn(1);
        lenient().when(messageMapper.selectList(any())).thenReturn(List.of(userMessage()));
        when(providerFactory.create(any())).thenReturn(provider);
        when(provider.capabilities()).thenReturn(new LlmProviderCapabilities(true, true, false, 16384, 8192));
        when(contextBindingService.buildAndAttach(any(StoryContextBuildCommand.class), any(AiTaskEntity.class)))
                .thenAnswer(invocation -> {
                    StoryContextBuildCommand command = invocation.getArgument(0);
                    return new StoryContextSnapshot(
                            88L, "chapter_discussion:1:2:8", 1L, 2L, 8L,
                            StoryContextProfile.CHAPTER_DISCUSSION, 1, 1, 16384, 4096, 12288, 12,
                            "hash", List.of(
                                    new StoryContextItem(StoryContextSourceType.SYSTEM_RULE, "system", "v1", null,
                                            "SYSTEM", "系统规则", true, 1000, 0, 2, 2, "INCLUDED"),
                                    new StoryContextItem(StoryContextSourceType.TARGET_TEXT, "candidate:16811", "4", null,
                                            "USER", command.targetText(), true, 1000, 500, 20, 20, "INCLUDED"),
                                    new StoryContextItem(StoryContextSourceType.USER_INPUT, "11", null, null,
                                            "USER", command.currentInput(), true, 1000, 500, 3, 3, "INCLUDED")),
                            List.of(), null);
                });
        when(provider.stream(any(), any())).thenReturn(new CompletedCall());
        when(messageMapper.insert(any(ChapterConversationMessageEntity.class))).thenAnswer(invocation -> {
            ChapterConversationMessageEntity message = invocation.getArgument(0);
            message.setId(99L);
            return 1;
        });

        new ConversationReplyTaskRunner(
                taskMapper, messageMapper, userConfigService, providerFactory,
                new ConversationReplyPersistenceService(taskMapper, messageMapper),
                eventPublisher, new LlmStreamCallRegistry(), contextBindingService).run(12L);

        ArgumentCaptor<StoryContextBuildCommand> commandCaptor =
                ArgumentCaptor.forClass(StoryContextBuildCommand.class);
        verify(contextBindingService).buildAndAttach(commandCaptor.capture(), any(AiTaskEntity.class));
        assertThat(commandCaptor.getValue().profile()).isEqualTo(StoryContextProfile.PROSE_DISCUSSION);
        assertThat(commandCaptor.getValue().targetText())
                .contains("当前讨论对象：候选 1", "来源：正式正文的有界改写", "正文：冻结候选内容");
        ArgumentCaptor<LlmRequest> requestCaptor = ArgumentCaptor.forClass(LlmRequest.class);
        verify(provider).stream(requestCaptor.capture(), any());
        assertThat(requestCaptor.getValue().messages()).extracting(message -> message.content())
                .containsExactly("系统规则",
                        "当前讨论对象：候选 1\n来源：正式正文的有界改写\n正文：冻结候选内容",
                        "请讨论本章目标");
    }

    /**
     * 验证小上下文模型会压缩输出预算，并为输入上下文至少保留 1024 tokens。
     */
    @Test
    void capsDraftOutputBudgetToPreserveInputContext() {
        AiTaskEntity task = task("queued", 0);
        task.setTaskInputJson("""
                {
                  "schemaVersion":1,
                  "messageId":11,
                  "conversationId":8,
                  "replyMode":"draft",
                  "replyDepth":"deep",
                  "replyScope":{
                    "primaryIntent":"draft_prose",
                    "targetType":"chapter_draft",
                    "targetReference":null,
                    "allowedChanges":"requested_draft",
                    "maxCandidates":1,
                    "allowNewTerms":true
                  },
                  "controlSource":"message",
                  "policyVersion":"chapter-reply-policy-v1",
                  "contextAuthorityVersion":"story-context-authority-v2",
                  "convergenceApplied":false
                }
                """);
        when(taskMapper.selectById(12L)).thenReturn(task);
        when(taskMapper.update(any(), any())).thenReturn(1);
        lenient().when(messageMapper.selectList(any())).thenReturn(List.of(userMessage()));
        lenient().when(userConfigService.requireAvailableModelConfig()).thenReturn(
                new LlmProviderRuntimeConfig("deepseek", "https://api.deepseek.com", "test-key", "small-context"));
        when(userConfigService.requireAvailableExecutionConfig(org.mockito.ArgumentMatchers.any(ModelTaskRole.class))).thenReturn(executionConfig("small-context"));
        when(providerFactory.create(any())).thenReturn(provider);
        when(provider.capabilities()).thenReturn(new LlmProviderCapabilities(true, true, false, 4096, 8192));
        when(contextBindingService.buildAndAttach(any(StoryContextBuildCommand.class), any(AiTaskEntity.class)))
                .thenAnswer(invocation -> {
                    StoryContextBuildCommand command = invocation.getArgument(0);
                    return new StoryContextSnapshot(
                            88L, "chapter_discussion:1:2:8", 1L, 2L, 8L,
                            StoryContextProfile.CHAPTER_DISCUSSION, 2, 1,
                            command.contextWindowTokens(),
                            command.outputReserveTokens(),
                            command.inputBudgetTokens(),
                            12,
                            "hash",
                            List.of(new StoryContextItem(
                                    StoryContextSourceType.USER_INPUT,
                                    "11",
                                    null,
                                    null,
                                    "USER",
                                    "讨论本章目标",
                                    true,
                                    1000,
                                    500,
                                    3,
                                    3,
                                    "INCLUDED")),
                            List.of(),
                            null);
                });
        when(provider.stream(any(), any())).thenReturn(new CompletedCall());
        when(messageMapper.insert(any(ChapterConversationMessageEntity.class))).thenAnswer(invocation -> {
            ChapterConversationMessageEntity message = invocation.getArgument(0);
            message.setId(99L);
            return 1;
        });

        new ConversationReplyTaskRunner(
                taskMapper, messageMapper, userConfigService, providerFactory,
                new ConversationReplyPersistenceService(taskMapper, messageMapper),
                eventPublisher, new LlmStreamCallRegistry(), contextBindingService).run(12L);

        ArgumentCaptor<StoryContextBuildCommand> commandCaptor =
                ArgumentCaptor.forClass(StoryContextBuildCommand.class);
        verify(contextBindingService).buildAndAttach(commandCaptor.capture(), any(AiTaskEntity.class));
        assertThat(commandCaptor.getValue().contextWindowTokens()).isEqualTo(4096);
        assertThat(commandCaptor.getValue().outputReserveTokens()).isEqualTo(3072);
        assertThat(commandCaptor.getValue().inputBudgetTokens()).isEqualTo(1024);

        ArgumentCaptor<LlmRequest> requestCaptor = ArgumentCaptor.forClass(LlmRequest.class);
        verify(provider).stream(requestCaptor.capture(), any());
        assertThat(requestCaptor.getValue().options().maxOutputTokens()).isEqualTo(3072);
    }

    private AiTaskEntity task(String status, int version) {
        AiTaskEntity task = new AiTaskEntity();
        task.setId(12L);
        task.setTaskType("conversation_reply");
        task.setTaskStatus(status);
        task.setWorkId(1L);
        task.setChapterId(2L);
        task.setVersion(version);
        task.setDeleted(0);
        return task;
    }

    private LlmExecutionConfig executionConfig(String model) {
        return new LlmExecutionConfig(
                new LlmProviderRuntimeConfig(
                        "deepseek",
                        "https://api.deepseek.com",
                        "test-key",
                        model),
                new LlmExecutionConfigDescriptor("deepseek", model, 1, 1));
    }

    @Test
    void convertsCurrentComparisonDraftToPersistedFrontendInteraction() {
        AiTaskEntity task = task("queued", 0);
        task.setTaskInputJson("""
                {
                  "schemaVersion":1,
                  "messageId":11,
                  "conversationId":8,
                  "replyMode":"compare",
                  "replyDepth":"balanced",
                  "replyScope":{
                    "primaryIntent":"compare_candidates",
                    "targetType":"current_discussion",
                    "targetReference":null,
                    "allowedChanges":"candidate_summaries",
                    "maxCandidates":2,
                    "allowNewTerms":false
                  },
                  "controlSource":"message",
                  "policyVersion":"chapter-reply-policy-v5",
                  "contextAuthorityVersion":"story-context-authority-v2",
                  "convergenceApplied":false
                }
                """);
        when(taskMapper.selectById(12L)).thenReturn(task);
        when(taskMapper.update(any(), any())).thenReturn(1);
        when(providerFactory.create(any())).thenReturn(provider);
        org.mockito.Mockito.doAnswer(invocation -> {
            java.util.function.Consumer<LlmStreamEvent> consumer = invocation.getArgument(1);
            consumer.accept(new LlmStreamEvent.TextDelta("""
                    {"回复":"两个方向的差别在风险出现的时间。","问题":"你更倾向哪个方向？",
                    "选项":[{"标题":"立即公开","说明":"冲突立即发生","取舍":"调查空间较少"},
                    {"标题":"暂时隐瞒","说明":"保留调查空间","取舍":"关系压力累积"}]}
                    """));
            return new CompletedCall();
        }).when(provider).stream(any(), any());
        when(messageMapper.insert(any(ChapterConversationMessageEntity.class))).thenAnswer(invocation -> {
            ChapterConversationMessageEntity message = invocation.getArgument(0);
            message.setId(99L);
            return 1;
        });

        new ConversationReplyTaskRunner(
                taskMapper,
                messageMapper,
                userConfigService,
                providerFactory,
                new ConversationReplyPersistenceService(taskMapper, messageMapper),
                eventPublisher,
                new LlmStreamCallRegistry(),
                null,
                null,
                new ObjectMapper()).run(12L);

        ArgumentCaptor<LlmRequest> requestCaptor = ArgumentCaptor.forClass(LlmRequest.class);
        verify(provider).stream(requestCaptor.capture(), any());
        assertThat(requestCaptor.getValue().options().responseFormat()).isEqualTo(LlmResponseFormat.JSON_OBJECT);
        assertThat(requestCaptor.getValue().messages().get(0).content())
                .contains("‘回复’", "‘问题’", "‘选项’", "‘标题’", "‘说明’", "‘取舍’")
                .doesNotContain("{\"回复\"")
                .doesNotContain("schemaVersion", "single_choice", "questionId", "optionId", "allowCustom");

        ArgumentCaptor<ChapterConversationMessageEntity> messageCaptor =
                ArgumentCaptor.forClass(ChapterConversationMessageEntity.class);
        verify(messageMapper).insert(messageCaptor.capture());
        assertThat(messageCaptor.getValue().getContent()).isEqualTo("两个方向的差别在风险出现的时间。");
        assertThat(messageCaptor.getValue().getInteractionJson())
                .contains("\"schemaVersion\":1", "\"type\":\"single_choice\"", "\"questionId\":\"task-12\"")
                .contains("\"optionId\":\"option-1\"", "\"allowCustom\":true");
    }

    @Test
    void persistsAuthorCorrectionWithoutModelStatusLanguage() {
        AiTaskEntity task = task("queued", 0);
        task.setTaskInputJson("""
                {
                  "schemaVersion":1,
                  "messageId":11,
                  "conversationId":8,
                  "replyMode":"explore",
                  "replyDepth":"brief",
                  "replyScope":{
                    "primaryIntent":"explore_direction",
                    "targetType":"current_focus",
                    "targetReference":"失踪的是妹妹，不是姐姐",
                    "allowedChanges":"fact_correction",
                    "maxCandidates":1,
                    "allowNewTerms":false
                  },
                  "controlSource":"message",
                  "policyVersion":"chapter-reply-policy-v5",
                  "contextAuthorityVersion":"story-context-authority-v2",
                  "convergenceApplied":false
                }
                """);
        when(taskMapper.selectById(12L)).thenReturn(task);
        when(taskMapper.update(any(), any())).thenReturn(1);
        when(providerFactory.create(any())).thenReturn(provider);
        org.mockito.Mockito.doAnswer(invocation -> {
            java.util.function.Consumer<LlmStreamEvent> consumer = invocation.getArgument(1);
            consumer.accept(new LlmStreamEvent.TextDelta("好的，已确认：失踪的是妹妹，不是姐姐，其余不变。"));
            return new CompletedCall();
        }).when(provider).stream(any(), any());
        when(messageMapper.insert(any(ChapterConversationMessageEntity.class))).thenAnswer(invocation -> {
            ChapterConversationMessageEntity message = invocation.getArgument(0);
            message.setId(99L);
            return 1;
        });

        new ConversationReplyTaskRunner(
                taskMapper,
                messageMapper,
                userConfigService,
                providerFactory,
                new ConversationReplyPersistenceService(taskMapper, messageMapper),
                eventPublisher,
                new LlmStreamCallRegistry(),
                null,
                null,
                new ObjectMapper()).run(12L);

        ArgumentCaptor<ChapterConversationMessageEntity> messageCaptor =
                ArgumentCaptor.forClass(ChapterConversationMessageEntity.class);
        verify(messageMapper).insert(messageCaptor.capture());
        assertThat(messageCaptor.getValue().getContent()).isEqualTo("失踪的是妹妹，不是姐姐");
        verify(eventPublisher, never()).publishEvent(
                ChapterReplyEvent.delta(2L, 12L, 8L, "好的，已确认：失踪的是妹妹，不是姐姐，其余不变。"));
        verify(eventPublisher).publishEvent(ChapterReplyEvent.delta(2L, 12L, 8L, "失踪的是妹妹，不是姐姐"));
    }

    @Test
    void stripsChunkedCandidateStatusMarkersBeforePublishingAndPersistingReply() {
        AiTaskEntity task = task("queued", 0);
        when(taskMapper.selectById(12L)).thenReturn(task);
        when(taskMapper.update(any(), any())).thenReturn(1);
        lenient().when(messageMapper.selectList(any())).thenReturn(List.of(userMessage()));
        when(providerFactory.create(any())).thenReturn(provider);
        org.mockito.Mockito.doAnswer(invocation -> {
            java.util.function.Consumer<LlmStreamEvent> consumer = invocation.getArgument(1);
            consumer.accept(new LlmStreamEvent.TextDelta("【尚未确认"));
            consumer.accept(new LlmStreamEvent.TextDelta(
                    "的候选，仅供讨论】【尚未确认的候选，仅供讨论】"));
            consumer.accept(new LlmStreamEvent.TextDelta("可以让车站出现空间错位。"));
            return new CompletedCall();
        }).when(provider).stream(any(), any());
        when(messageMapper.insert(any(ChapterConversationMessageEntity.class))).thenAnswer(invocation -> {
            ChapterConversationMessageEntity message = invocation.getArgument(0);
            message.setId(99L);
            return 1;
        });

        new ConversationReplyTaskRunner(
                taskMapper, messageMapper, userConfigService, providerFactory,
                new ConversationReplyPersistenceService(taskMapper, messageMapper),
                eventPublisher, new LlmStreamCallRegistry()).run(12L);

        ArgumentCaptor<ChapterConversationMessageEntity> messageCaptor =
                ArgumentCaptor.forClass(ChapterConversationMessageEntity.class);
        verify(messageMapper).insert(messageCaptor.capture());
        assertThat(messageCaptor.getValue().getContent()).isEqualTo("可以让车站出现空间错位。");
        verify(eventPublisher).publishEvent(
                ChapterReplyEvent.delta(2L, 12L, 8L, "可以让车站出现空间错位。"));
        verify(eventPublisher, never()).publishEvent(
                ChapterReplyEvent.delta(2L, 12L, 8L, "【尚未确认"));
    }

    @Test
    void reviewsBeforePublishingAndPersistsOnlyReviewedText() {
        runReviewedReply("""
                {"修改":[{"原句":"已经决定起稿。","替换":"还在讨论。","类别":"事实归属",
                 "说明":"作者只要求讨论","依据":[{"资料":1,"原文":"请讨论本章目标"}]}]}
                """);
        ArgumentCaptor<ChapterConversationMessageEntity> message = ArgumentCaptor.forClass(ChapterConversationMessageEntity.class);
        verify(messageMapper).insert(message.capture());
        assertThat(message.getValue().getContent()).isEqualTo("还在讨论。");
        verify(eventPublisher, never()).publishEvent(ChapterReplyEvent.delta(2L, 12L, 8L, "已经决定起稿。"));
        verify(eventPublisher).publishEvent(ChapterReplyEvent.delta(2L, 12L, 8L, "还在讨论。"));
    }

    @Test
    void invalidReviewNeverPublishesOrPersistsUnverifiedDraft() {
        runReviewedReply("{\"修改\":[{\"原句\":\"不存在的句子\"}]}");
        verify(messageMapper, never()).insert(any(ChapterConversationMessageEntity.class));
        verify(eventPublisher, never()).publishEvent(ChapterReplyEvent.delta(2L, 12L, 8L, "已经决定起稿。"));
    }

    private void runReviewedReply(String review) {
        runReviewedReply(review, "chapter-reply-policy-v7");
    }

    @Test
    void v8KeepsNormalMainBudgetAndUsesOneCombinedReview() {
        runReviewedReply("{\"修改\":[]}", "chapter-reply-policy-v8");
        ArgumentCaptor<LlmRequest> requests = ArgumentCaptor.forClass(LlmRequest.class);
        verify(provider, org.mockito.Mockito.times(2)).stream(requests.capture(), any());
        assertThat(requests.getAllValues().get(0).options().thinkingEnabled()).isNull();
        assertThat(requests.getAllValues().get(0).options().maxOutputTokens()).isEqualTo(1536);
        assertThat(requests.getAllValues().get(1).options().thinkingEnabled()).isTrue();
        assertThat(requests.getAllValues().get(1).messages().get(1).content())
                .contains("同时核对事实归属与判断依据").doesNotContain("事实已单独核对");
    }

    @Test
    void frozenV10ChecksOnceAndPublishesOnlyTheSupportedCorrection() {
        runReviewedReply("""
                {"修改":[{"段落":1,"原句":"已经决定起稿。","替换":"还在讨论。","类别":"作者明确边界",
                 "说明":"作者只要求讨论","依据":[{"资料":1,"段落":1,"原文":"请讨论本章目标"}]}]}
                """, "chapter-reply-policy-v10");
        ArgumentCaptor<LlmRequest> requests = ArgumentCaptor.forClass(LlmRequest.class);
        verify(provider, org.mockito.Mockito.times(2)).stream(requests.capture(), any());
        var messages = requests.getAllValues().get(1).messages();
        assertThat(requests.getAllValues().get(1).options().thinkingEnabled()).isTrue();
        assertThat(messages).extracting(LlmMessage::role)
                .containsExactly(LlmRole.SYSTEM, LlmRole.USER, LlmRole.ASSISTANT, LlmRole.USER);
        assertThat(messages.get(0).content()).contains("缺少资料时保持原句");
        assertThat(messages.get(1).content()).isEqualTo("【资料 1】\n【段落 1】\n请讨论本章目标");
        assertThat(messages.get(2).content()).endsWith("【候选段落 1】\n已经决定起稿。");
        assertThat(messages.get(3).content()).contains("不覆盖前面带资料编号的作者原话");
        verify(eventPublisher, never()).publishEvent(ChapterReplyEvent.delta(2L, 12L, 8L, "已经决定起稿。"));
        verify(eventPublisher).publishEvent(ChapterReplyEvent.delta(2L, 12L, 8L, "还在讨论。"));
    }

    @Test
    void v10RetryStillRequiresBothQuotesAndKeepsTheOriginalDraft() {
        runReviewedReply("""
                {"修改":[{"段落":1,"原句":"已经决定起稿。","替换":"","类别":"明确冲突",
                 "说明":"缺少依据原文","依据":[{"资料":1,"段落":1}]}]}
                """, "chapter-reply-policy-v10");
        ArgumentCaptor<LlmRequest> requests = ArgumentCaptor.forClass(LlmRequest.class);
        verify(provider, org.mockito.Mockito.times(3)).stream(requests.capture(), any());
        var initial = requests.getAllValues().get(1).messages();
        var retry = requests.getAllValues().get(2).messages();
        assertThat(retry).hasSize(initial.size() + 1);
        assertThat(retry.subList(0, initial.size())).isEqualTo(initial);
        assertThat(retry.get(initial.size()).content()).contains("局部原句", "逐字原文").doesNotContain("完整替换");
    }

    @Test
    void retryOnlyRechecksRejectedParagraphAndPreservesValidatedCorrection() {
        String draft = "方搬进来。\n\n陈头一回给人拆蟹。";
        String first = """
                {"修改":[{"段落":1,"原句":"方搬进来","替换":"陈搬进来","类别":"行动归属或范围",
                "说明":"搬家主体相反","依据":[{"资料":1,"段落":1,"原文":"陈搬进来"}]},
                {"段落":2,"原句":"头一回","替换":"好些年没","类别":"明确冲突",
                "说明":"范围扩大","依据":[{"资料":1,"段落":1,"原文":"好些年了没"}]}]}
                """;
        String retry = """
                {"修改":[{"段落":2,"原句":"头一回","替换":"好些年没","类别":"明确冲突",
                "说明":"范围扩大","依据":[{"资料":1,"段落":1,"原文":"好些年没"}]}]}
                """;
        runReviewedReply(first, "chapter-reply-policy-v11", draft, retry, "陈搬进来，陈好些年没给人拆蟹。");
        ArgumentCaptor<LlmRequest> requests = ArgumentCaptor.forClass(LlmRequest.class);
        verify(provider, org.mockito.Mockito.times(3)).stream(requests.capture(), any());
        var messages = requests.getAllValues().get(2).messages();
        assertThat(messages.get(0).content()).contains("时点", "未知", "发起人", "接收人");
        assertThat(messages.get(messages.size() - 1).content()).contains("只复核候选段落 2");
        verify(eventPublisher).publishEvent(ChapterReplyEvent.delta(2L, 12L, 8L, "陈搬进来。\n\n陈好些年没给人拆蟹。"));
    }

    @Test
    void v11RetriesAnEmptyLengthFailureWithoutThinkingOnTheSameBudget() {
        runReviewedReply("", "chapter-reply-policy-v11", "仍在讨论。", "{\"修改\":[]}", "请讨论本章目标",
                emptyLengthFailure());
        ArgumentCaptor<LlmRequest> requests = ArgumentCaptor.forClass(LlmRequest.class);
        verify(provider, org.mockito.Mockito.times(3)).stream(requests.capture(), any());
        var initial = requests.getAllValues().get(1);
        var retry = requests.getAllValues().get(2);
        assertThat(initial.options().thinkingEnabled()).isTrue();
        assertThat(retry.options().thinkingEnabled()).isFalse();
        assertThat(retry.options().maxOutputTokens()).isEqualTo(initial.options().maxOutputTokens());
        assertThat(retry.messages()).isEqualTo(initial.messages());
        verify(eventPublisher).publishEvent(ChapterReplyEvent.delta(2L, 12L, 8L, "仍在讨论。"));
    }

    @Test
    void v11NeverPublishesTruncatedJsonOrUsesAThirdAttempt() {
        var partial = new CompletedCall(new LlmResponseMetadata(
                "deepseek", "test-model", "max_tokens", 100, 200, 300, "request-1"));
        runReviewedReply("{\"修改\":[]}", "chapter-reply-policy-v11", "候选。", "{\"修改\":[]}", "请讨论本章目标",
                partial, partial);
        verify(provider, org.mockito.Mockito.times(3)).stream(any(), any());
        verify(messageMapper, never()).insert(any(ChapterConversationMessageEntity.class));
    }

    @Test
    void v11DoesNotOverrideExplicitReasoningOnTruncation() {
        var configured = new LlmExecutionConfig(new LlmProviderRuntimeConfig(
                "deepseek", "https://api.deepseek.com", "test-key", "test-model", true, false, null),
                new LlmExecutionConfigDescriptor("deepseek", "test-model", 1, 1));
        when(userConfigService.requireAvailableExecutionConfig(ModelTaskRole.EVALUATION_REASONING))
                .thenReturn(configured);
        runReviewedReply("", "chapter-reply-policy-v11", "候选。", "{\"修改\":[]}", "请讨论本章目标",
                emptyLengthFailure());
        verify(provider, org.mockito.Mockito.times(2)).stream(any(), any());
        verify(messageMapper, never()).insert(any(ChapterConversationMessageEntity.class));
    }

    @Test
    void v11DoesNotRetryServiceFailuresEvenWithNoReviewText() {
        runReviewedReply("", "chapter-reply-policy-v11", "候选。", "{\"修改\":[]}", "请讨论本章目标",
                new FailedCall());
        verify(provider, org.mockito.Mockito.times(2)).stream(any(), any());
        verify(messageMapper, never()).insert(any(ChapterConversationMessageEntity.class));
    }

    @Test
    void v11DoesNotRetryCanceledReviews() {
        runReviewedReply("", "chapter-reply-policy-v11", "候选。", "{\"修改\":[]}", "请讨论本章目标",
                new CanceledCall());
        verify(provider, org.mockito.Mockito.times(2)).stream(any(), any());
        verify(messageMapper, never()).insert(any(ChapterConversationMessageEntity.class));
    }

    private LlmStreamCall emptyLengthFailure() {
        var result = new LlmStreamResult(LlmStreamStatus.FAILED,
                new LlmResponseMetadata("deepseek", "test-model", "length", 100, 8192, 8292, "request-1"),
                LlmProviderError.INVALID_RESPONSE);
        LlmStreamCall call = org.mockito.Mockito.mock(LlmStreamCall.class);
        when(call.await()).thenReturn(result);
        return call;
    }

    @Test
    void readerJudgmentKeepsTheWholeQuestionAndOneParagraphReviewAtTheProvider() {
        String author = "你说的我没看懂。他们的关系有哪一处还没立住。只谈判断。";
        runReviewedReply("{\"修改\":[]}", "chapter-reply-policy-v12-evidence",
                "我刚才没说清。", "{\"修改\":[]}", author);
        ArgumentCaptor<LlmRequest> requests = ArgumentCaptor.forClass(LlmRequest.class);
        verify(provider, org.mockito.Mockito.times(2)).stream(requests.capture(), any());
        List<LlmMessage> messages = requests.getAllValues().get(0).messages();
        assertThat(messages).hasSize(2);
        assertThat(messages.get(0).role()).isEqualTo(LlmRole.SYSTEM);
        assertThat(messages.get(0).content()).contains("先把那句话讲明白", "可以没有缺口");
        assertThat(messages.get(1)).isEqualTo(new LlmMessage(LlmRole.USER, author));
        assertThat(requests.getAllValues().get(1).messages().get(0).content()).contains("逐问保留已知答案");
    }

    @Test
    void checkedPreviewKeepsValidSentenceOnRetryWithinTheSameParagraph() {
        String draft = "甲替乙开了门。钥匙是甲送的。我读到了一点迟疑。";
        String author = "乙替甲开了门。钥匙是丙送的。你读到了什么？";
        String first = """
                {"修改":[{"句":1,"错处":"甲替乙开了门","替换":"乙替甲开了门","类别":"行动归属或范围",
                "说明":"开门方向反了","依据":[{"资料":1,"段落":1,"原文":"乙替甲开了门"}]},
                {"句":2,"错处":"甲送的","替换":"丙送的","类别":"明确冲突",
                "说明":"送礼人是丙","依据":[{"资料":1,"段落":1,"原文":"丙给的"}]}]}
                """;
        String retry = """
                {"修改":[{"句":2,"错处":"甲送的","替换":"丙送的","类别":"明确冲突",
                "说明":"送礼人是丙","依据":[{"资料":1,"段落":1,"原文":"钥匙是丙送的"}]}]}
                """;
        runReviewedReply(first, "chapter-reply-policy-v13", draft, retry, author);
        ArgumentCaptor<LlmRequest> requests = ArgumentCaptor.forClass(LlmRequest.class);
        verify(provider, org.mockito.Mockito.times(3)).stream(requests.capture(), any());
        var generation = requests.getAllValues().get(0).messages();
        assertThat(generation.get(0).content()).contains("只答作者本轮关心的问题");
        assertThat(generation.get(1)).isEqualTo(new LlmMessage(LlmRole.USER, author));
        var review = requests.getAllValues().get(1).messages();
        assertThat(review).extracting(LlmMessage::role)
                .containsExactly(LlmRole.SYSTEM, LlmRole.USER, LlmRole.ASSISTANT, LlmRole.USER);
        assertThat(review.get(1).content()).isEqualTo("【资料 1】\n【段落 1】\n" + author);
        assertThat(review.get(2).content()).contains("【候选句 1】", "【候选句 2】", "【候选句 3】");
        var second = requests.getAllValues().get(2).messages();
        assertThat(second.subList(0, review.size())).isEqualTo(review);
        assertThat(second.get(review.size()).content()).contains("只复核候选句 2");
        verify(eventPublisher).publishEvent(ChapterReplyEvent.delta(2L, 12L, 8L,
                "乙替甲开了门。钥匙是丙送的。我读到了一点迟疑。"));
    }

    @Test
    void sentenceReviewNeverPublishesAnUnvalidatedDraftOrAddsAnotherAttempt() {
        runReviewedReply("", "chapter-reply-policy-v13", "甲没有回应。", "{\"修改\":[{\"句\":7}]}",
                "甲点了一下头。", emptyLengthFailure());
        ArgumentCaptor<LlmRequest> requests = ArgumentCaptor.forClass(LlmRequest.class);
        verify(provider, org.mockito.Mockito.times(3)).stream(requests.capture(), any());
        LlmRequest first = requests.getAllValues().get(1);
        LlmRequest retry = requests.getAllValues().get(2);
        assertThat(first.options().thinkingEnabled()).isTrue();
        assertThat(retry.options().thinkingEnabled()).isFalse();
        assertThat(retry.messages()).isEqualTo(first.messages());
        verify(messageMapper, never()).insert(any(ChapterConversationMessageEntity.class));
    }

    @Test
    void retriesTruncatedRecallWithThinkingAndTheSameNumberedEvidence() {
        String reply = "{\"正文\":[],\"只写经过\":false,\"发言\":[1,2]}";
        runReviewedReply(recallLoop(true), "", "chapter-reply-policy-v13", "待检查的草稿", reply,
                "我们上次讨论过哪些办法，正文写了吗？", emptyLengthFailure());
        ArgumentCaptor<LlmRequest> requests = ArgumentCaptor.forClass(LlmRequest.class);
        verify(provider, org.mockito.Mockito.times(3)).stream(requests.capture(), any());
        var first = requests.getAllValues().get(1);
        var retry = requests.getAllValues().get(2);
        assertThat(retry.options()).isEqualTo(first.options());
        assertThat(retry.options().thinkingEnabled()).isTrue();
        assertThat(retry.messages()).hasSize(first.messages().size() + 1)
                .startsWith(first.messages().toArray(LlmMessage[]::new));
        assertThat(retry.messages().get(first.messages().size()).content()).contains("沿用原编号", "整数编号");
        verify(messageMapper).insert(any(ChapterConversationMessageEntity.class));
    }

    @Test
    void retriesWrongReferencesAgainstTheSameTurnsBeforePublishingOnlyTheQuotedAnswer() {
        var loop = recallLoop(true);
        String draft = "是我提的借船，你同意了。";
        runReviewedReply(loop, "{\"发言\":[4]}", "chapter-reply-policy-v13", draft,
                "{\"发言\":[2,1]}", "上次我们聊过哪些办法，谁先提的？");

        ArgumentCaptor<LlmRequest> requests = ArgumentCaptor.forClass(LlmRequest.class);
        verify(provider, org.mockito.Mockito.times(3)).stream(requests.capture(), any());
        var check = requests.getAllValues().get(1).messages();
        assertThat(check.get(1)).isEqualTo(new LlmMessage(LlmRole.USER, "【1】作者：我想借船。"));
        assertThat(check.get(2)).isEqualTo(new LlmMessage(LlmRole.ASSISTANT, "【2】助手：还可以坐巴士。"));
        assertThat(check).hasSize(4).endsWith(new LlmMessage(LlmRole.USER, "上次我们聊过哪些办法，谁先提的？"));
        assertThat(check).extracting(LlmMessage::content).noneMatch(text -> text.contains(draft));
        var retried = requests.getAllValues().get(2).messages();
        assertThat(retried.subList(0, check.size())).isEqualTo(check);
        assertThat(retried.get(check.size()).content()).contains("沿用原编号").doesNotContain("文学解读");
        verify(loop, org.mockito.Mockito.times(2)).lookup(any(), org.mockito.ArgumentMatchers.eq(List.of()));
        verify(loop, never()).discussionContext(any(), any(), any(), any());
        ArgumentCaptor<ChapterConversationMessageEntity> saved =
                ArgumentCaptor.forClass(ChapterConversationMessageEntity.class);
        verify(messageMapper).insert(saved.capture());
        String reply = saved.getValue().getContent();
        assertThat(reply).containsSubsequence("你当时说过「我想借船。」", "我后来说「还可以坐巴士。」")
                .doesNotContain("同意了", "【", "发言");
        verify(eventPublisher).publishEvent(ChapterReplyEvent.delta(2L, 12L, 8L, reply));
        verify(eventPublisher, never()).publishEvent(ChapterReplyEvent.delta(2L, 12L, 8L, draft));
    }

    @Test
    void neverPublishesInventedSpeakersWhenTheRetryAlsoFails() {
        String draft = "你已经同意乘船。";
        runReviewedReply(recallLoop(true), "{\"发言\":[99]}", "chapter-reply-policy-v13", draft,
                "{\"发言\":[1],\"发言人\":\"助手\"}", "我上次说过什么？");
        verify(provider, org.mockito.Mockito.times(3)).stream(any(), any());
        verify(messageMapper, never()).insert(any(ChapterConversationMessageEntity.class));
        verify(eventPublisher, never()).publishEvent(ChapterReplyEvent.delta(2L, 12L, 8L, draft));
    }

    @Test
    void ordinaryPreviewStillChecksSentencesWhenStoryToolsAreOff() {
        var loop = recallLoop(false);
        String draft = "你考虑过借船。";
        runReviewedReply(loop, "{\"修改\":[]}", "chapter-reply-policy-v13", draft,
                "", "上次我们聊过哪些办法？");
        verify(loop, never()).lookup(any(), any());
        verify(provider, org.mockito.Mockito.times(2)).stream(any(), any());
        verify(eventPublisher).publishEvent(ChapterReplyEvent.delta(2L, 12L, 8L, draft));
    }

    @Test
    void requestsSeparateNotesWhenCheckingDiscussionAgainstSettings() {
        String question = "我们上次讨论过哪些方案？对照设定表确认一下。";
        runReviewedReply(recallLoop(true), "{\"正文\":[],\"资料\":[],\"只写经过\":false,\"发言\":[1]}",
                "chapter-reply-policy-v13", "待检查的草稿", "", question);
        ArgumentCaptor<LlmRequest> requests = ArgumentCaptor.forClass(LlmRequest.class);
        verify(provider, org.mockito.Mockito.times(2)).stream(requests.capture(), any());
        var check = requests.getAllValues().get(1).messages();
        assertThat(check.get(0).content()).contains("“资料”", "\"资料\":[]");
        assertThat(check).hasSize(4).endsWith(new LlmMessage(LlmRole.USER, "【1】作者：我想借船。"),
                new LlmMessage(LlmRole.ASSISTANT, "【2】助手：还可以坐巴士。"), new LlmMessage(LlmRole.USER, question));
    }

    private StoryToolLoop recallLoop(boolean enabled) {
        var loop = org.mockito.Mockito.mock(StoryToolLoop.class);
        when(loop.enabled()).thenReturn(enabled);
        if (enabled) {
            when(loop.lookup(any(), any())).thenReturn(new StoryToolLoop.Result("bound", List.of()));
        }
        return loop;
    }

    @Test
    void frozenV7KeepsNonThinkingMainAndTwoReviewStages() {
        runReviewedReply("{\"修改\":[]}");
        ArgumentCaptor<LlmRequest> requests = ArgumentCaptor.forClass(LlmRequest.class);
        verify(provider, org.mockito.Mockito.times(3)).stream(requests.capture(), any());
        assertThat(requests.getAllValues().get(0).options().thinkingEnabled()).isNull();
    }

    private void runReviewedReply(String review, String policyVersion) {
        runReviewedReply(review, policyVersion, "已经决定起稿。",
                review.contains("不存在") ? review : "{\"修改\":[]}", "请讨论本章目标");
    }

    private void runReviewedReply(String review, String policyVersion, String draft, String retry, String author,
            LlmStreamCall... reviewCalls) {
        runReviewedReply(null, review, policyVersion, draft, retry, author, reviewCalls);
    }

    private void runReviewedReply(StoryToolLoop loop, String review, String policyVersion, String draft,
            String retry, String author, LlmStreamCall... reviewCalls) {
        ChapterConversationMessageEntity original = userMessage();
        original.setContent(author);
        when(messageMapper.selectById(11L)).thenReturn(original);
        AiTaskEntity task = task("queued", 0);
        task.setTaskInputJson("""
                {"schemaVersion":3,"messageId":11,"conversationId":8,"replyMode":"explore","replyDepth":"balanced",
                 "replyScope":{"primaryIntent":"explore_direction","targetType":"current_discussion",
                 "allowedChanges":"discussion_expansion","maxCandidates":1,"allowNewTerms":false},
                 "controlSource":"message","policyVersion":"chapter-reply-policy-v7",
                 "contextAuthorityVersion":"story-context-authority-v2","convergenceApplied":false}
                """.replace("chapter-reply-policy-v7", policyVersion));
        when(taskMapper.selectById(12L)).thenReturn(task);
        when(taskMapper.update(any(), any())).thenReturn(1);
        when(providerFactory.create(any())).thenReturn(provider);
        when(provider.capabilities()).thenReturn(new LlmProviderCapabilities(true, true, false, 32768, 8192));
        java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
        org.mockito.Mockito.doAnswer(invocation -> {
            java.util.function.Consumer<LlmStreamEvent> consumer = invocation.getArgument(1);
            int index = calls.getAndIncrement();
            consumer.accept(new LlmStreamEvent.TextDelta(index == 0 ? draft : index == 1 ? review : retry));
            return index > 0 && index <= reviewCalls.length ? reviewCalls[index - 1] : new CompletedCall();
        }).when(provider).stream(any(), any());
        lenient().when(messageMapper.insert(any(ChapterConversationMessageEntity.class))).thenAnswer(invocation -> {
            ChapterConversationMessageEntity message = invocation.getArgument(0);
            message.setId(99L);
            return 1;
        });
        if (loop != null) {
            var turns = List.of(
                    new StoryContextItem(StoryContextSourceType.CONVERSATION_TURN, "4:5:user", "1", null,
                            "USER", "我想借船。", false, 600, 400, 8, 8, "INCLUDED"),
                    new StoryContextItem(StoryContextSourceType.CONVERSATION_TURN, "4:5:assistant", "1", null,
                            "ASSISTANT", "还可以坐巴士。", false, 600, 401, 14, 14, "INCLUDED"),
                    new StoryContextItem(StoryContextSourceType.USER_INPUT, "11", null, null,
                            "USER", author, true, 1000, 500, 6, 6, "INCLUDED"));
            when(contextBindingService.buildAndAttach(any(), any())).thenReturn(new StoryContextSnapshot(
                    88L, "chapter_discussion:1:2:8", 1L, 2L, 8L,
                    StoryContextProfile.CHAPTER_DISCUSSION, 2, 1,
                    32768, 1536, 20000, 120, "hash", turns, List.of(), null));
        }
        var runner = new ConversationReplyTaskRunner(taskMapper, messageMapper, userConfigService, providerFactory,
                new ConversationReplyPersistenceService(taskMapper, messageMapper), eventPublisher,
                new LlmStreamCallRegistry(), loop == null ? null : contextBindingService);
        runner.setToolLoop(loop);
        runner.run(12L);
        assertThat(calls.get()).isBetween(2, 3);
        ArgumentCaptor<LlmRequest> requests = ArgumentCaptor.forClass(LlmRequest.class);
        verify(provider, org.mockito.Mockito.times(calls.get())).stream(requests.capture(), any());
        assertThat(requests.getAllValues().get(1).options().responseFormat()).isEqualTo(LlmResponseFormat.JSON_OBJECT);
        boolean evidence = List.of("chapter-reply-policy-v10", "chapter-reply-policy-v11",
                "chapter-reply-policy-v12-evidence", "chapter-reply-policy-v13").contains(policyVersion);
        int sourceIndex = evidence ? 1 : 2;
        assertThat(requests.getAllValues().get(1).messages().get(sourceIndex).role()).isEqualTo(LlmRole.USER);
    }

    private ChapterConversationMessageEntity userMessage() {
        ChapterConversationMessageEntity message = new ChapterConversationMessageEntity();
        message.setId(11L);
        message.setConversationId(8L);
        message.setChapterId(2L);
        message.setMessageRole("user");
        message.setContent("请讨论本章目标");
        message.setAiTaskId(12L);
        message.setDeleted(0);
        return message;
    }

    private static final class CompletedCall implements LlmStreamCall {

        private final LlmResponseMetadata metadata;

        private CompletedCall() {
            this(null);
        }

        private CompletedCall(LlmResponseMetadata metadata) {
            this.metadata = metadata;
        }

        @Override
        public boolean cancel() {
            return false;
        }

        @Override
        public LlmStreamResult await() {
            return new LlmStreamResult(LlmStreamStatus.COMPLETED, metadata, null);
        }

        @Override
        public boolean isDone() {
            return true;
        }
    }

    private static final class CanceledCall implements LlmStreamCall {

        @Override
        public boolean cancel() {
            return false;
        }

        @Override
        public LlmStreamResult await() {
            return new LlmStreamResult(LlmStreamStatus.CANCELED, null, null);
        }

        @Override
        public boolean isDone() {
            return true;
        }
    }

    private static final class FailedCall implements LlmStreamCall {

        @Override
        public boolean cancel() {
            return false;
        }

        @Override
        public LlmStreamResult await() {
            return new LlmStreamResult(
                    LlmStreamStatus.FAILED,
                    null,
                    LlmProviderError.SERVICE_UNAVAILABLE);
        }

        @Override
        public boolean isDone() {
            return true;
        }
    }
}
