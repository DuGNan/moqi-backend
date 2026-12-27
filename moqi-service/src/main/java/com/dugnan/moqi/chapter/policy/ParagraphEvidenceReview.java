package com.dugnan.moqi.chapter.policy;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import com.dugnan.moqi.chapter.interaction.DiscussionInteractionCodec.StructuredOutputException;
import com.dugnan.moqi.llm.LlmMessage;
import com.dugnan.moqi.llm.LlmRequest;
import com.dugnan.moqi.llm.LlmRole;

/**
 * @author dgn
 * @date 2026-12-12
 * @description 按冻结的段落或句子编号保留有效修订，限制重试范围并合并结果。
 */
public final class ParagraphEvidenceReview implements ChapterReplyGrounding.Review {
    public static final String POLICY_VERSION = "chapter-reply-policy-v11";
    public static final String TEMPLATE_VERSION = "chapter-reply-grounding-v5";
    public static final String SENTENCE_POLICY_VERSION = "chapter-reply-policy-v13";
    public static final String SENTENCE_TEMPLATE_VERSION = "chapter-reply-grounding-v8";
    private static final int MAX_RETRY_LOCATIONS = 4;
    private static final String CATEGORY = "类别";
    private static final String ACTION_SCOPE = "行动归属或范围";
    private static final String ACTION_ENDS = "。！？；.!?;";
    private static final Pattern ONLY_PUNCTUATION = Pattern.compile("[\\p{P}\\p{Z}\\p{Cf}\\s]+");
    private static final String CLAUSE = "[^，,。！？!?；;\\r\\n]*+";
    private static final String VIEW_INTRO = "(?:我(?:个人)?(?:觉得|认为)|在我看来|我的(?:看法|理解)是)";
    private static final String EXPLANATION = "(?:也?就是|(?:也?就)?(?:等于|意味着)|相当于)";
    /** 第一组是明确的个人看法。跨逗号的引文可以连同紧接的解释一起判断。 */
    private static final Pattern AUTHOR_VIEW = Pattern.compile(
            "(?:^|(?<=[，,。！？!?；;\\r\\n]))\\h*(" + VIEW_INTRO + "[，,]?" + CLAUSE + ")"
                    + "(?:[，,]\\h*" + EXPLANATION + CLAUSE + ")?[，,。！？!?；;]?");
    private static final String SENTENCE_TASK = """
            逐句区分事实和读感。对具体事实，先在编号资料中找出讲同一个人、同一件事的原话，再比对人物、地点、时间、数量和动作。
            对同一个问题，原文给出的答案和候选给出的答案不同，就是明确冲突。原文不必逐字否定错误答案。
            核对当时谁知情，不能改换动作或补设经历来肯定原问题。资料没有提到、只写了别的经历或时点，都不构成反证。
            若是对构思的即时读感，“我信”“我读到了”并不宣称已经写成正文。作者的看法不能当作推翻读者不同判断的反证。
            “关键不在迟到”没有否认迟到。“第一次让人觉得陌生”说的是感受。
            有冲突才改。引用原话，说明差异，只替换出错的词句，保留其他动作和读感。只返回 JSON。没有反证时返回 {"修改":[]}。
            """;
    private static final String SENTENCE_RULE = """
            核对与小说作者讨论时说到的事实。只有编号资料可作证。选段不全，未提及不等于相反。助手建议与未确认摘要只帮助理解指代。引用旧话不等于采纳，以作者最新纠正为准。
            允许修改三类问题。
            判断“明确冲突”时，对照问题核对直接回答和理由。分清否定、承诺与兑现、过去和现在。过去数量不能证明现在，逐问保留已知答案，未知的明确说未知。引号里“不擅长”改成“不常做”也改变了意思。
            判断“行动归属或范围”时，把“自己”换成主语，核对谁经历了旧事，谁想拿什么，实际把什么从哪里给了谁。先索取和后来主动给出可以并存。连“没想起她摔表的事”也断言她摔过表。给“没有一次”“从来”“头一回”查反例。
            处理“作者明确边界”时，检查有没有重问或违背已经定下来的事。必须引作者原话。只有这类允许删除，删问句须含标点，不另提问题。
            一次动作不能推出“他是个一遇到这种事就会这样做的人”。如果把别人的经历当作他的动机，要一起改正经历和因果，保留读者看出的照应。
            读者感受到的气氛、言外之意和比喻，都不能用动作复述替掉。即便作者觉得勇敢，读者也可以读出逞强。
            每个出错的候选句报一项。“错处”是句内唯一、连续的原话。能换词就只换词。改句首主语须覆盖到句末，照抄其余内容，保留后续主语和标点。
            {"修改":[{"句":1,"类别":"明确冲突","依据":[{"资料":1,"段落":1,"原文":"最短充分的连续原话"}],\
            "说明":"两种说法哪里矛盾","错处":"误写的词句","替换":"可直接换入的词句"}]}
            """;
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
    private final ReplyReviewTargets targets;
    private final Map<Integer, ChapterReplyGrounding.Edit> accepted = new LinkedHashMap<>();
    private final Set<Integer> pending = new LinkedHashSet<>();
    private final List<String> retryLocations = new ArrayList<>();
    private final Set<Integer> retainedForOpinionOnly = new LinkedHashSet<>();

    public ParagraphEvidenceReview(String draft, List<LlmMessage> sources, ObjectMapper mapper) {
        this(draft, sources, mapper, false);
    }

    public static ParagraphEvidenceReview bySentence(String draft, List<LlmMessage> sources, ObjectMapper mapper) {
        return new ParagraphEvidenceReview(draft, sources, mapper, true);
    }

    private ParagraphEvidenceReview(String draft, List<LlmMessage> sources, ObjectMapper mapper, boolean bySentence) {
        this.draft = draft;
        this.sources = List.copyOf(sources);
        this.mapper = mapper;
        this.targets = ReplyReviewTargets.from(draft, bySentence);
    }

    @Override
    public LlmRequest request(int outputTokens) {
        return ChapterReplyGrounding.buildRequest(sources, targets.numberedText(), outputTokens, false, true,
                targets.bySentence() ? SENTENCE_RULE : RULE,
                targets.bySentence() ? SENTENCE_TASK : ChapterReplyGrounding.REVIEW_TASK);
    }

    public List<Integer> acceptedParagraphs() {
        return accepted.keySet().stream().map(id -> targets.entries().get(id - 1).paragraph()).distinct().toList();
    }

    public List<Integer> acceptedSentences() {
        return targets.bySentence() ? List.copyOf(accepted.keySet()) : List.of();
    }

    public List<Integer> opinionOnlySentences() {
        return List.copyOf(retainedForOpinionOnly);
    }

    @Override
    public String retryInstructions() {
        String scope = pending.isEmpty() ? "重新核对原候选" : "只复核候选" + targets.field() + " " + pending.stream()
                .map(String::valueOf).collect(Collectors.joining("、"));
        if (targets.bySentence()) {
            String reminder = pending.size() > 1
                    ? "逐句核对这些编号。直接回答和理由分在两句时，两句都要查，若都与原文冲突就分别报错。" : "";
            String locations = retryLocations.isEmpty() ? ""
                    : String.join("", retryLocations) + "位置只供核对。请读原段重新判断是否有反证。";
            return "。" + scope + "。" + locations + reminder
                    + "按原句编号，逐字摘取错处和依据。只换错词，保留其他内容及标点。无误返回空修改数组。";
        }
        return "。" + scope + "。沿用原编号，勿重复已通过的修改。逐字引用候选局部原句与资料原文。"
                + "若无反证则保留原句，返回空修改数组。";
    }

    @Override
    public String apply(String raw) {
        JsonNode changes = ChapterReplyGrounding.parseChanges(raw, mapper);
        Set<Integer> allowed = Set.copyOf(pending);
        Set<Integer> locked = Set.copyOf(accepted.keySet());
        pending.clear();
        retryLocations.clear();
        Set<Integer> seen = new LinkedHashSet<>();
        boolean unlocated = false;
        StructuredOutputException firstError = null;
        for (JsonNode change : changes) {
            JsonNode number = change.path(targets.field());
            int id = number.asInt();
            if (!number.isIntegralNumber() || !number.canConvertToInt() || id < 1 || id > targets.entries().size()) {
                unlocated = true;
                firstError = new StructuredOutputException("候选" + targets.field() + "编号无效");
                continue;
            }
            boolean outsideRetryScope = !allowed.isEmpty() && !allowed.contains(id);
            if (locked.contains(id) || outsideRetryScope) {
                continue;
            }
            retainedForOpinionOnly.remove(id);
            try {
                if (!seen.add(id)) {
                    throw new StructuredOutputException("候选" + targets.field() + "重复修改");
                }
                JsonNode replacement = change.path(ChapterReplyGrounding.REPLACEMENT);
                if (replacement.isTextual() && replacement.asText().isBlank()
                        && !ChapterReplyGrounding.AUTHOR_BOUNDARY.equals(change.path(CATEGORY).asText())) {
                    throw new StructuredOutputException("事实修订需要非空替换，不得删去未知信息");
                }
                var edit = ChapterReplyGrounding.checkedEdit(draft, change, sources, targets, true);
                if (targets.bySentence() && edit.replacement().equals(change.path(targets.originalField()).asText())) {
                    // 模型有时会列出它决定保留的原话。保留原始响应，不把原样照抄记成已修订。
                    continue;
                }
                if (targets.bySentence() && citesOnlyAuthorViews(change)) {
                    retainedForOpinionOnly.add(id);
                    continue;
                }
                if (!targets.bySentence() && edit.replacement().isBlank()) {
                    // 冻结的段落协议逐条拒绝会删空整个候选的修订。
                    ChapterReplyGrounding.applyEdits(draft, new ArrayList<>(List.of(edit)), false);
                }
                validateSpan(targets.entries().get(id - 1).text(), change);
                accepted.put(id, edit);
            } catch (StructuredOutputException invalid) {
                accepted.remove(id);
                boolean newlyPending = pending.add(id);
                if (targets.bySentence() && newlyPending && pending.size() <= MAX_RETRY_LOCATIONS) {
                    locateCitations(id, change);
                }
                if (firstError == null) {
                    firstError = invalid;
                }
            }
        }
        if (firstError != null) {
            if (unlocated) {
                pending.clear();
                retryLocations.clear();
            }
            throw firstError;
        }
        try {
            return ChapterReplyGrounding.applyEdits(draft, new ArrayList<>(accepted.values()), targets.bySentence());
        } catch (StructuredOutputException invalid) {
            // 合并结果整体无效时不能锁定这些修订，否则下一次核对也无法恢复被删空的答复。
            if (targets.bySentence()) {
                accepted.clear();
            }
            throw invalid;
        }
    }

    /** 只提示已入模原话的唯一位置。禁止把模型输出拼入系统消息，重试仍须重新提交完整且有效的依据。 */
    private void locateCitations(int id, JsonNode change) {
        JsonNode citations = change.path(ChapterReplyGrounding.EVIDENCE);
        if (!citations.isArray()) {
            return;
        }
        boolean authorOnly = ChapterReplyGrounding.AUTHOR_BOUNDARY.equals(change.path(CATEGORY).asText());
        int count = Math.min(citations.size(), MAX_RETRY_LOCATIONS);
        for (int i = 0; i < count && retryLocations.size() < MAX_RETRY_LOCATIONS; i++) {
            JsonNode citation = citations.get(i);
            String quote = citation.path(ChapterReplyGrounding.QUOTE).textValue();
            if (quote == null || quote.isBlank()) {
                continue;
            }
            Location location = uniqueLocation(quote, authorOnly);
            if (location != null && !location.matches(citation)) {
                retryLocations.add("候选句 " + id + " 的第 " + (i + 1) + " 条引文只在资料 "
                        + location.source() + " 段落 " + location.paragraph() + " 找到。");
            }
        }
    }

    private Location uniqueLocation(String quote, boolean authorOnly) {
        Location found = null;
        for (int i = 0; i < sources.size(); i++) {
            LlmMessage source = sources.get(i);
            boolean eligibleWorkSource = !authorOnly && source.role() == LlmRole.SYSTEM;
            if (source.role() != LlmRole.USER && !eligibleWorkSource) {
                continue;
            }
            List<String> paragraphs = ChapterReplyGrounding.paragraphs(source.content());
            for (int j = 0; j < paragraphs.size(); j++) {
                if (paragraphs.get(j).contains(quote)) {
                    if (found != null) {
                        return null;
                    }
                    found = new Location(i + 1, j + 1);
                }
            }
        }
        return found;
    }

    private record Location(int source, int paragraph) {
        private boolean matches(JsonNode citation) {
            return source == citation.path(ChapterReplyGrounding.SOURCE).asInt()
                    && paragraph == citation.path(ChapterReplyGrounding.PARAGRAPH).asInt();
        }
    }

    /** 仅在 checkedEdit 已校验全部来源、段落及引文之后检查观点边界。 */
    private boolean citesOnlyAuthorViews(JsonNode change) {
        if (ChapterReplyGrounding.AUTHOR_BOUNDARY.equals(change.path(CATEGORY).asText())) {
            return false;
        }
        for (JsonNode citation : change.path(ChapterReplyGrounding.EVIDENCE)) {
            LlmMessage source = sources.get(citation.path(ChapterReplyGrounding.SOURCE).asInt() - 1);
            if (source.role() != LlmRole.USER) {
                return false;
            }
            var paragraphs = ChapterReplyGrounding.paragraphs(source.content());
            String paragraph = paragraphs.get(citation.path(ChapterReplyGrounding.PARAGRAPH).asInt() - 1);
            String quote = citation.path(ChapterReplyGrounding.QUOTE).asText();
            if (!isOpinionQuote(paragraph, quote)) {
                return false;
            }
        }
        return true;
    }

    private boolean isOpinionQuote(String paragraph, String quote) {
        int start = paragraph.indexOf(quote);
        if (start != paragraph.lastIndexOf(quote)) {
            return false;
        }
        var view = AUTHOR_VIEW.matcher(paragraph);
        while (view.find()) {
            // 仅引解释里的独立事实时，不因前面的观点而排除它。
            boolean startsInOpinion = view.start() <= start && start < view.end(1);
            if (startsInOpinion && start + quote.length() <= view.end()) {
                return true;
            }
        }
        return false;
    }

    private void validateSpan(String paragraph, JsonNode change) {
        String original = change.path(targets.originalField()).asText();
        String replacement = change.path(ChapterReplyGrounding.REPLACEMENT).asText();
        if (targets.bySentence()) {
            validateSentenceEdit(paragraph, original, replacement);
        }
        if (!ACTION_SCOPE.equals(change.path(CATEGORY).asText())) {
            return;
        }
        int start = paragraph.indexOf(original);
        String before = paragraph.substring(0, start).stripTrailing();
        String after = paragraph.substring(start + original.length()).stripLeading();
        boolean beginsClause = before.isEmpty() || ACTION_ENDS.indexOf(before.charAt(before.length() - 1)) >= 0;
        if (beginsClause && !after.isEmpty() && ACTION_ENDS.indexOf(after.charAt(0)) < 0
                && ACTION_ENDS.indexOf(original.charAt(original.length() - 1)) < 0) {
            throw new StructuredOutputException("修改行动归属从句首开始时须引用到句末或分号，保留后续动作原本的主语");
        }
    }

    private void validateSentenceEdit(String sentence, String original, String replacement) {
        if (replacement.isEmpty()) {
            String remaining = sentence.replace(original, "").strip();
            if (!remaining.isEmpty() && remaining.chars().allMatch(c -> ACTION_ENDS.indexOf(c) >= 0)) {
                throw new StructuredOutputException("删除完整候选句须包含句末标点");
            }
        } else if (ONLY_PUNCTUATION.matcher(replacement).matches()) {
            throw new StructuredOutputException("替换不能只留标点或空白，请保留原有判断。删除须引用作者明确边界并用空串");
        } else if (!ReplyReviewTargets.isSingleSentence(replacement)
                || ending(original) != ending(replacement)) {
            throw new StructuredOutputException("错处和替换的句末标点须一致，不可把整句换成残缺片段或另起一句");
        }
    }

    private int ending(String text) {
        String stripped = text.stripTrailing();
        return ACTION_ENDS.indexOf(stripped.charAt(stripped.length() - 1));
    }
}
