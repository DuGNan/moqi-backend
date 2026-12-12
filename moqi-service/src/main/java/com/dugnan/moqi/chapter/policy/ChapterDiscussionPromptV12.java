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

    public static List<LlmMessage> generationMessages(List<StoryContextItem> items) {
        // 稳定排序保留资料与历史轮次的先后，只把本轮任务放到作者原话之前。
        List<StoryContextItem> ordered = items.stream()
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
        if (input.replyDepth() == ReplyDepth.BALANCED) {
            rule.append("自然地说几句就停，不分栏目，不邀作者做下一步。");
        } else {
            rule.append(ConversationReplyPromptTemplatesV5.depth(input.replyMode(), input.replyDepth()));
        }
        return rule.append(ConversationReplyPromptTemplatesV5.conversation(
                input.consecutiveQuestionSuppressed(), input.crossChapterRequested())).toString();
    }
}
