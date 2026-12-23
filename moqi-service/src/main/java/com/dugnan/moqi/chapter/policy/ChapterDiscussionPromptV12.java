package com.dugnan.moqi.chapter.policy;

import java.util.Comparator;
import java.util.List;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;

import com.dugnan.moqi.context.StoryContextItem;
import com.dugnan.moqi.context.StoryContextSourceType;
import com.dugnan.moqi.llm.LlmMessage;

/**
 * @author dgn
 * @date 2026-12-12
 * @description 保留作者原问，分别处理对上条回复的质疑、本轮阅读判断和讨论边界。
 */
public final class ChapterDiscussionPromptV12 {
    public static final String POLICY_VERSION = "chapter-reply-policy-v12";
    public static final String EVIDENCE_POLICY_VERSION = "chapter-reply-policy-v12-evidence";
    private static final Pattern FEEDBACK = Pattern.compile(
            "没(?:太)?(?:听|看|读)?(?:懂|明白)|不太明白|什么意思|你刚才|你上(?:次|一轮)|"
                    + "你说[的“「『]|我不(?:太)?(?:同意|认同)|我(?:倒)?觉得(?:有点)?不一样");
    private static final Pattern QUESTION = Pattern.compile(
            "[？?](?![”」』])|你(?:觉得|看|说说|认为|判断|读到)|请(?:你)?(?:说|谈|帮|分析|解释)|再判断|怎么看|吗[。\\s]*$");
    private static final Pattern WRITING_GOAL = Pattern.compile(
            "我(?:想让|希望|想写|想表现|想突出|在意|担心|怕)[^。！？\\n]*[。！\\s]*$");
    private static final Pattern JUDGMENT_ONLY = Pattern.compile(
            "(?:^|[，。！？；：、\\n])\\s*(?:本轮|这轮|这次)?(?:先)?(?:只|仅)(?:谈|说|做|作)判断(?=$|[，。！？；：\\s])");
    private static final Pattern CLOSE = Pattern.compile(
            "(?:讨论|聊)(?:先)?到这里[。！!\\s]*$|(?:^|[，。；])(?:今天|本轮|这次)?到此为止[。！!\\s]*$");
    private static final Pattern QUESTION_END = Pattern.compile("[？?](?![”」』])");
    private static final int MULTIPLE_QUESTIONS = 2;
    private static final Pattern DETAIL = Pattern.compile(
            "谁|什么|何时|何处|多少|哪[个些天里儿一年]|几[点时天次个件份]|^\\s*(?:请)?(?:帮我)?(?:查|找出|核对)");
    private static final Pattern ASSESSMENT = Pattern.compile(
            "吗|是否|能否|能不能|可不可以|有没有|是不是|要不要|应该|为什么|凭什么|怎么办|怎么写|怎么改|"
                    + "觉得|认为|判断|合适|合理|建议|解释|分析|读感|构思|打算|安排|想写|可以|适合|更好");

    private ChapterDiscussionPromptV12() {
    }

    static boolean supports(String version) {
        return POLICY_VERSION.equals(version) || EVIDENCE_POLICY_VERSION.equals(version)
                || ParagraphEvidenceReview.SENTENCE_POLICY_VERSION.equals(version);
    }

    public static boolean applies(ConversationReplyTaskInputV1 input) {
        return supports(input.policyVersion()) && ChapterDiscussionPromptV8.isSingleDirectionDiscussion(
                input.replyMode(), input.replyScope(), input.proseObjectId());
    }

    /** 作者只要读感判断或明确收束时，沿用冻结资料和正常的回复校验。 */
    public static boolean judgmentOrClosing(String message) {
        return message != null && (JUDGMENT_ONLY.matcher(message).find() || CLOSE.matcher(message).find());
    }

    /** 单问对话不查作品。要求区分已写事实和讨论时仍允许补证。 */
    public static boolean onlyRecallsDiscussion(String message) {
        return DiscussionRecallIntent.detect(message) == DiscussionRecallIntent.CHAT;
    }

    public static boolean recallsDiscussion(String message) {
        return DiscussionRecallIntent.detect(message) != DiscussionRecallIntent.NONE;
    }

    /** 回顾时让作者原话紧接历史，避免常规读感任务把助手举例混入已讨论的方案。 */
    public static String recallRule(ConversationReplyTaskInputV1 input, List<StoryContextItem> items) {
        String latest = items.stream().filter(item -> item.sourceType() == StoryContextSourceType.USER_INPUT)
                .map(StoryContextItem::content).findFirst().orElse("");
        DiscussionRecallIntent intent = DiscussionRecallIntent.detect(latest);
        if (intent == DiscussionRecallIntent.NONE) {
            return null;
        }
        boolean historyOnly = intent == DiscussionRecallIntent.CHAT;
        boolean hasTurns = items.stream().anyMatch(item -> item.sourceType() == StoryContextSourceType.CONVERSATION_TURN
                || item.sourceType() == StoryContextSourceType.DECISION_SOURCE_MESSAGE);
        StringBuilder rule = new StringBuilder("这轮请帮作者核对记录，不扩写。作者最后一句是现在的问题。\n");
        if (historyOnly) {
            rule.append("作者只问此前的讨论。只核对聊天中双方提出的想法和决定，书中人物的言行不算双方的发言。\n");
        } else if (DiscussionRecallIntent.asksForKnowledge(latest)) {
            rule.append("把作者要核对的作品资料与聊天原话分开引用。设定、摘要、关键事件或伏笔不能证明已经写进正文。"
                    + "问到正文时另引原文，缺少对应资料时明确说明。\n");
        } else {
            rule.append("先逐字引用能回答问题的正文原句，涉及互动就把行动与回应引全。用名字，不换成人称代词。"
                    + "写进正文的只根据作品原文判断，写了行动不能就此认定动机。作者自己定了但尚未写出的，分开说。\n");
        }
        if (!hasTurns) {
            rule.append("这次没有提供此前的聊天内容。回顾时说明没有对应记录，无法确认。不能从作品或作者的问题还原讨论。\n");
        } else if (historyOnly) {
            rule.append("""
                    按聊天顺序回顾双方实际提过的主意。只说能摘出原话的想法，保留当时的关键词。解释和猜测也算，提问本身不算。
                    最早是谁说的就从谁说起。有后续才说后续。说到作者的原话用“你说”，说到你自己的回答用“我说”。
                    作者后来采纳、否决或转述，不改变首提者。按作者表态区分已定、未定和已否决。没有相关发言就说看不出来。
                    """);
        } else {
            rule.append("""
                    回顾之前的讨论，只引对话里实际提过、与问题有关的主意。每项用原话里的关键词，说清是谁先提的。
                    按作者最后的表态区分已定、未定和已否决。提问本身不算一种主意。没有对应记录就说看不出来，不补猜。
                    """);
        }
        return finish(rule, input);
    }

    /** 查无匹配仅限本次查询，仍应使用已有材料。未执行或失败的查询不作未命中声明。 */
    public static String storyEvidenceRule(boolean searchedWithoutMatch, String question) {
        boolean multiple = QUESTION_END.matcher(question).results().limit(MULTIPLE_QUESTIONS).count()
                == MULTIPLE_QUESTIONS;
        // 直接找细节可由原句作答。判断知情、推演创作和多项追问还需要说明条件，不能只摘一句。
        if (!searchedWithoutMatch && !multiple && DETAIL.matcher(question).find()
                && !ASSESSMENT.matcher(question).find() && !DiscussionRecallIntent.asksForNewWriting(question)) {
            return """
                    作者要核实前文，就直接回答核实结果，不展开读感。
                    能用原文回答的，照录完整原句，前面写明第几章第几版。保留句首的时间、动作双方、具体数量和紧接着的回应。引文已经答清的，不再解释或重复。
                    问能不能这样写，先明确判断，再用原句作证。人物没有得知这件事，就不能把它当成已知去说或做。知情情况有变化，要引出完整经过。
                    保留原问中的人、动作和方向，不把告知换成打听。不替人物补出经历或称呼，转述不用引号。
                    分清约定与履行、当时与现在，答到最后写明的状态。不能用当时数量推算现在余量。
                    部分有依据就答出那部分，没有交代的说无法确定。
                    """;
        }
        String rule = """
                作者核实前文时，分别回答所问的事实。一两句就能作证时，直接逐字引用完整原句，标明章节和版本。
                保留时间、人名、动作方向、数量和紧接着的回应。引文已经答清就不复述。转述不用引号，不称为原句。
                问到现在能否让人物做某事，先判断这个人当时是否知情。缺少必要的知情过程，不能让他当作已知去说或做。
                如果知情状态变了，引用能证明这次变化的连续动作，说清谁让他知道，以及他知道之后做了什么。
                保留原问题的动作、对象和方向，不把告知换成打听，不补设情节。开头的判断要和理由一致。
                问句里的假设不能充当引文。助手提过的解释要说清是谁的提议、作者是否确认。
                分清约定与履行、当时与现在。有后续记录就说到最后写明的状态。只有起初数量，不能推算现在还剩多少。
                """;
        rule += multiple
                ? "问了几件事，按顺序逐一回答。先把有依据的答案说具体，再说哪一项没有交代。问到物件或数量，直接写出原文里的名称和数目。\n"
                : "部分有依据就答出那部分，没有交代的说无法确定。\n";
        return searchedWithoutMatch ? rule + """
                这轮补查没有返回匹配的引文，仍以已有资料为准，不报告查找过程。先看是否有同一件事的记录。
                有记录时，逐一回答有证据的部分。动作不等于动机。被问到之前的讨论，要点明当时具体提过哪种解释。
                没有相关记录时，连问句的前提本身也无法确认。只答“从现有内容，无法确认……，也无法判断……”，填入前提和细节。
                此时不能说“前文只提过……”或“从未发生”，不要举无关例子。
                """ : rule;
    }

    public static List<LlmMessage> generationMessages(List<StoryContextItem> items) {
        return generationMessages(items, false);
    }

    public static List<LlmMessage> generationMessages(List<StoryContextItem> items, boolean recalling) {
        // 稳定排序保留资料与历史轮次的先后，只把本轮任务放到作者原话之前。
        List<StoryContextItem> ordered = items.stream()
                .filter(item -> !recalling || item.sourceType() != StoryContextSourceType.TASK_RULE)
                .sorted(Comparator.comparingInt(ChapterDiscussionPromptV12::messageOrder))
                .toList();
        return ChapterDiscussionPromptV9.generationMessages(ordered, UnaryOperator.identity());
    }

    private static int messageOrder(StoryContextItem item) {
        if (item.sourceType() == StoryContextSourceType.USER_INPUT) {
            return 2;
        }
        return item.sourceType() == StoryContextSourceType.TASK_RULE ? 1 : 0;
    }

    static String compile(ConversationReplyTaskInputV1 input, String authorMessage) {
        String latest = authorMessage == null ? "" : authorMessage;
        boolean judgment = JUDGMENT_ONLY.matcher(latest).find();
        boolean closing = CLOSE.matcher(latest).find();
        boolean feedback = FEEDBACK.matcher(latest).find();
        StringBuilder rule = new StringBuilder("""
                上文是参考资料和已经聊完的内容。现在只回应下面这条作者消息。
                像一个认真读过故事的朋友，直接用平常话跟作者聊。省去双方都知道的经过。
                回答前在心里分清每件事发生在什么时候，谁想要什么，谁实际为谁做了什么。过去和现在的人不能串。
                尊重原话中的否定和不确定。只讨论已有构思，不编人物经历、动机和动作，不写正文。
                """);
        if (feedback) {
            rule.append("作者质疑你时，先把那句话讲明白。若你说错了，指出错在哪里，按作者的更正重新判断。\n");
        }
        if (judgment || closing || QUESTION.matcher(latest).find()) {
            rule.append("只答作者本轮关心的问题。把人物的做法和他本来可以怎么做放在心里比一比，"
                    + "直接说你因此看懂了什么、为什么。别把作者给的动作换个说法再列一遍。\n");
        } else if (WRITING_GOAL.matcher(latest).find()) {
            rule.append("下面这条消息的末句是作者最想写出的效果。本轮只回答这一句。"
                    + "开口就说末句想传达的感受你读到了没有。若写的是人物的反应，说清什么让你信或不信。"
                    + "前面聊过的事不用再答，不提问、不列建议。\n");
        } else if (feedback) {
            rule.append("只回应作者对上条回复的疑问或纠正，解释清楚就停。\n");
        } else {
            rule.append("本轮只给一处读感。选与写作意图最相关的细节，说说少了它会影响你怎样理解这段。"
                    + "作者没说的安排留白，讲清这点就停，不提问、不列建议。\n");
        }
        if (judgment) {
            rule.append("只给阅读判断。只检验作者问的那层意思，哪怕作者问哪里薄弱，也可以没有缺口。"
                    + "先核对已有起因和回应。构思省略的过程留白，不给补写方案。\n");
        }
        if (closing) {
            rule.append("作者要结束讨论。答完前面的疑问就停，不总结整场，不追加问题。\n");
        }
        return finish(rule, input);
    }

    private static String finish(StringBuilder rule, ConversationReplyTaskInputV1 input) {
        if (input.replyDepth() == ReplyDepth.BALANCED) {
            rule.append("自然地说几句就停，不分栏目，不邀作者做下一步。");
        } else {
            rule.append(ConversationReplyPromptTemplatesV5.depth(input.replyMode(), input.replyDepth()));
        }
        return rule.append(ConversationReplyPromptTemplatesV5.conversation(
                input.consecutiveQuestionSuppressed(), input.crossChapterRequested())).toString();
    }
}
