package com.dugnan.moqi.chapter.stream;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.LinkedHashMap;
import java.util.ArrayList;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.JsonNode;

import com.dugnan.moqi.chapter.entity.AiTaskEntity;
import com.dugnan.moqi.chapter.entity.ChapterConversationMessageEntity;
import com.dugnan.moqi.chapter.interaction.DiscussionInteractionCodec;
import com.dugnan.moqi.chapter.interaction.DiscussionInteractionCodec.AssistantResult;
import com.dugnan.moqi.chapter.interaction.DiscussionInteractionCodec.StructuredOutputException;
import com.dugnan.moqi.chapter.interaction.ConversationReplyContentSanitizer;
import com.dugnan.moqi.chapter.focus.ChapterDiscussionFocusResolver;
import com.dugnan.moqi.chapter.focus.ResolvedDiscussionFocus;
import com.dugnan.moqi.chapter.mapper.AiTaskMapper;
import com.dugnan.moqi.chapter.mapper.ChapterConversationMessageMapper;
import com.dugnan.moqi.chapter.policy.ConversationReplyPromptCompiler;
import com.dugnan.moqi.chapter.policy.ChapterReplyGrounding;
import com.dugnan.moqi.chapter.policy.DiscussionRecallReview;
import com.dugnan.moqi.chapter.policy.ParagraphEvidenceReview;
import com.dugnan.moqi.chapter.policy.ChapterDiscussionPromptV9;
import com.dugnan.moqi.chapter.policy.ChapterDiscussionPromptV12;
import com.dugnan.moqi.context.ConservativeTokenEstimator;
import com.dugnan.moqi.chapter.policy.ConversationReplyTaskInputV1;
import com.dugnan.moqi.chapter.policy.DefaultReplyPolicyResolver;
import com.dugnan.moqi.chapter.policy.ReplyDepth;
import com.dugnan.moqi.chapter.policy.ReplyMode;
import com.dugnan.moqi.chapter.policy.ResolvedReplyPolicy;
import com.dugnan.moqi.common.exception.BusinessException;
import com.dugnan.moqi.common.api.PublicFailureFactory;
import com.dugnan.moqi.config.service.UserConfigService;
import com.dugnan.moqi.context.StoryContextBuildCommand;
import com.dugnan.moqi.context.MessageReference;
import com.dugnan.moqi.context.StoryContextProfile;
import com.dugnan.moqi.context.StoryContextFocus;
import com.dugnan.moqi.context.StoryContextFocus.StoryContextFocusSource;
import com.dugnan.moqi.context.StoryContextSnapshot;
import com.dugnan.moqi.context.StoryContextTaskBindingException;
import com.dugnan.moqi.context.StoryContextTaskBindingService;
import com.dugnan.moqi.context.StoryToolJournal;
import com.dugnan.moqi.context.StoryToolJournal.Stage;
import com.dugnan.moqi.context.StoryToolLoop;
import com.dugnan.moqi.llm.LlmCallContext;
import com.dugnan.moqi.llm.LlmExecutionConfig;
import com.dugnan.moqi.llm.LlmProvider;
import com.dugnan.moqi.llm.LlmProviderError;
import com.dugnan.moqi.llm.LlmProviderException;
import com.dugnan.moqi.llm.LlmProviderFactory;
import com.dugnan.moqi.llm.LlmProviderRuntimeConfig;
import com.dugnan.moqi.llm.LlmMessage;
import com.dugnan.moqi.llm.LlmOptions;
import com.dugnan.moqi.llm.LlmRole;
import com.dugnan.moqi.llm.LlmRequest;
import com.dugnan.moqi.llm.LlmResponseFormat;
import com.dugnan.moqi.llm.LlmStreamCall;
import com.dugnan.moqi.llm.LlmStreamCallRegistry;
import com.dugnan.moqi.llm.LlmStreamEvent;
import com.dugnan.moqi.llm.LlmStreamResult;
import com.dugnan.moqi.llm.LlmStreamStatus;
import com.dugnan.moqi.llm.ModelTaskRole;

/**
 * @author dgn
 * @date 2026-07-22
 * @description 执行章节讨论回复任务，并将模型增量转换为应用事件。
 */
@Component
public class ConversationReplyTaskRunner {

    private static final ConversationReplyPromptCompiler PROMPT_COMPILER =
            new ConversationReplyPromptCompiler();
    private static final int DEFAULT_CONTEXT_WINDOW_TOKENS = 32768;
    private static final int MIN_CONTEXT_WINDOW_TOKENS = 2;
    private static final int MIN_INPUT_RESERVE_TOKENS = 1024;
    private static final int SUMMARY_MAX_OUTPUT_TOKENS = 4096;
    private static final int SUMMARY_BASE_OUTPUT_TOKENS = 1536;
    private static final int SUMMARY_TOKENS_PER_MESSAGE = 64;
    private static final int MAX_REVIEW_ATTEMPTS = 2;
    private static final int SHORT_REPLY_CODE_POINTS = 128;
    private static final int SHORT_REVIEW_TOKENS = 4096;
    private static final String REVIEW_CHANGES = "修改";
    private static final String REVIEW_CATEGORY = "类别";
    private static final int TOOL_EVIDENCE_RESERVE = 3072;
    private static final String THINKING_PROVIDER = "deepseek";

    private static final Logger LOGGER = LoggerFactory.getLogger(ConversationReplyTaskRunner.class);

    private static final String TASK_TYPE = "conversation_reply";
    private static final String FACT_CORRECTION = "fact_correction";
    private static final String STATUS_QUEUED = "queued";
    private static final String STATUS_RUNNING = "running";
    private static final String STATUS_CANCELING = "canceling";
    private static final String FINISH_REASON_LENGTH = "length";
    private static final String FINISH_REASON_MAX_TOKENS = "max_tokens";
    private static final String STATUS_SUCCEEDED = "succeeded";
    private static final String STATUS_FAILED = "failed";

    private final AiTaskMapper taskMapper;
    private final ChapterConversationMessageMapper messageMapper;
    private final UserConfigService userConfigService;
    private final LlmProviderFactory providerFactory;
    private final ConversationReplyPersistenceService persistenceService;
    private final ApplicationEventPublisher eventPublisher;
    private final LlmStreamCallRegistry callRegistry;
    private final StoryContextTaskBindingService contextBindingService;
    private final ChapterDiscussionFocusResolver focusResolver;
    private final ObjectMapper objectMapper;
    private StoryToolLoop toolLoop;

    @Autowired
    void setToolLoop(StoryToolLoop toolLoop) {
        this.toolLoop = toolLoop;
    }

    /**
     * 创建完整接入上下文引擎与讨论对焦的回复任务执行器。
     *
     * @param taskMapper AI 任务数据访问对象
     * @param messageMapper 会话消息数据访问对象
     * @param userConfigService 用户配置服务
     * @param providerFactory LLM Provider 工厂
     * @param persistenceService 回复持久化服务
     * @param eventPublisher 应用事件发布器
     * @param callRegistry 流式调用注册表
     * @param contextBindingService 故事上下文绑定服务
     * @param focusResolver 讨论对焦解析器
     * @param objectMapper JSON 映射器
     */
    @Autowired
    public ConversationReplyTaskRunner(
            AiTaskMapper taskMapper,
            ChapterConversationMessageMapper messageMapper,
            UserConfigService userConfigService,
            LlmProviderFactory providerFactory,
            ConversationReplyPersistenceService persistenceService,
            ApplicationEventPublisher eventPublisher,
            LlmStreamCallRegistry callRegistry,
            StoryContextTaskBindingService contextBindingService,
            ChapterDiscussionFocusResolver focusResolver,
            ObjectMapper objectMapper) {
        this.taskMapper = taskMapper;
        this.messageMapper = messageMapper;
        this.userConfigService = userConfigService;
        this.providerFactory = providerFactory;
        this.persistenceService = persistenceService;
        this.eventPublisher = eventPublisher;
        this.callRegistry = callRegistry;
        this.contextBindingService = contextBindingService;
        this.focusResolver = focusResolver;
        this.objectMapper = objectMapper;
    }

    /**
     * 保留无上下文引擎的构造入口，供既有单元测试和轻量调用方使用。
     *
     * @param taskMapper AI 任务数据访问对象
     * @param messageMapper 会话消息数据访问对象
     * @param userConfigService 用户配置服务
     * @param providerFactory LLM Provider 工厂
     * @param persistenceService 回复持久化服务
     * @param eventPublisher 应用事件发布器
     * @param callRegistry 流式调用注册表
     */
    public ConversationReplyTaskRunner(
            AiTaskMapper taskMapper,
            ChapterConversationMessageMapper messageMapper,
            UserConfigService userConfigService,
            LlmProviderFactory providerFactory,
            ConversationReplyPersistenceService persistenceService,
            ApplicationEventPublisher eventPublisher,
            LlmStreamCallRegistry callRegistry) {
        this(taskMapper, messageMapper, userConfigService, providerFactory, persistenceService,
                eventPublisher, callRegistry, null, null, null);
    }

    /**
     * 保留只接入 Story Context Engine、不含讨论对焦解析器的构造入口。
     *
     * @param taskMapper AI 任务数据访问对象
     * @param messageMapper 会话消息数据访问对象
     * @param userConfigService 用户配置服务
     * @param providerFactory LLM Provider 工厂
     * @param persistenceService 回复持久化服务
     * @param eventPublisher 应用事件发布器
     * @param callRegistry 流式调用注册表
     * @param contextBindingService 故事上下文绑定服务
     */
    public ConversationReplyTaskRunner(
            AiTaskMapper taskMapper,
            ChapterConversationMessageMapper messageMapper,
            UserConfigService userConfigService,
            LlmProviderFactory providerFactory,
            ConversationReplyPersistenceService persistenceService,
            ApplicationEventPublisher eventPublisher,
            LlmStreamCallRegistry callRegistry,
            StoryContextTaskBindingService contextBindingService) {
        this(
                taskMapper,
                messageMapper,
                userConfigService,
                providerFactory,
                persistenceService,
                eventPublisher,
                callRegistry,
                contextBindingService,
                null,
                null);
    }

    /**
     * 保留同时接入上下文引擎和讨论对焦解析器的兼容构造入口。
     *
     * @param taskMapper AI 任务数据访问对象
     * @param messageMapper 会话消息数据访问对象
     * @param userConfigService 用户配置服务
     * @param providerFactory LLM Provider 工厂
     * @param persistenceService 回复持久化服务
     * @param eventPublisher 应用事件发布器
     * @param callRegistry 流式调用注册表
     * @param contextBindingService 故事上下文绑定服务
     * @param focusResolver 讨论对焦解析器
     */
    public ConversationReplyTaskRunner(
            AiTaskMapper taskMapper,
            ChapterConversationMessageMapper messageMapper,
            UserConfigService userConfigService,
            LlmProviderFactory providerFactory,
            ConversationReplyPersistenceService persistenceService,
            ApplicationEventPublisher eventPublisher,
            LlmStreamCallRegistry callRegistry,
            StoryContextTaskBindingService contextBindingService,
            ChapterDiscussionFocusResolver focusResolver) {
        this(taskMapper, messageMapper, userConfigService, providerFactory, persistenceService,
                eventPublisher, callRegistry, contextBindingService, focusResolver, null);
    }

    /**
     * 执行一个 queued 讨论回复任务并发布流式事件。
     *
     * @param taskId 任务 ID
     */
    public void run(Long taskId) {
        AiTaskEntity task = taskId == null ? null : taskMapper.selectById(taskId);
        if (task == null || Integer.valueOf(1).equals(task.getDeleted())
                || !TASK_TYPE.equals(task.getTaskType()) || !claim(task)) {
            return;
        }
        String diagnosticRef = PublicFailureFactory.newDiagnosticRef();
        try (MDC.MDCCloseable ignored = MDC.putCloseable("diagnosticRef", diagnosticRef)) {
            executeClaimedTask(task);
        }
    }

    private void executeClaimedTask(AiTaskEntity task) {
        ProviderCallState state = new ProviderCallState();
        try {
            performProviderCall(task, state);
        } catch (ConversationReplyTaskCanceledException exception) {
            stopCanceledTask(task, state);
        } catch (StoryContextTaskBindingException exception) {
            // 快照关联竞争失败时保持任务终态，不调用模型。
        } catch (StructuredOutputException exception) {
            LOGGER.warn(
                    "章节讨论结构化回复无法安全恢复，taskId={}, chapterId={}, reason={}",
                    task.getId(), task.getChapterId(), exception.getMessage());
            fail(task, "CONVERSATION_REPLY_JSON_INVALID", exception.getMessage());
        } catch (ConversationReplyTruncatedException exception) {
            fail(task, "CONVERSATION_REPLY_TRUNCATED", exception.getMessage());
        } catch (LlmProviderException exception) {
            if (!stopCanceledTask(task, state)) {
                fail(task, exception.getError().name(), exception.getMessage());
            }
        } catch (BusinessException exception) {
            if (!stopCanceledTask(task, state)) {
                fail(task, exception.getErrorCode().name(), exception.getMessage());
            }
        } catch (RuntimeException exception) {
            LOGGER.error(
                    "章节讨论回复任务发生未预期异常，taskId={}, chapterId={}, exceptionType={}",
                    task.getId(),
                    task.getChapterId(),
                    exception.getClass().getName(),
                    exception);
            if (!stopCanceledTask(task, state)) {
                fail(task, "INTERNAL_ERROR", "AI 回复生成失败，请稍后重试");
            }
        } finally {
            callRegistry.unregister(task.getId(), state.call);
        }
    }

    private void performProviderCall(AiTaskEntity task, ProviderCallState state) {
        ChapterConversationMessageEntity input = requireInputMessage(task);
        state.input = input;
        ConversationReplyTaskInputV1 taskInput = readTaskInput(task, input);
        LlmExecutionConfig executionConfig = userConfigService.requireAvailableExecutionConfig(taskInput.replyDepth() == ReplyDepth.DEEP
                ? ModelTaskRole.DISCUSSION_DEEP : ModelTaskRole.DISCUSSION_FAST);
        LlmProvider provider = providerFactory.create(executionConfig.runtimeConfig());
        StringBuilder response = state.response;
        state.restored = task.getContextSnapshotId() != null;
        StoryContextSnapshot contextSnapshot = buildContext(task, input, provider, taskInput);
        state.discussion = lookup(task, state, contextSnapshot, taskInput, executionConfig, null);
        provider = providerFactory.createObserved(
                executionConfig,
                LlmCallContext.builder(TASK_TYPE, "generate_reply")
                        .workId(task.getWorkId())
                        .chapterId(task.getChapterId())
                        .aiTaskId(task.getId())
                        .conversationId(taskInput.conversationId())
                        .logicalCallId("ai-task:" + task.getId() + ":reply")
                        .promptTemplateVersion(taskInput.policyVersion()
                                + (state.discussion.fingerprint() == null ? "" : "-story-v10"))
                        .sourceFingerprint(fingerprint(contextSnapshot, state.discussion))
                        .replyPolicy(
                                taskInput.replyMode().name().toLowerCase(Locale.ROOT),
                                taskInput.replyDepth().name().toLowerCase(Locale.ROOT),
                                scopeSummary(taskInput),
                                taskInput.controlSource(),
                                taskInput.policyVersion())
                        .build());
        eventPublisher.publishEvent(ChapterReplyEvent.started(
                task.getChapterId(), task.getId(), input.getConversationId()));
        boolean structured = isStructuredInteraction(taskInput.replyMode());
        boolean reviewRequired = ChapterReplyGrounding.required(taskInput);
        boolean delayedOutput = structured || isCurrentFactCorrection(taskInput) || reviewRequired;
        state.publishPartial = !delayedOutput;
        state.generationRequest = contextSnapshot == null ? request(input, taskInput)
                : request(contextSnapshot, taskInput, state.discussion);
        register(task, state, provider.stream(state.generationRequest,
                event -> appendDelta(task, input.getConversationId(), state, event, !delayedOutput)));
        LlmStreamResult streamResult = state.call.await();
        ensureCompleted(streamResult);
        ensureNotTruncated(taskInput, streamResult);
        ensureRunning(task);
        if (reviewRequired) {
            ensureCompleteReviewText(streamResult);
            LlmExecutionConfig reviewConfig = userConfigService.requireAvailableExecutionConfig(ModelTaskRole.EVALUATION_REASONING);
            var reviewCapabilities = providerFactory.create(reviewConfig.runtimeConfig()).capabilities();
            String reviewed = reviewReply(task, state, taskInput, contextSnapshot, reviewConfig,
                    reviewCapabilities.maxContextTokens(), reviewCapabilities.maxOutputTokens(),
                    streamResult.metadata() == null ? null : streamResult.metadata().modelCallId());
            response.setLength(0);
            response.append(reviewed);
        }
        AssistantResult result = structured
                ? parseStructuredResult(task, taskInput, response.toString())
                : new AssistantResult(response.toString(), null, null);
        result = new AssistantResult(
                ConversationReplyContentSanitizer.stripLeadingCandidateNotices(result.content()),
                result.interaction(),
                result.interactionJson(),
                result.degradationReason());
        result = normalizeFactCorrection(taskInput, result);
        if (result.degradationReason() != null) {
            LOGGER.warn(
                    "章节讨论结构化回复已降级为普通文本，taskId={}, chapterId={}, reason={}",
                    task.getId(), task.getChapterId(), result.degradationReason());
        }
        if (delayedOutput && StringUtils.hasText(result.content())) {
            eventPublisher.publishEvent(ChapterReplyEvent.delta(
                    task.getChapterId(), task.getId(), input.getConversationId(), result.content()));
        }
        Long messageId = persistenceService.complete(task, input, result.content(), result.interactionJson());
        eventPublisher.publishEvent(ChapterReplyEvent.completed(
                task.getChapterId(), task.getId(), input.getConversationId(), messageId));
    }

    private void register(AiTaskEntity task, ProviderCallState state, LlmStreamCall next) {
        if (state.call == null) {
            callRegistry.register(task.getId(), next);
        } else {
            callRegistry.replace(task.getId(), state.call, next);
        }
        state.call = next;
    }

    private StoryToolLoop.Result lookup(AiTaskEntity task, ProviderCallState state, StoryContextSnapshot snapshot,
            ConversationReplyTaskInputV1 input, LlmExecutionConfig config, String draft) {
        if (toolLoop == null || snapshot == null || input.replyMode() != ReplyMode.EXPLORE
                || snapshot.profile() != StoryContextProfile.CHAPTER_DISCUSSION || isCurrentFactCorrection(input)
                || ChapterDiscussionPromptV12.judgmentOrClosing(state.input.getContent())
                || snapshot.inputBudgetTokens() - snapshot.estimatedInputTokens() < TOOL_EVIDENCE_RESERVE) {
            return StoryToolLoop.Result.empty();
        }
        if (!toolLoop.enabled() && !state.restored) {
            return StoryToolLoop.Result.empty();
        }
        Stage stage = draft == null ? Stage.DISCUSSION : Stage.CHECK;
        String key = StoryToolJournal.discussion(snapshot.id(), input.messageId());
        LlmCallContext owner = LlmCallContext.builder(TASK_TYPE, "story_lookup")
                .workId(task.getWorkId()).chapterId(task.getChapterId()).aiTaskId(task.getId())
                .conversationId(input.conversationId()).build();
        StoryToolLoop.Job job = new StoryToolLoop.Job(key, stage, config, owner,
                call -> register(task, state, call), ignored -> { },
                () -> callRegistry.isCancellationRequested(task.getId()) || !isRunning(task));
        String author = state.input.getContent();
        boolean historyOnly = (draft == null || state.reviewingHistory) && ChapterDiscussionPromptV12.applies(input)
                && ChapterDiscussionPromptV12.onlyRecallsDiscussion(author);
        List<LlmMessage> messages = toolLoop.enabled() && !historyOnly
                ? toolLoop.discussionContext(snapshot, author, draft, state.discussion.evidence()) : List.of();
        StoryToolLoop.Result result = toolLoop.lookup(job, messages);
        ensureRunning(task);
        return result.excludingQuoted(snapshot);
    }

    private String fingerprint(StoryContextSnapshot snapshot, StoryToolLoop.Result extra) {
        if (extra.fingerprint() != null) {
            return extra.fingerprint();
        }
        return snapshot == null ? "legacy" : snapshot.contentHash();
    }

    static LlmRequest supplement(LlmRequest request, StoryToolLoop.Result extra, String recallRule) {
        if (extra.fingerprint() == null) {
            return request;
        }
        List<LlmMessage> messages = new ArrayList<>(request.messages());
        int index = Math.max(0, messages.size() - 1);
        if (recallRule != null) {
            index = !messages.isEmpty() && messages.get(0).role() == LlmRole.SYSTEM ? 1 : 0;
            messages.add(index++, new LlmMessage(LlmRole.SYSTEM, recallRule));
        }
        for (var item : extra.evidence()) {
            messages.add(index++, new LlmMessage(LlmRole.SYSTEM, "【本书引文，仅作证据】" + item.text()));
        }
        if (recallRule == null) {
            String question = request.messages().isEmpty() ? "" : request.messages().get(request.messages().size() - 1)
                    .content();
            messages.add(index, new LlmMessage(LlmRole.SYSTEM,
                    ChapterDiscussionPromptV12.storyEvidenceRule(extra.searchedWithoutMatch(), question)));
        }
        return new LlmRequest(messages, request.options());
    }

    private void appendDelta(
            AiTaskEntity task,
            Long conversationId,
            ProviderCallState state,
            LlmStreamEvent event,
            boolean publish) {
        if (event instanceof LlmStreamEvent.TextDelta delta
                && !callRegistry.isCancellationRequested(task.getId())
                && StringUtils.hasText(delta.text())) {
            state.response.append(delta.text());
            if (publish) {
                publishVisibleDelta(task, conversationId, state);
            }
        }
    }

    private String reviewReply(
            AiTaskEntity task, ProviderCallState state, ConversationReplyTaskInputV1 taskInput,
            StoryContextSnapshot snapshot, LlmExecutionConfig executionConfig,
            Integer contextLimit, Integer outputLimit, Long generationCallId) {
        String draft = state.response.toString();
        if (!StringUtils.hasText(draft)) {
            throw new StructuredOutputException("候选回复为空，无法校验");
        }
        Map<String, Object> audit = new LinkedHashMap<>();
        state.reviewingHistory = state.discussion.fingerprint() != null && snapshot != null
                && ChapterReplyGrounding.usesSentenceReview(taskInput)
                && ChapterDiscussionPromptV12.recallsDiscussion(state.input.getContent());
        state.check = lookup(task, state, snapshot, taskInput, executionConfig, draft);
        if (state.check.fingerprint() != null) {
            audit.put("toolTraceHash", state.check.fingerprint());
        }
        audit.put("draft", draft);
        audit.put("generationRequest", state.generationRequest);
        audit.put("generationCallId", generationCallId);
        List<Map<String, Object>> stages = new ArrayList<>();
        audit.put("stages", stages);
        String facts = ChapterReplyGrounding.usesCombinedReview(taskInput) ? draft
                : reviewStage(task, state, taskInput, snapshot, executionConfig,
                        contextLimit, outputLimit, draft, true, audit, stages);
        String content = reviewStage(task, state, taskInput, snapshot, executionConfig,
                contextLimit, outputLimit, facts, false, audit, stages);
        audit.put("status", "validated");
        audit.put("content", content);
        saveReview(task, audit);
        return content;
    }

    private List<LlmMessage> reviewSources(ProviderCallState state, StoryContextSnapshot snapshot,
            boolean bySentence) {
        List<LlmMessage> sources = bySentence && snapshot != null
                ? ChapterReplyGrounding.sentenceSources(snapshot.items())
                : ChapterReplyGrounding.sources(snapshot, state.input.getContent());
        if (state.check.evidence().isEmpty()) {
            return sources;
        }
        List<LlmMessage> combined = new ArrayList<>(sources);
        state.check.evidence()
                .forEach(item -> combined.add(new LlmMessage(LlmRole.SYSTEM, item.text())));
        return List.copyOf(combined);
    }

    private String reviewStage(
            AiTaskEntity task, ProviderCallState state, ConversationReplyTaskInputV1 taskInput,
            StoryContextSnapshot snapshot, LlmExecutionConfig executionConfig,
            Integer contextLimit, Integer outputLimit, String draft, boolean factsOnly,
            Map<String, Object> audit, List<Map<String, Object>> stages) {
        boolean bySentence = ChapterReplyGrounding.usesSentenceReview(taskInput);
        List<LlmMessage> sources = state.reviewingHistory ? List.of() : reviewSources(state, snapshot, bySentence);
        int budget = outputLimit == null ? ChapterReplyGrounding.OUTPUT_TOKENS
                : Math.min(outputLimit, ChapterReplyGrounding.OUTPUT_TOKENS);
        boolean combined = ChapterReplyGrounding.usesCombinedReview(taskInput);
        boolean evidenceReview = ChapterReplyGrounding.usesEvidenceReview(taskInput);
        ChapterReplyGrounding.Review review = null;
        if (bySentence) {
            budget = sentenceBudget(budget, taskInput.replyDepth(), executionConfig.runtimeConfig(),
                    state.check, draft);
            review = state.reviewingHistory
                    ? new DiscussionRecallReview(snapshot, state.check.evidence(), state.input.getContent(),
                            objectMapper())
                    : ParagraphEvidenceReview.bySentence(draft, sources, objectMapper());
        } else if (ChapterReplyGrounding.usesParagraphReview(taskInput)) {
            review = new ParagraphEvidenceReview(draft, sources, objectMapper());
        }
        LlmRequest request = review == null
                ? ChapterReplyGrounding.request(sources, draft, budget, factsOnly, combined, evidenceReview)
                : review.request(budget);
        request = configureReviewThinking(request, executionConfig.runtimeConfig());
        String phase = combined ? "combined" : factsOnly ? "facts" : "judgement";
        List<Map<String, Object>> attempts = new ArrayList<>();
        Map<String, Object> stage = reviewStageAudit(phase, request, draft, attempts);
        stages.add(stage);
        audit.put("status", "pending");
        saveReview(task, audit);
        for (int attempt = 1; attempt <= MAX_REVIEW_ATTEMPTS; attempt++) {
            ensureRunning(task);
            validateReviewBudget(request, budget, contextLimit);
            Map<String, Object> record = new LinkedHashMap<>();
            record.put("request", request);
            attempts.add(record);
            try {
                String raw = requestReview(task, state, taskInput, snapshot, executionConfig, request,
                        attempt, phase, record);
                stage.put("raw", raw);
                audit.put("status", "received");
                saveReview(task, audit);
                if (factsOnly) {
                    validateFactReviewScope(raw);
                }
                String content = review == null
                        ? ChapterReplyGrounding.apply(draft, raw, sources, objectMapper(), combined, evidenceReview)
                        : review.apply(raw);
                recordAcceptedEdits(record, review, bySentence);
                stage.put("status", "validated");
                stage.put("content", content);
                saveReview(task, audit);
                ensureRunning(task);
                return content;
            } catch (StructuredOutputException | ConversationReplyTruncatedException invalid) {
                record.put("error", invalid.getMessage());
                recordAcceptedEdits(record, review, bySentence);
                audit.put("status", "invalid");
                saveReview(task, audit);
                if (attempt == MAX_REVIEW_ATTEMPTS) {
                    throw invalid;
                }
                if (invalid instanceof ConversationReplyTruncatedException truncated) {
                    request = retryTruncatedReview(request, review, executionConfig.runtimeConfig(), truncated);
                } else {
                    String instructions = review == null
                            ? retryInstructions(evidenceReview, combined) : review.retryInstructions();
                    if (!state.reviewingHistory) {
                        instructions += "保留成立的内容，不要因为它是文学解读而删除。";
                    }
                    request = retryReviewRequest(request, invalid.getMessage(), instructions);
                }
            }
        }
        throw new IllegalStateException("章节回复校验未完成");
    }

    /** 仅限制已绑定补查、无需比对新增出处的普通短答。保留首轮思考和原有的截断重试。 */
    static int sentenceBudget(int budget, ReplyDepth depth, LlmProviderRuntimeConfig model,
            StoryToolLoop.Result check, String draft) {
        if (depth != ReplyDepth.BALANCED || check.fingerprint() == null || !check.evidence().isEmpty()
                || !THINKING_PROVIDER.equals(model.provider()) || model.thinkingEnabled() != null
                || StringUtils.hasText(model.reasoningEffort())
                || draft.codePointCount(0, draft.length()) > SHORT_REPLY_CODE_POINTS) {
            return budget;
        }
        return Math.min(budget, SHORT_REVIEW_TOKENS);
    }

    private void recordAcceptedEdits(Map<String, Object> record, ChapterReplyGrounding.Review checked,
            boolean bySentence) {
        if (checked instanceof ParagraphEvidenceReview review) {
            record.put("acceptedParagraphs", review.acceptedParagraphs());
            if (bySentence) {
                record.put("acceptedSentences", review.acceptedSentences());
                record.put("opinionOnlySentences", review.opinionOnlySentences());
            }
        }
    }

    private Map<String, Object> reviewStageAudit(String phase, LlmRequest request, String draft,
            List<Map<String, Object>> attempts) {
        Map<String, Object> stage = new LinkedHashMap<>();
        stage.put("phase", phase);
        stage.put("request", request);
        stage.put("draft", draft);
        stage.put("attempts", attempts);
        return stage;
    }

    private LlmRequest retryReviewRequest(LlmRequest request, String error, String instructions) {
        List<LlmMessage> messages = new ArrayList<>(request.messages());
        messages.add(new LlmMessage(LlmRole.SYSTEM, "上次结果未通过程序校验：" + error + instructions));
        return new LlmRequest(messages, request.options());
    }

    private LlmRequest configureReviewThinking(LlmRequest request, LlmProviderRuntimeConfig config) {
        if (!THINKING_PROVIDER.equals(config.provider())) {
            return request;
        }
        return withReviewThinking(request, !Boolean.FALSE.equals(config.thinkingEnabled()));
    }

    /** 仅自动启用思考的检查可在截断后再试一次，沿用原预算。 */
    private LlmRequest retryTruncatedReview(LlmRequest request, ChapterReplyGrounding.Review review,
            LlmProviderRuntimeConfig config, ConversationReplyTruncatedException truncated) {
        if (review == null || config.thinkingEnabled() != null
                || !Boolean.TRUE.equals(request.options().thinkingEnabled())) {
            throw truncated;
        }
        if (review instanceof DiscussionRecallReview) {
            // 同时选择正文和发言时，关闭思考容易漏选或把原文当成编号。
            return retryReviewRequest(request, truncated.getMessage(), review.retryInstructions());
        }
        return withReviewThinking(request, false);
    }

    private LlmRequest withReviewThinking(LlmRequest request, boolean enabled) {
        LlmOptions options = request.options();
        return new LlmRequest(request.messages(), new LlmOptions(options.maxOutputTokens(),
                options.temperature(), options.stopSequences(), options.responseFormat(), enabled));
    }

    private void validateReviewBudget(LlmRequest request, int budget, Integer contextLimit) {
        ConservativeTokenEstimator estimator = new ConservativeTokenEstimator();
        int tokens = request.messages().stream().mapToInt(message -> estimator.estimate(message.content()) + 8).sum();
        if (tokens + budget > (contextLimit == null ? DEFAULT_CONTEXT_WINDOW_TOKENS : contextLimit)) {
            throw new StructuredOutputException("上下文不足以完整校验回复，请缩小本轮讨论范围");
        }
    }

    private String retryInstructions(boolean evidenceReview, boolean combined) {
        if (evidenceReview) {
            return "。按候选段落编号逐字引用唯一的局部原句，依据须给出资料编号、段落编号和逐字原文。缺少反证时保留原句。";
        }
        return combined ? "。按候选段落编号提交完整替换；依据只引用已有资料和段落编号。"
                : "。重新校验同一候选。修改原句必须逐字复制；依据只引用已有资料和段落编号。";
    }

    private void validateFactReviewScope(String raw) {
        try {
            JsonNode changes = objectMapper().readTree(raw);
            if (changes != null && changes.path(REVIEW_CHANGES).isArray()) {
                for (JsonNode change : changes.path(REVIEW_CHANGES)) {
                    if (!"事实归属".equals(change.path(REVIEW_CATEGORY).asText())) {
                        throw new StructuredOutputException("事实阶段仅接受事实归属修改，写作判断留给下一阶段");
                    }
                }
            }
        } catch (JsonProcessingException exception) {
            throw new StructuredOutputException("事实核对结果无法解析", exception);
        }
    }

    private String requestReview(AiTaskEntity task, ProviderCallState state, ConversationReplyTaskInputV1 taskInput,
            StoryContextSnapshot snapshot, LlmExecutionConfig executionConfig, LlmRequest request,
            int attempt, String phase, Map<String, Object> auditAttempt) {
        LlmProvider reviewer = providerFactory.createObserved(executionConfig,
                LlmCallContext.builder(TASK_TYPE, "review_reply")
                        .workId(task.getWorkId()).chapterId(task.getChapterId()).aiTaskId(task.getId())
                        .conversationId(taskInput.conversationId())
                        .logicalCallId("ai-task:" + task.getId() + ":review:" + phase + ":" + attempt)
                        .promptTemplateVersion(state.reviewingHistory ? DiscussionRecallReview.TEMPLATE_VERSION
                                : groundingVersion(taskInput))
                        .sourceFingerprint(fingerprint(snapshot, state.check)).build());
        StringBuilder raw = new StringBuilder();
        LlmStreamCall next = reviewer.stream(request, event -> {
            if (event instanceof LlmStreamEvent.TextDelta delta && delta.text() != null) {
                raw.append(delta.text());
            }
        });
        register(task, state, next);
        LlmStreamResult review = next.await();
        ensureRunning(task);
        auditAttempt.put("raw", raw.toString());
        if (review.metadata() != null) {
            auditAttempt.put("callId", review.metadata().modelCallId());
            auditAttempt.put("finishReason", review.metadata().finishReason());
        }
        // 推理耗尽输出额度时可能没有任何正文，适配器会同时报告响应无效和长度截断。
        boolean emptyReview = review.status() == LlmStreamStatus.FAILED
                && review.error() == LlmProviderError.INVALID_RESPONSE
                && (ChapterReplyGrounding.usesParagraphReview(taskInput)
                    || ChapterReplyGrounding.usesSentenceReview(taskInput));
        if (review.status() == LlmStreamStatus.COMPLETED || emptyReview) {
            ensureCompleteReviewText(review);
        }
        ensureCompleted(review);
        return raw.toString();
    }

    private void saveReview(AiTaskEntity task, Map<String, Object> audit) {
        try {
            String json = objectMapper().writeValueAsString(audit);
            if (taskMapper.update(null, new UpdateWrapper<AiTaskEntity>()
                    .eq("id", task.getId()).eq("deleted", 0).eq("version", version(task))
                    .eq("task_status", STATUS_RUNNING).set("reply_review_json", json)) != 1) {
                throw new ConversationReplyTaskCanceledException();
            }
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("无法记录章节回复校验", exception);
        }
    }

    private void ensureCompleteReviewText(LlmStreamResult result) {
        if (result.metadata() == null) {
            return;
        }
        String reason = result.metadata().finishReason();
        if (FINISH_REASON_LENGTH.equalsIgnoreCase(reason) || FINISH_REASON_MAX_TOKENS.equalsIgnoreCase(reason)) {
            throw new ConversationReplyTruncatedException("章节讨论校验文本不完整，请重试");
        }
    }

    private void publishVisibleDelta(AiTaskEntity task, Long conversationId, ProviderCallState state) {
        String visibleContent = ConversationReplyContentSanitizer.visibleStreamingContent(state.response.toString());
        if (visibleContent.length() <= state.publishedContentLength) {
            return;
        }
        String delta = visibleContent.substring(state.publishedContentLength);
        state.publishedContentLength = visibleContent.length();
        eventPublisher.publishEvent(ChapterReplyEvent.delta(
                task.getChapterId(), task.getId(), conversationId, delta));
    }

    private void ensureCompleted(LlmStreamResult streamResult) {
        if (streamResult.status() == LlmStreamStatus.CANCELED) {
            throw new ConversationReplyTaskCanceledException();
        }
        if (streamResult.status() == LlmStreamStatus.FAILED) {
            throw new LlmProviderException(streamResult.error());
        }
    }

    private void ensureNotTruncated(
            ConversationReplyTaskInputV1 input,
            LlmStreamResult streamResult) {
        if (input.replyMode() != ReplyMode.CONVERGE || streamResult.metadata() == null) {
            return;
        }
        String finishReason = streamResult.metadata().finishReason();
        if (FINISH_REASON_LENGTH.equalsIgnoreCase(finishReason)
                || FINISH_REASON_MAX_TOKENS.equalsIgnoreCase(finishReason)) {
            throw new ConversationReplyTruncatedException("会话总结达到输出上限，未保存不完整结果");
        }
    }

    /**
     * 将队列拒绝稳定写为失败并发布失败事件。
     *
     * @param taskId 任务 ID
     */
    public void reject(Long taskId) {
        AiTaskEntity task = taskId == null ? null : taskMapper.selectById(taskId);
        if (task == null || !STATUS_QUEUED.equals(task.getTaskStatus())) {
            return;
        }
        int version = version(task);
        String diagnosticRef = StringUtils.hasText(task.getDiagnosticRef())
                ? task.getDiagnosticRef()
                : currentOrNewDiagnosticRef();
        if (taskMapper.update(null, new UpdateWrapper<AiTaskEntity>()
                .eq("id", task.getId())
                .eq("deleted", 0)
                .eq("version", version)
                .eq("task_status", STATUS_QUEUED)
                .set("task_status", STATUS_FAILED)
                .set("error_code", "TASK_QUEUE_FULL")
                .set("error_message", "AI 回复任务繁忙，请稍后重试")
                .set("diagnostic_ref", diagnosticRef)
                .set("version", version + 1)
                .set("gmt_modified", LocalDateTime.now())) == 1) {
            eventPublisher.publishEvent(ChapterReplyEvent.failed(
                    task.getChapterId(), task.getId(), "TASK_QUEUE_FULL", "AI 回复任务繁忙，请稍后重试",
                    diagnosticRef));
        }
    }

    private boolean claim(AiTaskEntity task) {
        int version = version(task);
        LocalDateTime modifiedAt = LocalDateTime.now();
        int updated = taskMapper.update(null, new UpdateWrapper<AiTaskEntity>()
                .eq("id", task.getId())
                .eq("deleted", 0)
                .eq("version", version)
                .eq("task_status", STATUS_QUEUED)
                .set("task_status", STATUS_RUNNING)
                .set("version", version + 1)
                .set("gmt_modified", modifiedAt));
        if (updated == 1) {
            task.setTaskStatus(STATUS_RUNNING);
            task.setVersion(version + 1);
            task.setGmtModified(modifiedAt);
            return true;
        }
        return false;
    }

    private ChapterConversationMessageEntity requireInputMessage(AiTaskEntity task) {
        Long snapshotMessageId = taskInputMessageId(task);
        if (snapshotMessageId != null) {
            ChapterConversationMessageEntity snapshotMessage = messageMapper.selectById(snapshotMessageId);
            if (snapshotMessage == null
                    || Integer.valueOf(1).equals(snapshotMessage.getDeleted())
                    || !"user".equals(snapshotMessage.getMessageRole())) {
                throw new IllegalStateException("conversation_reply 任务快照引用的用户消息不存在");
            }
            return snapshotMessage;
        }
        List<ChapterConversationMessageEntity> messages = messageMapper.selectList(
                new LambdaQueryWrapper<ChapterConversationMessageEntity>()
                        .eq(ChapterConversationMessageEntity::getAiTaskId, task.getId())
                        .eq(ChapterConversationMessageEntity::getMessageRole, "user")
                        .eq(ChapterConversationMessageEntity::getDeleted, 0)
                        .orderByDesc(ChapterConversationMessageEntity::getId));
        if (messages.isEmpty()) {
            throw new IllegalStateException("conversation_reply 任务缺少用户输入消息");
        }
        return messages.get(0);
    }

    private Long taskInputMessageId(AiTaskEntity task) {
        if (!StringUtils.hasText(task.getTaskInputJson())) {
            return null;
        }
        try {
            return objectMapper().readValue(task.getTaskInputJson(), ConversationReplyTaskInputV1.class).messageId();
        } catch (JsonProcessingException exception) {
            return null;
        }
    }

    private void ensureRunning(AiTaskEntity task) {
        if (!isRunning(task)) {
            throw new ConversationReplyTaskCanceledException();
        }
    }

    private boolean isRunning(AiTaskEntity task) {
        AiTaskEntity latest = taskMapper.selectById(task.getId());
        return latest != null && STATUS_RUNNING.equals(latest.getTaskStatus());
    }

    private StoryContextSnapshot buildContext(
            AiTaskEntity task,
            ChapterConversationMessageEntity input,
            LlmProvider provider,
            ConversationReplyTaskInputV1 taskInput) {
        if (contextBindingService == null) {
            return null;
        }
        int contextWindow = provider.capabilities().maxContextTokens() == null
                ? DEFAULT_CONTEXT_WINDOW_TOKENS : provider.capabilities().maxContextTokens();
        if (ChapterReplyGrounding.required(taskInput)) {
            // 给候选文本、校验指令及校验输出留出独立空间，不在校验时丢弃作者依据。
            contextWindow -= ChapterReplyGrounding.OUTPUT_TOKENS + 2048;
        }
        if (contextWindow < MIN_CONTEXT_WINDOW_TOKENS) {
            throw new IllegalStateException("模型上下文窗口至少需要 2 tokens");
        }
        int outputReserve = outputBudget(taskInput, input);
        if (provider.capabilities().maxOutputTokens() != null) {
            outputReserve = Math.min(outputReserve, provider.capabilities().maxOutputTokens());
        }
        int inputReserve = Math.min(MIN_INPUT_RESERVE_TOKENS, contextWindow - 1);
        outputReserve = Math.min(outputReserve, contextWindow - inputReserve);
        StoryContextProfile profile = StringUtils.hasText(taskInput.proseObjectId())
                ? StoryContextProfile.PROSE_DISCUSSION : StoryContextProfile.CHAPTER_DISCUSSION;
        return contextBindingService.buildAndAttach(new StoryContextBuildCommand(
                profile,
                task.getWorkId(),
                task.getChapterId(),
                input.getConversationId(),
                input.getId(),
                taskRule(taskInput, input.getContent()),
                input.getContent(),
                taskInput.proseTargetText(),
                contextWindow,
                outputReserve,
                resolveFocus(task, input), null, resolveMessageReference(input)), task);
    }

    private MessageReference resolveMessageReference(ChapterConversationMessageEntity input) {
        if (input.getReferencedMessageId() == null) {
            return null;
        }
        ChapterConversationMessageEntity referenced = messageMapper.selectById(input.getReferencedMessageId());
        if (!isAvailableMessageReference(input, referenced)) {
            throw new BusinessException(com.dugnan.moqi.common.api.ErrorCode.MESSAGE_REFERENCE_INVALID,
                    "引用消息不可用");
        }
        String content = "stopped".equals(referenced.getGenerationStatus())
                ? "[不完整：作者已停止本次生成，不得据此确认共识或写入权威内容]\n" + referenced.getContent()
                : referenced.getContent();
        return new MessageReference(referenced.getId(), referenced.getMessageRole(), content);
    }

    private boolean isAvailableMessageReference(
            ChapterConversationMessageEntity input,
            ChapterConversationMessageEntity referenced) {
        if (referenced == null || Integer.valueOf(1).equals(referenced.getDeleted())) {
            return false;
        }
        if (!input.getConversationId().equals(referenced.getConversationId())
                || !input.getChapterId().equals(referenced.getChapterId())) {
            return false;
        }
        return "user".equals(referenced.getMessageRole()) || "assistant".equals(referenced.getMessageRole());
    }

    /**
     * 根据消息持久化引用解析讨论对焦，客户端正文不参与组装。
     *
     * @param task 当前任务
     * @param input 当前用户消息
     * @return 故事上下文对焦资料
     */
    private StoryContextFocus resolveFocus(
            AiTaskEntity task,
            ChapterConversationMessageEntity input) {
        if (input.getFocusBriefId() == null && !StringUtils.hasText(input.getFocusDecisionKey())) {
            return null;
        }
        if (focusResolver == null) {
            throw new BusinessException(
                    com.dugnan.moqi.common.api.ErrorCode.DISCUSSION_FOCUS_INVALID,
                    "讨论对焦解析器不可用");
        }
        ResolvedDiscussionFocus resolved = focusResolver.resolve(
                task.getChapterId(),
                input.getConversationId(),
                input.getFocusBriefId(),
                input.getFocusDecisionKey());
        boolean isRejected = "rejected".equals(resolved.decisionStatus());
        String decisionContent = isRejected
                ? "已否定决定：" + resolved.decisionTitle() + "（" + resolved.decisionKey() + "），不得继承其内容。"
                : "待决：" + resolved.decisionTitle()
                        + "\n问题：" + resolved.decisionPrompt()
                        + "\n当前候选：" + resolved.candidateSummary();
        List<StoryContextFocusSource> sources = resolved.sources().stream()
                .map(source -> new StoryContextFocusSource(
                        source.messageId(),
                        source.messageRole(),
                        source.content()))
                .toList();
        return new StoryContextFocus(
                resolved.briefId(),
                resolved.briefVersion(),
                resolved.decisionKey(),
                resolved.decisionStatus(),
                decisionContent,
                resolved.consensusContent(),
                sources);
    }

    static LlmRequest request(StoryContextSnapshot snapshot, ConversationReplyTaskInputV1 taskInput,
            StoryToolLoop.Result extra) {
        List<LlmMessage> messages;
        String recallRule = null;
        if (ChapterDiscussionPromptV12.applies(taskInput)) {
            recallRule = extra.fingerprint() == null ? null
                    : ChapterDiscussionPromptV12.recallRule(taskInput, snapshot.items());
            messages = ChapterDiscussionPromptV12.generationMessages(snapshot.items(), recallRule != null);
        } else if (ChapterDiscussionPromptV9.applies(taskInput)) {
            messages = ChapterDiscussionPromptV9.generationMessages(snapshot.items());
        } else {
            messages = snapshot.toMessages();
        }
        LlmOptions options = new LlmOptions(snapshot.outputReserveTokens(), null, List.of(),
                responseFormat(taskInput.replyMode()));
        return supplement(new LlmRequest(messages, options), extra, recallRule);
    }

    private LlmRequest request(ChapterConversationMessageEntity input) {
        return request(input, legacyTaskInput(input));
    }

    private LlmRequest request(
            ChapterConversationMessageEntity input,
            ConversationReplyTaskInputV1 taskInput) {
        String authorMessage = ChapterDiscussionPromptV9.applies(taskInput)
                ? ChapterDiscussionPromptV9.modelAuthorInput(input.getContent()) : input.getContent();
        return new LlmRequest(
                List.of(
                        new LlmMessage(
                                LlmRole.SYSTEM,
                                taskRule(taskInput, input.getContent())),
                        new LlmMessage(LlmRole.USER, authorMessage)),
                new LlmOptions(
                        outputBudget(taskInput, input),
                        null,
                        List.of(),
                        responseFormat(taskInput.replyMode())));
    }

    private static LlmResponseFormat responseFormat(ReplyMode mode) {
        return isStructuredInteraction(mode) ? LlmResponseFormat.JSON_OBJECT : LlmResponseFormat.TEXT;
    }

    private static boolean isStructuredInteraction(ReplyMode mode) {
        return mode == ReplyMode.COMPARE || mode == ReplyMode.CLARIFY;
    }

    private AssistantResult normalizeFactCorrection(
            ConversationReplyTaskInputV1 input,
            AssistantResult result) {
        if (!isCurrentFactCorrection(input)
                || !StringUtils.hasText(input.replyScope().targetReference())) {
            return result;
        }
        return new AssistantResult(
                input.replyScope().targetReference().trim(),
                null,
                null,
                result.degradationReason());
    }

    private boolean isCurrentFactCorrection(ConversationReplyTaskInputV1 input) {
        return DefaultReplyPolicyResolver.usesModernReplyContract(input.policyVersion())
                && FACT_CORRECTION.equals(input.replyScope().allowedChanges());
    }

    private AssistantResult parseStructuredResult(
            AiTaskEntity task,
            ConversationReplyTaskInputV1 input,
            String response) {
        if (!DefaultReplyPolicyResolver.usesModernReplyContract(input.policyVersion())) {
            return DiscussionInteractionCodec.parseAssistantEnvelope(response, objectMapper());
        }
        String questionId = "task-" + task.getId();
        if (input.replyMode() == ReplyMode.COMPARE) {
            return DiscussionInteractionCodec.parseComparisonDraft(
                    response, objectMapper(), questionId);
        }
        return DiscussionInteractionCodec.parseClarificationDraft(response, objectMapper(), questionId);
    }

    private ObjectMapper objectMapper() {
        return objectMapper == null ? new ObjectMapper() : objectMapper;
    }

    private ConversationReplyTaskInputV1 readTaskInput(
            AiTaskEntity task,
            ChapterConversationMessageEntity input) {
        if (!StringUtils.hasText(task.getTaskInputJson())) {
            return legacyTaskInput(input);
        }
        try {
            ObjectMapper mapper = objectMapper == null ? new ObjectMapper() : objectMapper;
            ConversationReplyTaskInputV1 snapshot =
                    mapper.readValue(task.getTaskInputJson(), ConversationReplyTaskInputV1.class);
            if (snapshot.schemaVersion() < 1
                    || snapshot.schemaVersion() > ConversationReplyTaskInputV1.SCHEMA_VERSION
                    || !input.getId().equals(snapshot.messageId())
                    || !input.getConversationId().equals(snapshot.conversationId())
                    || snapshot.replyMode() == null
                    || snapshot.replyDepth() == null
                    || snapshot.replyScope() == null) {
                throw new IllegalStateException("conversation_reply 策略快照与输入消息不一致");
            }
            return snapshot;
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("conversation_reply 策略快照无法读取", exception);
        }
    }

    private ConversationReplyTaskInputV1 legacyTaskInput(ChapterConversationMessageEntity input) {
        ResolvedReplyPolicy policy = new DefaultReplyPolicyResolver()
                .resolve(input.getContent(), null, Map.of());
        policy = new ResolvedReplyPolicy(policy.mode(), policy.depth(), policy.scope(), policy.controlSource(),
                "chapter-reply-policy-v6", policy.convergenceApplied(), policy.previousMode(),
                policy.consecutiveQuestionSuppressed(), policy.crossChapterRequested(), policy.deferredDepth());
        return ConversationReplyTaskInputV1.from(input.getId(), input.getConversationId(), policy);
    }

    private String groundingVersion(ConversationReplyTaskInputV1 input) {
        if (ChapterReplyGrounding.usesSentenceReview(input)) {
            return ParagraphEvidenceReview.SENTENCE_TEMPLATE_VERSION;
        }
        if (ChapterReplyGrounding.usesParagraphReview(input)) {
            return ParagraphEvidenceReview.TEMPLATE_VERSION;
        }
        if (ChapterReplyGrounding.usesEvidenceReview(input)) {
            return "chapter-reply-grounding-v4";
        }
        return ChapterReplyGrounding.usesCombinedReview(input)
                ? "chapter-reply-grounding-v3" : "chapter-reply-grounding-v2";
    }

    private String taskRule(ConversationReplyTaskInputV1 input, String authorMessage) {
        return PROMPT_COMPILER.compile(input, authorMessage);
    }

    private int outputBudget(ReplyMode mode, ReplyDepth depth) {
        if (mode == ReplyMode.DRAFT) {
            return depth == ReplyDepth.BRIEF ? 1536 : depth == ReplyDepth.BALANCED ? 4096 : 8192;
        }
        if (mode == ReplyMode.PLAN) {
            return depth == ReplyDepth.BRIEF ? 1024 : depth == ReplyDepth.BALANCED ? 2048 : 4096;
        }
        return depth == ReplyDepth.BRIEF ? 768 : depth == ReplyDepth.BALANCED ? 1536 : 3072;
    }

    private int outputBudget(
            ConversationReplyTaskInputV1 taskInput,
            ChapterConversationMessageEntity input) {
        int baseBudget = outputBudget(taskInput.replyMode(), taskInput.replyDepth());
        if (taskInput.replyMode() != ReplyMode.CONVERGE
                || !DefaultReplyPolicyResolver.usesModernReplyContract(taskInput.policyVersion())) {
            return baseBudget;
        }
        Long messageCount = messageMapper.selectCount(
                new LambdaQueryWrapper<ChapterConversationMessageEntity>()
                        .eq(ChapterConversationMessageEntity::getConversationId, input.getConversationId())
                        .eq(ChapterConversationMessageEntity::getDeleted, 0));
        long adaptiveBudget = SUMMARY_BASE_OUTPUT_TOKENS
                + (messageCount == null ? 0L : messageCount * SUMMARY_TOKENS_PER_MESSAGE);
        return (int) Math.min(
                SUMMARY_MAX_OUTPUT_TOKENS,
                Math.max(baseBudget, adaptiveBudget));
    }

    private String scopeSummary(ConversationReplyTaskInputV1 input) {
        return "intent=" + input.replyScope().primaryIntent()
                + ";target=" + input.replyScope().targetType()
                + ";changes=" + input.replyScope().allowedChanges()
                + ";maxCandidates=" + input.replyScope().maxCandidates();
    }

    private void fail(AiTaskEntity task, String errorCode, String errorMessage) {
        if (task == null) {
            return;
        }
        int version = version(task);
        String diagnosticRef = task.getDiagnosticRef() == null
                ? currentOrNewDiagnosticRef()
                : task.getDiagnosticRef();
        String publicErrorMessage = PublicFailureFactory.safeMessage(errorCode, errorMessage);
        int updated = taskMapper.update(null, new UpdateWrapper<AiTaskEntity>()
                .eq("id", task.getId())
                .eq("deleted", 0)
                .eq("version", version)
                .eq("task_status", STATUS_RUNNING)
                .set("task_status", STATUS_FAILED)
                .set("error_code", errorCode)
                .set("error_message", publicErrorMessage)
                .set("diagnostic_ref", diagnosticRef)
                .set("version", version + 1)
                .set("gmt_modified", LocalDateTime.now()));
        if (updated == 1) {
            eventPublisher.publishEvent(ChapterReplyEvent.failed(
                    task.getChapterId(), task.getId(), errorCode, publicErrorMessage, diagnosticRef));
        }
    }

    private boolean stopCanceledTask(AiTaskEntity task, ProviderCallState state) {
        AiTaskEntity latest = taskMapper.selectById(task.getId());
        if (latest == null || !STATUS_CANCELING.equals(latest.getTaskStatus())) {
            return false;
        }
        Long messageId = persistenceService.stop(
                latest,
                state.input,
                state.publishPartial
                        ? ConversationReplyContentSanitizer.visibleStreamingContent(state.response.toString())
                        : "");
        eventPublisher.publishEvent(ChapterReplyEvent.canceled(
                latest.getChapterId(), latest.getId(), messageId));
        return true;
    }

    private String currentOrNewDiagnosticRef() {
        String diagnosticRef = MDC.get("diagnosticRef");
        return diagnosticRef == null || diagnosticRef.isBlank()
                ? PublicFailureFactory.newDiagnosticRef()
                : diagnosticRef;
    }

    private int version(AiTaskEntity task) {
        return task.getVersion() == null ? 0 : task.getVersion();
    }

    private static final class ProviderCallState {
        private LlmStreamCall call;
        private boolean restored;
        private boolean reviewingHistory;
        private StoryToolLoop.Result discussion = StoryToolLoop.Result.empty();
        private StoryToolLoop.Result check = StoryToolLoop.Result.empty();
        private LlmRequest generationRequest;
        private ChapterConversationMessageEntity input;
        private final StringBuilder response = new StringBuilder();
        private boolean publishPartial;
        private int publishedContentLength;
    }

    private static final class ConversationReplyTruncatedException extends RuntimeException {

        private ConversationReplyTruncatedException(String message) {
            super(message);
        }
    }

}
