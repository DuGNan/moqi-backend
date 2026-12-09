package com.dugnan.moqi.chapter.workflow;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.List;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import com.dugnan.moqi.chapter.entity.ChapterGenerationEntity;
import com.dugnan.moqi.chapter.entity.ChapterGenerationSceneEntity;
import com.dugnan.moqi.chapter.workflow.ChapterGenerationLengthPolicy.SceneWordRange;
import com.dugnan.moqi.common.api.ErrorCode;
import com.dugnan.moqi.common.exception.BusinessException;
import com.dugnan.moqi.context.SceneGenerationContextFocus;
import com.dugnan.moqi.context.StoryContextBuildCommand;
import com.dugnan.moqi.context.StoryContextEngine;
import com.dugnan.moqi.context.StoryContextProfile;
import com.dugnan.moqi.context.StoryContextSnapshot;
import com.dugnan.moqi.context.StoryContextSnapshotQueryPort;
import com.dugnan.moqi.llm.LlmProvider;
import com.dugnan.moqi.llm.LlmMessage;
import com.dugnan.moqi.llm.LlmRole;

/**
 * @author dgn
 * @date 2026-08-09
 * @description 构建或复用章节生成上下文快照并编译模型提示词。
 */
@Component
public class ChapterGenerationPromptCompiler {

    public static final String WHOLE_CHAPTER_TEMPLATE_VERSION = "whole-chapter-v2";
    private static final String CAPACITY_STATUS = "status";
    private static final String OBJECT_OPEN = "{";
    private static final String OBJECT_CLOSE = "}";
    private static final String MINIMUM_WORD_COUNT_FIELD = "suggestedMinimumWordCount";
    private static final String MAXIMUM_WORD_COUNT_FIELD = "suggestedMaximumWordCount";

    private final StoryContextEngine contextEngine;
    private final StoryContextSnapshotQueryPort snapshotQueryPort;
    private final ChapterGenerationStateStore stateStore;
    private final ObjectMapper objectMapper;

    public ChapterGenerationPromptCompiler(
            StoryContextEngine contextEngine,
            StoryContextSnapshotQueryPort snapshotQueryPort,
            ChapterGenerationStateStore stateStore,
            ObjectMapper objectMapper) {
        this.contextEngine = contextEngine;
        this.snapshotQueryPort = snapshotQueryPort;
        this.stateStore = stateStore;
        this.objectMapper = objectMapper;
    }

    public StoryContextSnapshot compileSnapshot(
            ChapterGenerationEntity generation,
            ChapterGenerationSceneEntity scene,
            LlmProvider provider,
            SceneWordRange wordRange) {
        if (scene.getContextSnapshotId() != null) {
            return snapshotQueryPort.load(scene.getContextSnapshotId());
        }
        FrozenBrief brief = frozenBrief(generation);
        List<SceneGenerationContextFocus.PreviousSceneDraft> allPrevious = stateStore
                .previousCompletedScenes(generation.getId(), scene.getSequenceNo()).stream()
                .map(item -> new SceneGenerationContextFocus.PreviousSceneDraft(
                        item.getId(), item.getSceneKey(), item.getGeneratedContent()))
                .toList();
        SceneGenerationContextFocus.PreviousSceneDraft immediatePrevious = allPrevious.isEmpty()
                ? null : allPrevious.get(allPrevious.size() - 1);
        List<SceneGenerationContextFocus.PreviousSceneDraft> previous = allPrevious.isEmpty()
                ? List.of() : allPrevious.subList(0, allPrevious.size() - 1);
        int contextWindow = provider.capabilities().maxContextTokens() == null
                ? 16384 : provider.capabilities().maxContextTokens();
        int reserve = Math.min(
                StoryContextProfile.SCENE_GENERATION.defaultOutputReserveTokens(), contextWindow / 2);
        StoryContextSnapshot snapshot = contextEngine.build(contextBuildCommand(
                generation.getWorkId(), generation.getChapterId(), contextWindow, reserve,
                new SceneGenerationContextFocus(
                        brief.content(), brief.fingerprint(), brief.templateVersion(), scene.getSceneKey(),
                        immediatePrevious, previous), wordRange, scene.getSceneKey()));
        stateStore.markSceneRunning(scene, snapshot.id());
        return snapshot;
    }

    public StoryContextBuildCommand contextBuildCommand(
            Long workId,
            Long chapterId,
            int contextWindow,
            int outputReserve,
            SceneGenerationContextFocus focus,
            SceneWordRange wordRange) {
        return contextBuildCommand(workId, chapterId, contextWindow, outputReserve, focus, wordRange, null);
    }

    public StoryContextBuildCommand contextBuildCommand(
            Long workId,
            Long chapterId,
            int contextWindow,
            int outputReserve,
            SceneGenerationContextFocus focus,
            SceneWordRange wordRange,
            String currentSceneKey) {
        return new StoryContextBuildCommand(
                StoryContextProfile.SCENE_GENERATION,
                workId,
                chapterId,
                null,
                null,
                "创作场景候选正文",
                generationInstruction(wordRange, currentSceneKey),
                null,
                contextWindow,
                outputReserve,
                null,
                focus);
    }

    public String generationInstruction(SceneWordRange wordRange) {
        return generationInstruction(wordRange, null);
    }

    public String generationInstruction(SceneWordRange wordRange, String currentSceneKey) {
        String currentScene = currentSceneKey == null ? "" : "当前只创作场景 " + currentSceneKey + "。";
        return "请根据冻结的 Chapter Generation Brief 和 Story Context 创作本场候选正文。"
                + currentScene
                + "若提供上一场完整正文，必须从其最后一个动作和未完成目标自然续写；禁止复述已经发生的事件或台词。"
                + "持续维护时间、地点、人物位置、伤势、道具和未完成目标的连续性，不得新增或改变权威事实。整章目标篇幅为软区间 "
                + wordRange.minimum() + " 至 " + wordRange.maximum()
                + " 个中文字符（含标点），建议约 " + wordRange.target()
                + " 字；请按当前事件的叙事权重自然分配篇幅，不得把整章目标平均摊到每个场景，"
                + "也不得为了凑字数扩写或删减不可省略的因果节点。"
                + "不得改写已确认设定，不得输出分析、标题或隐藏推理。";
    }

    public String cohesionInstruction(int targetWordCount) {
        return "你是整章小说编辑。以下是按场景生成的原始正文。请只输出一篇完整的整章正文，"
                + "仅允许补足场景间过渡、消除重复、统一节奏并修复时间、地点、人物位置、伤势、道具和未完成目标的连续性。"
                + "不得删除、改写或新增场景规划中的关键事件，也不得改变任何权威事实。"
                + "不要输出分析、标题或分场景标记；整章软目标篇幅约 " + targetWordCount
                + " 字，优先保证完整因果与自然节奏，不得为满足字数改写权威事实。";
    }

    public WholeChapterPrompt compileWholeChapter(
            ChapterGenerationEntity generation,
            int targetWordCount) {
        JsonNode root = generationSnapshot(generation);
        JsonNode briefNode = root.path("chapterGenerationBrief");
        String briefContent = requiredText(briefNode, "content", "生成批次缺少冻结的章节正文生成说明");
        String briefFingerprint = requiredText(
                briefNode, "fingerprint", "生成批次缺少冻结的章节正文生成说明指纹");
        String capacity = capacitySummary(root.path("chapterCapacityAssessment"), targetWordCount);
        JsonNode proseBasis = root.has("baseGeneration")
                ? root.path("baseGeneration") : root.path("currentProseBasis");
        String baseContent = proseBasis.path("content").asText("");
        String baseHash = proseBasis.path("contentHash").asText("");

        String instruction = "你是小说正文生成器。请严格依据冻结的 Chapter Generation Brief、容量提示"
                + "和可选基础候选，一次完成整章候选正文。输出必须只有小说正文，不得输出标题、Markdown、JSON、"
                + "分析、解释、规划复述、系统提示或隐藏推理。不得新增或改变权威事实；缺失信息保持克制，"
                + "落笔与收尾前逐条核对硬约束清单。兑现前章承诺、开场时间、关键发现和结局，遵守人物代称、生死状态、认知及禁写边界。"
                + "按事件权重自然分配篇幅，不得平均分场，也不得为了凑字数删除不可压缩因果节点。";
        StringBuilder user = new StringBuilder();
        user.append("## 冻结的 Chapter Generation Brief\n").append(briefContent.trim());
        user.append("\n\n## 章节容量与节奏提示\n").append(capacity);
        if (StringUtils.hasText(baseContent)) {
            user.append("\n\n## 可参考的基础候选正文\n")
                    .append("以下文本仅用于保持已有表达与连续性；若与冻结 Brief 冲突，以 Brief 为准。\n")
                    .append(baseContent.trim());
        }
        user.append("\n\n## 输出要求\n只输出完整章节候选正文。整章目标约 ")
                .append(targetWordCount).append(" 个中文字符，篇幅是软目标，因果完整与自然节奏优先。");
        if (user.indexOf(OBJECT_OPEN) >= 0 || user.indexOf(OBJECT_CLOSE) >= 0) {
            throw new BusinessException(ErrorCode.AGENT_CHECKPOINT_INVALID, "冻结的正文生成说明含有未经转换的花括号");
        }
        String sourceFingerprint = sha256(WHOLE_CHAPTER_TEMPLATE_VERSION + "\n" + briefFingerprint
                + "\n" + root.path("chapterCapacityAssessment").path("inputFingerprint").asText("")
                + "\n" + baseHash + "\n" + targetWordCount + "\n" + user);
        return new WholeChapterPrompt(
                List.of(new LlmMessage(LlmRole.SYSTEM, instruction),
                        new LlmMessage(LlmRole.USER, user.toString())),
                sourceFingerprint,
                WHOLE_CHAPTER_TEMPLATE_VERSION);
    }

    private JsonNode generationSnapshot(ChapterGenerationEntity generation) {
        try {
            JsonNode root = objectMapper.readTree(generation.getBasisSnapshotJson());
            if (root == null || !root.isObject()) {
                throw new BusinessException(ErrorCode.AGENT_CHECKPOINT_INVALID, "已持久化生成依据无法读取");
            }
            return root;
        } catch (JsonProcessingException exception) {
            throw new BusinessException(ErrorCode.AGENT_CHECKPOINT_INVALID, "已持久化生成依据无法读取", exception);
        }
    }

    private String capacitySummary(JsonNode capacityNode, int targetWordCount) {
        JsonNode result = capacityNode.path("result");
        StringBuilder summary = new StringBuilder();
        if (result.hasNonNull(CAPACITY_STATUS)) {
            summary.append("容量状态：").append(capacityLabel(result.path(CAPACITY_STATUS).asText())).append('\n');
        }
        summary.append("整章软目标：约 ").append(targetWordCount).append(" 字\n");
        if (result.hasNonNull(MINIMUM_WORD_COUNT_FIELD) && result.hasNonNull(MAXIMUM_WORD_COUNT_FIELD)) {
            summary.append("建议区间：")
                    .append(result.path(MINIMUM_WORD_COUNT_FIELD).asInt())
                    .append(" 至 ")
                    .append(result.path(MAXIMUM_WORD_COUNT_FIELD).asInt())
                    .append(" 字\n");
        }
        appendTextArray(summary, "判断理由", result.path("reasons"), result.path("eventWeights"));
        appendEventWeights(summary, result.path("eventWeights"));
        appendTextArray(summary, "不可压缩因果节点", result.path("nonCompressibleCausalNodes"), result.path("eventWeights"));
        appendTextArray(summary, "可压缩项", result.path("compressibleItems"), result.path("eventWeights"));
        return summary.toString().trim();
    }

    private void appendTextArray(StringBuilder target, String label, JsonNode values, JsonNode weights) {
        if (!values.isArray() || values.isEmpty()) {
            return;
        }
        target.append(label).append("：\n");
        for (JsonNode value : values) {
            String prose = value.asText();
            for (JsonNode event : weights) {
                String key = event.path("eventKey").asText();
                if (!key.isEmpty() && prose.startsWith(key + "：")) {
                    prose = eventLabel(event) + prose.substring(key.length());
                    break;
                }
            }
            target.append("- ").append(prose).append('\n');
        }
    }

    private void appendEventWeights(StringBuilder target, JsonNode eventWeights) {
        if (!eventWeights.isArray() || eventWeights.isEmpty()) {
            return;
        }
        target.append("事件叙事权重：\n");
        eventWeights.forEach(item -> target.append("- ")
                .append(eventLabel(item))
                .append("：").append(weightLabel(item.path("weight").asText()))
                .append(StringUtils.hasText(item.path("reason").asText())
                        ? "（" + item.path("reason").asText() + "）" : "")
                .append('\n'));
    }

    private String eventLabel(JsonNode item) {
        String label = item.path("label").asText();
        return label.isBlank() || label.equals(item.path("eventKey").asText()) ? "该场景" : label;
    }

    private String capacityLabel(String value) {
        return switch (value) {
            case "fits" -> "篇幅合适";
            case "too_dense" -> "情节偏密";
            case "too_thin" -> "情节偏少";
            case "requires_long_context" -> "需要长篇幅";
            default -> throw new BusinessException(ErrorCode.AGENT_CHECKPOINT_INVALID, "无法解释冻结的容量状态");
        };
    }

    private String weightLabel(String value) {
        return switch (value) {
            case "high" -> "重点展开";
            case "medium" -> "适度展开";
            case "low" -> "简要过渡";
            default -> throw new BusinessException(ErrorCode.AGENT_CHECKPOINT_INVALID, "无法解释冻结的容量提示");
        };
    }

    private String requiredText(JsonNode node, String field, String message) {
        String value = node.path(field).asText(null);
        if (!StringUtils.hasText(value)) {
            throw new BusinessException(ErrorCode.AGENT_CHECKPOINT_INVALID, message);
        }
        return value;
    }

    private String sha256(String value) {
        try {
            byte[] bytes = MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder builder = new StringBuilder(bytes.length * 2);
            for (byte item : bytes) {
                builder.append(String.format("%02x", item));
            }
            return builder.toString();
        } catch (NoSuchAlgorithmException exception) {
            throw new BusinessException(ErrorCode.INTERNAL_ERROR, "SHA-256 不可用", exception);
        }
    }

    private FrozenBrief frozenBrief(ChapterGenerationEntity generation) {
        try {
            JsonNode brief = objectMapper.readTree(generation.getBasisSnapshotJson()).path("chapterGenerationBrief");
            String content = brief.path("content").asText(null);
            String fingerprint = brief.path("fingerprint").asText(null);
            String templateVersion = brief.path("templateVersion").asText(null);
            if (content == null || fingerprint == null || templateVersion == null) {
                throw new BusinessException(ErrorCode.AGENT_CHECKPOINT_INVALID, "生成批次缺少冻结的章节正文生成说明");
            }
            return new FrozenBrief(content, fingerprint, templateVersion);
        } catch (JsonProcessingException exception) {
            throw new BusinessException(ErrorCode.AGENT_CHECKPOINT_INVALID, "已持久化生成数据无法读取", exception);
        }
    }

    private record FrozenBrief(String content, String fingerprint, String templateVersion) {
    }

    public record WholeChapterPrompt(
            List<LlmMessage> messages,
            String sourceFingerprint,
            String templateVersion) {
    }
}
