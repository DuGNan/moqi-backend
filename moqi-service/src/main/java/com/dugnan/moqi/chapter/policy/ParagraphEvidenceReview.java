package com.dugnan.moqi.chapter.policy;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import com.dugnan.moqi.chapter.interaction.DiscussionInteractionCodec.StructuredOutputException;
import com.dugnan.moqi.llm.LlmMessage;
import com.dugnan.moqi.llm.LlmRequest;

/**
 * @author dgn
 * @date 2026-12-12
 * @description 在一次章节讨论检查中按原始段落保留有效修订，限制重试范围并合并结果。
 */
public final class ParagraphEvidenceReview {
    public static final String POLICY_VERSION = "chapter-reply-policy-v11";
    public static final String TEMPLATE_VERSION = "chapter-reply-grounding-v5";
    private static final String CATEGORY = "类别";
    private static final String ACTION_SCOPE = "行动归属或范围";
    private static final String ACTION_ENDS = "。！？；.!?;";
    private static final String RULE = """
            核对小说讨论候选中的事实，保留说得通的文学解读。只有作者原话和选入的正文可以作证，助手历史和未确认候选只帮助理解指代。资料只覆盖选段，没有提及不等于有错。
            先读最早的作者资料，确定人物各自的身份和处境。逐段查候选暗含的前提，尤其“从……到……”中的起点。把“自己”换成本段主语，核对到底是谁经历了这件事，别让后面的正确动作掩盖开头的错配。
            读完资料整句话再判断，逐个动作核对时点、发起人、接收人和方向。分清提出要求和实际交付。
            同一人可以先向对方索取，后来又主动把东西给对方。前一步开口不能反证后一步出于自发。
            如果候选说的是给出，就必须核对实际给出的动作，不能只引用索取那半句来否定它。
            对照原话检查“第一次”“从不”等是否扩大了范围。过去的数量不能证明现在的余量，逐问保留已知答案和未知部分。
            对照作者最后的问题检查开头的直接回答，结论与依据矛盾时一起改正。不能把另一件事当作所问的事。
            修改句首的行动归属须引用到句末。前后动作分属两人时分别写清主语，保留正确的后半句归属。
            仅在有直接反证时修改。类别选“明确冲突”（同一事实相反）、“行动归属或范围”（主体、方向、时序或程度错误）或“作者明确边界”（重问或违背已收束的事项，须引用作者原话）。
            直接返回 JSON。没有反证返回 {"修改":[]}。每段最多修改一次，同段多处错误合为一项。\
            逐字复制本段唯一的局部原句，依据只摘最短充分的连续原话，禁止补字。事实纠正须给出非空替换，保留其余观察和未知信息。仅作者明确边界允许删除。
            {"修改":[{"段落":1,"原句":"候选原话","替换":"修正文字","类别":"明确冲突","依据":[{"资料":1,"段落":1,"原文":"连续原话"}],"说明":"具体冲突"}]}
            """;

    private final String draft;
    private final List<LlmMessage> sources;
    private final ObjectMapper mapper;
    private final List<String> paragraphs;
    private final Map<Integer, JsonNode> accepted = new LinkedHashMap<>();
    private final Set<Integer> pending = new LinkedHashSet<>();

    public ParagraphEvidenceReview(String draft, List<LlmMessage> sources, ObjectMapper mapper) {
        this.draft = draft;
        this.sources = List.copyOf(sources);
        this.mapper = mapper;
        this.paragraphs = ChapterReplyGrounding.paragraphs(draft);
    }

    public LlmRequest request(int outputTokens) {
        return ChapterReplyGrounding.buildRequest(sources, draft, outputTokens, false, true, RULE);
    }

    public List<Integer> acceptedParagraphs() {
        return List.copyOf(accepted.keySet());
    }

    public String retryInstructions() {
        String scope = pending.isEmpty() ? "重新核对原候选" : "只复核候选段落 " + pending.stream()
                .map(String::valueOf).collect(Collectors.joining("、"));
        return "。" + scope + "。沿用原编号，勿重复已通过的修改。逐字引用候选局部原句与资料原文。"
                + "若无反证则保留原句，返回空修改数组。";
    }

    public String apply(String raw) {
        JsonNode changes = ChapterReplyGrounding.parseChanges(raw, mapper);
        Set<Integer> allowed = Set.copyOf(pending);
        Set<Integer> locked = Set.copyOf(accepted.keySet());
        pending.clear();
        Set<Integer> seen = new LinkedHashSet<>();
        boolean unlocated = false;
        StructuredOutputException firstError = null;
        for (JsonNode change : changes) {
            JsonNode number = change.path("段落");
            int id = number.asInt();
            if (!number.isIntegralNumber() || !number.canConvertToInt() || id < 1 || id > paragraphs.size()) {
                unlocated = true;
                firstError = new StructuredOutputException("候选段落编号无效");
                continue;
            }
            boolean outsideRetryScope = !allowed.isEmpty() && !allowed.contains(id);
            if (locked.contains(id) || outsideRetryScope) {
                continue;
            }
            try {
                if (!seen.add(id)) {
                    throw new StructuredOutputException("候选段落重复修改");
                }
                JsonNode replacement = change.path("替换");
                if (replacement.isTextual() && replacement.asText().isBlank()
                        && !"作者明确边界".equals(change.path(CATEGORY).asText())) {
                    throw new StructuredOutputException("事实修订需要非空替换，不得删去未知信息");
                }
                ChapterReplyGrounding.applyChanges(draft, mapper.createArrayNode().add(change), sources, true, true);
                validateActionSpan(paragraphs.get(id - 1), change);
                accepted.put(id, change);
            } catch (StructuredOutputException invalid) {
                accepted.remove(id);
                pending.add(id);
                if (firstError == null) {
                    firstError = invalid;
                }
            }
        }
        if (firstError != null) {
            if (unlocated) {
                pending.clear();
            }
            throw firstError;
        }
        return ChapterReplyGrounding.applyChanges(draft, mapper.createArrayNode().addAll(accepted.values()),
                sources, true, true);
    }

    private void validateActionSpan(String paragraph, JsonNode change) {
        if (!ACTION_SCOPE.equals(change.path(CATEGORY).asText())) {
            return;
        }
        String original = change.path("原句").asText();
        int start = paragraph.indexOf(original);
        String before = paragraph.substring(0, start).stripTrailing();
        String after = paragraph.substring(start + original.length()).stripLeading();
        boolean beginsClause = before.isEmpty() || ACTION_ENDS.indexOf(before.charAt(before.length() - 1)) >= 0;
        if (beginsClause && !after.isEmpty() && ACTION_ENDS.indexOf(after.charAt(0)) < 0
                && ACTION_ENDS.indexOf(original.charAt(original.length() - 1)) < 0) {
            throw new StructuredOutputException("修改行动归属从句首开始时须引用到句末或分号，保留后续动作原本的主语");
        }
    }
}
