package com.dugnan.moqi.chapter.policy;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.StringJoiner;
import java.util.TreeSet;
import java.util.regex.Pattern;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import com.dugnan.moqi.chapter.interaction.DiscussionInteractionCodec.StructuredOutputException;
import com.dugnan.moqi.context.ConservativeTokenEstimator;
import com.dugnan.moqi.context.StoryContextAuthorityStatus;
import com.dugnan.moqi.context.StoryContextItem;
import com.dugnan.moqi.context.StoryContextSnapshot;
import com.dugnan.moqi.context.StoryContextSourceType;
import com.dugnan.moqi.context.StoryToolJournal.Evidence;
import com.dugnan.moqi.llm.LlmMessage;
import com.dugnan.moqi.llm.LlmOptions;
import com.dugnan.moqi.llm.LlmRequest;
import com.dugnan.moqi.llm.LlmResponseFormat;
import com.dugnan.moqi.llm.LlmRole;

/**
 * @author dgn
 * @date 2026-12-13
 * @description 从冻结的聊天和作品原文中分别定位回顾依据，按真实发言顺序引用原话。
 */
public final class DiscussionRecallReview implements ChapterReplyGrounding.Review {
    public static final String TEMPLATE_VERSION = "chapter-reply-grounding-v8-recall-v8";
    private static final String SPEECH = "发言";
    private static final String STORY = "正文";
    private static final String NOTES = "资料";
    private static final String ACTION_ONLY = "只写经过";
    private static final int MIXED_FIELD_COUNT = 3;
    private static final String AUTHOR_SUFFIX = ":user";
    private static final Pattern ACKNOWLEDGEMENT = Pattern.compile("(?:收到(?:了)?|好的?|明白了?)[。！!\\s]*");
    private static final String CURRENT_TEXT = "【当前章节正文】";
    private static final String PUBLISHED_TEXT = "【已发布正文节选，按所标章节理解当时的状态】";
    private static final Pattern EDITION = Pattern.compile("^第\\d+章第\\d+版：");
    private static final Pattern SENTENCE_END = Pattern.compile("[。！？!?]+[”’」』）)\"]*|\\.(?=\\s|$)");
    private static final String TASK = """
            帮小说作者核对聊天记录。每段带有编号。只有作者和助手的发言可证明聊过什么，只有作者能决定取舍。助手的发言不能证明书里发生过什么。最后一句是作者现在的问题。请依据此前带编号的记录作答。
            请直接查聊天记录，找出能回答作者当前问题的发言。只返回 JSON 对象，程序会按你选的整数编号引用原话。
            """;
    private static final String CHAT_SELECTION = """
            先结合正文认清作者问的是谁的哪一次行动。问理由时，只选聊天中明确谈到这个人这一次用意的原话。别人的反应、同一个人另一次行动的理由都不选。只介绍人物、地点、时间或环境也不选。
            有人去某处办一件事，作者问办事的理由，也要选出当时提到的这趟来意。即使发言只说为什么去那里，省略了要办的事，猜想和决定都算。
            “发言”先选每种想法最早提出的那句。作者后来对这件事有明确表态，也要选出原话，包括采纳、改选、否决或保留待定。问谁先提也要保留这些取舍，除非作者明确只要最初那一句。""";
    private static final String STORY_SELECTION = """
            先结合正文还原作者问的整件事。一个人去某处办一件事，聊天中解释他此行的用意，就能回答这件事的理由。只谈环境或解释另一个动作不算。
            发言可以省略动作，只说猜想或决定。即使草稿完全没提，也要选出相关原话。不要用草稿里的理由替换聊天中的说法。
            “发言”选每种想法最早提出的那句，再选作者后来的采纳、改选或否决。""";
    private static final String EXCLUSIONS = "转述不算首提，纯提问、附和、回执不选。没有相关发言就填空数组。";
    private static final String WITH_STORY = """
            作者在聊天里定下的用意属于“发言”。是否写出来要另看正文。
            “正文”选书中写到这件事的原文。没写明动机也要选经过和回应。
            “只写经过”表示正文写出了行动但没交代作者问的原因，符合就填 true，其余填 false。
            """;
    private static final String WITH_NOTES = """
            “资料”只选作者要核对的已确认设定、章节摘要、关键事件或伏笔。资料不能充当正文或聊天发言。
            正文与资料各自选取，没有对应依据就填空数组。数组只填整数编号。
            作者没有要求核对正文时，“正文”填空数组，“只写经过”填 false。
            格式为 {"正文":[],"资料":[],"只写经过":false,"发言":[]}。""";

    private final List<LlmMessage> messages = new ArrayList<>();
    private final List<Excerpt> excerpts = new ArrayList<>();
    private final ObjectMapper mapper;
    private final boolean historyOnly;
    private final boolean firstQuoteOnly;
    private final boolean includeNotes;
    private final boolean includeProse;
    private final boolean asksAboutMotive;
    private final int replyBudget;

    public DiscussionRecallReview(StoryContextSnapshot snapshot, List<Evidence> additional, String author,
            ObjectMapper mapper) {
        this.mapper = mapper;
        historyOnly = ChapterDiscussionPromptV12.onlyRecallsDiscussion(author);
        firstQuoteOnly = historyOnly && DiscussionRecallIntent.onlyRequestsFirstQuote(author);
        includeNotes = !historyOnly && DiscussionRecallIntent.asksForKnowledge(author);
        includeProse = !historyOnly && (!includeNotes || DiscussionRecallIntent.asksForProse(author));
        asksAboutMotive = !historyOnly && DiscussionRecallIntent.asksAboutMotive(author);
        replyBudget = snapshot.outputReserveTokens();
        String rules = TASK + (historyOnly ? CHAT_SELECTION : STORY_SELECTION) + EXCLUSIONS;
        String format = historyOnly ? "格式为 {\"发言\":[]}。" : "\n" + WITH_STORY
                + (includeNotes ? WITH_NOTES : "格式为 {\"正文\":[],\"只写经过\":false,\"发言\":[]}。");
        messages.add(new LlmMessage(LlmRole.SYSTEM, rules + format));
        addStory(snapshot.items(), additional);
        addConversation(snapshot.items());
        // 直接依据原问选择发言。草稿可能把提议归给另一人，或根本没有提到相关原话。
        messages.add(new LlmMessage(LlmRole.USER, author));
    }

    private void addStory(List<StoryContextItem> items, List<Evidence> additional) {
        for (StoryContextItem item : items) {
            boolean usable = item.authorityStatus() == StoryContextAuthorityStatus.EVIDENCE
                    || item.authorityStatus() == StoryContextAuthorityStatus.CONFIRMED;
            if (!usable || !LlmRole.SYSTEM.name().equals(item.messageRole())) {
                continue;
            }
            if (item.sourceType() == StoryContextSourceType.CHAPTER_CONTENT) {
                String text = withoutLabel(item.content(), CURRENT_TEXT);
                if (historyOnly) {
                    messages.add(new LlmMessage(LlmRole.SYSTEM, "【只用来理解话题的正文，不是发言】" + text));
                } else {
                    addNumbered(LlmRole.SYSTEM, CURRENT_TEXT, text);
                }
            } else if (!historyOnly && item.sourceType() == StoryContextSourceType.PUBLISHED_PASSAGE) {
                addNumbered(LlmRole.SYSTEM, PUBLISHED_TEXT, withoutLabel(item.content(), PUBLISHED_TEXT));
            } else if (includeNotes && item.authorityStatus() == StoryContextAuthorityStatus.CONFIRMED) {
                addConfirmedNote(item);
            }
        }
        if (historyOnly) {
            return;
        }
        for (Evidence item : additional) {
            if (item.sourceId().startsWith("正文-")) {
                addNumbered(LlmRole.SYSTEM, PUBLISHED_TEXT, item.text());
            } else if (includeNotes && isNoteSource(item.sourceId())) {
                addNumbered(LlmRole.SYSTEM, NOTES, item.text());
            }
        }
    }

    private static boolean isNoteSource(String sourceId) {
        return sourceId.startsWith("已确认设定-") || sourceId.startsWith("章节摘要-") || sourceId.startsWith("伏笔原句-");
    }

    private void addConfirmedNote(StoryContextItem item) {
        String label = switch (item.sourceType()) {
            case SETTING_ENTRY -> "已确认设定";
            case CHAPTER_SUMMARY -> "章节摘要";
            case CHAPTER_KEY_EVENT -> "关键事件";
            case FORESHADOWING -> "伏笔资料";
            default -> null;
        };
        if (label != null) {
            String text = withoutLabel(withoutLabel(item.content(), "【当前有效的作品资料】"), "【相关章节资料】");
            addNumbered(LlmRole.SYSTEM, label, text);
        }
    }

    private static String withoutLabel(String content, String label) {
        return content.startsWith(label) ? content.substring(label.length()) : content;
    }

    private void addConversation(List<StoryContextItem> items) {
        // 不能从生成消息反推发言人，候选资料也可能以 assistant 角色出现。
        List<StoryContextItem> turns = items.stream()
                .filter(item -> item.sourceType() == StoryContextSourceType.CONVERSATION_TURN).toList();
        for (int i = 0; i + 1 < turns.size(); i++) {
            StoryContextItem user = turns.get(i);
            StoryContextItem reply = turns.get(i + 1);
            if (!LlmRole.USER.name().equals(user.messageRole())
                    || !LlmRole.ASSISTANT.name().equals(reply.messageRole())
                    || !sameTurn(user.sourceId(), reply.sourceId())
                    || reply.content().startsWith("[不完整：作者已停止本次生成")) {
                continue;
            }
            addNumbered(LlmRole.USER, "", user.content());
            addNumbered(LlmRole.ASSISTANT, "", reply.content());
            i++;
        }
    }

    private static boolean sameTurn(String userId, String replyId) {
        if (userId == null || !userId.endsWith(AUTHOR_SUFFIX) || userId.length() == AUTHOR_SUFFIX.length()) {
            return false;
        }
        String pair = userId.substring(0, userId.length() - AUTHOR_SUFFIX.length());
        return (pair + ":assistant").equals(replyId);
    }

    private void addNumbered(LlmRole role, String label, String content) {
        String speaker = switch (role) {
            case USER -> "作者";
            case ASSISTANT -> "助手";
            case SYSTEM -> STORY;
            default -> throw new IllegalArgumentException("不支持的回顾资料角色");
        };
        StringJoiner text = new StringJoiner("\n");
        if (role == LlmRole.SYSTEM && !CURRENT_TEXT.equals(label) && !PUBLISHED_TEXT.equals(label)) {
            speaker = NOTES.equals(label) ? NOTES : NOTES + "（" + label + "）";
        } else if (!label.isEmpty()) {
            text.add(label);
        }
        var lines = content.lines();
        if (firstQuoteOnly && role != LlmRole.SYSTEM) {
            // 仅首句请求按句编号，保留句末标点和闭引号。普通回顾继续按行引用。
            lines = lines.map(line -> SENTENCE_END.matcher(line).replaceAll("$0\n")).flatMap(String::lines);
        }
        for (String line : lines.filter(part -> !part.isBlank()).toList()) {
            excerpts.add(new Excerpt(role, messages.size(), label, line));
            text.add("【" + excerpts.size() + "】" + speaker + "：" + line);
        }
        messages.add(new LlmMessage(role, text.toString()));
    }

    @Override
    public LlmRequest request(int outputTokens) {
        return new LlmRequest(messages, new LlmOptions(outputTokens, null, List.of(), LlmResponseFormat.JSON_OBJECT));
    }

    @Override
    public String retryInstructions() {
        return "。沿用原编号。只选直接相关的原话，按要求的 JSON 格式返回整数编号，不填引文或发言人。";
    }

    @Override
    public String apply(String raw) {
        JsonNode answer = parse(raw);
        String discussion = discussion(select(answer, SPEECH));
        StringJoiner parts = new StringJoiner("\n\n");
        if (!historyOnly) {
            String prose = story(answer);
            if (includeProse) {
                parts.add(prose);
            }
        }
        if (includeNotes) {
            parts.add(notes(answer));
        }
        String content = parts.add(discussion).toString();
        if (new ConservativeTokenEstimator().estimate(content) > replyBudget) {
            throw new StructuredOutputException("所选原话超出回复预算，请缩小到直接相关的段落");
        }
        return content;
    }

    private JsonNode parse(String raw) {
        try {
            JsonNode result = mapper.reader().with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(raw);
            if (result == null || !result.isObject()) {
                throw new StructuredOutputException("回顾结果必须为对象");
            }
            int fields = MIXED_FIELD_COUNT + (includeNotes ? 1 : 0);
            boolean valid = historyOnly ? result.size() == 1
                    : result.size() == fields && result.path(ACTION_ONLY).isBoolean();
            if (!valid) {
                throw new StructuredOutputException("回顾结果的字段不符合要求");
            }
            return result;
        } catch (JsonProcessingException exception) {
            throw new StructuredOutputException("回顾结果无法解析", exception);
        }
    }

    private List<Excerpt> select(JsonNode result, String field) {
        JsonNode references = result.path(field);
        if (!references.isArray()) {
            throw new StructuredOutputException(field + "必须为编号数组");
        }
        // 不按模型返回顺序确定先后，也不接受它自行提供的发言人、原文或采纳结论。
        Set<Integer> selected = new TreeSet<>();
        for (JsonNode ref : references) {
            if (!ref.isIntegralNumber() || !ref.canConvertToInt() || ref.intValue() < 1
                    || ref.intValue() > excerpts.size()) {
                throw new StructuredOutputException(field + "编号不存在");
            }
            int index = ref.intValue() - 1;
            Excerpt excerpt = excerpts.get(index);
            if (!field.equals(excerpt.field())) {
                throw new StructuredOutputException("正文、资料和发言的编号不能混用");
            }
            // 作者简短的“好”可能就是采纳。仅过滤助手单独的应答，不推断作者态度。
            if (excerpt.role() != LlmRole.ASSISTANT || !ACKNOWLEDGEMENT.matcher(excerpt.text().strip()).matches()) {
                selected.add(index);
            }
        }
        if (selected.isEmpty() && !references.isEmpty()) {
            throw new StructuredOutputException("请核对实际提议和取舍，不要只选助手的简短应答");
        }
        return selected.stream().map(excerpts::get).toList();
    }

    private String notes(JsonNode answer) {
        List<Excerpt> notes = select(answer, NOTES);
        if (notes.isEmpty()) {
            return "从这次能看到的作品资料里，我没法确认这一点。";
        }
        StringJoiner quotes = new StringJoiner("\n");
        for (Excerpt note : notes) {
            String label = NOTES.equals(note.label()) ? "作品资料" : note.label();
            quotes.add(label + "里记的是「" + note.text() + "」");
        }
        return quotes.toString();
    }

    private String story(JsonNode answer) {
        List<Excerpt> story = select(answer, STORY);
        boolean actionOnly = answer.path(ACTION_ONLY).booleanValue();
        if (story.isEmpty()) {
            if (actionOnly) {
                throw new StructuredOutputException("只写经过时必须选出对应的正文");
            }
            return "从这次能看到的正文里，我没法确认这一点。";
        }
        StringJoiner quotes = new StringJoiner("」\n「", "正文里写的是「", "」");
        // 同一行可能既在当前章节，又被补查命中。展示时保留带章节版本的原句，检查记录仍保留全部编号。
        Set<String> published = new HashSet<>();
        for (Excerpt part : story) {
            if (PUBLISHED_TEXT.equals(part.label())) {
                published.add(EDITION.matcher(part.text()).replaceFirst(""));
            }
        }
        for (Excerpt part : story) {
            if (!CURRENT_TEXT.equals(part.label()) || !published.contains(part.text())) {
                quotes.add(part.text());
            }
        }
        return asksAboutMotive && actionOnly ? quotes + "这里写了经过，没说原因。" : quotes.toString();
    }

    private String discussion(List<Excerpt> selected) {
        if (selected.isEmpty()) {
            return excerpts.stream().noneMatch(part -> part.role() != LlmRole.SYSTEM)
                    ? "我这里看不到此前的聊天记录，无法确认我们讨论过什么。"
                    : "在能看到的聊天里，我没找到和这个问题相关的原话。";
        }
        // 编号已全部校验并按时间排序。只问首句时不带出后续取舍，也不额外推断是否采纳。
        List<Excerpt> quotes = firstQuoteOnly ? selected.subList(0, 1) : selected;
        StringBuilder result = new StringBuilder();
        int previous = -1;
        for (Excerpt excerpt : quotes) {
            boolean first = result.isEmpty();
            if (!first) {
                result.append('\n');
            }
            if (excerpt.message() != previous) {
                result.append(excerpt.role() == LlmRole.USER ? "你" : "我");
                result.append(first ? "当时说过" : "后来说");
                previous = excerpt.message();
            }
            result.append('「').append(excerpt.text()).append('」');
        }
        if (!firstQuoteOnly && selected.stream().allMatch(excerpt -> excerpt.role() == LlmRole.ASSISTANT)) {
            result.append("\n这只是我当时的说法，不能算你已经采纳。");
        }
        return result.toString();
    }

    private record Excerpt(LlmRole role, int message, String label, String text) {
        String field() {
            if (role != LlmRole.SYSTEM) {
                return SPEECH;
            }
            return CURRENT_TEXT.equals(label) || PUBLISHED_TEXT.equals(label) ? STORY : NOTES;
        }
    }
}
