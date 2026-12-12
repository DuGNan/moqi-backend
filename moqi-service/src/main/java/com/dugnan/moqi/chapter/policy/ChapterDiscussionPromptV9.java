package com.dugnan.moqi.chapter.policy;

import java.util.List;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;

import com.dugnan.moqi.context.StoryContextAuthorityStatus;
import com.dugnan.moqi.context.StoryContextItem;
import com.dugnan.moqi.context.StoryContextSourceType;
import com.dugnan.moqi.llm.LlmMessage;
import com.dugnan.moqi.llm.LlmRole;

/**
 * @author dgn
 * @date 2026-11-18
 * @description 按作者本轮表达组织普通章节共创回复。
 */
public final class ChapterDiscussionPromptV9 {
    public static final String POLICY_VERSION = "chapter-reply-policy-v9";
    private static final Pattern CLOSE_DISCUSSION = Pattern.compile(
            "(?:讨论|聊)(?:先)?到这里[。！!\\s]*$|(?:^|[，。；])(?:今天|本轮|这次)?到此为止[。！!\\s]*$");
    private static final Pattern JUDGMENT_ONLY = Pattern.compile(
            "(?:^|[，。！？；：\\n])\\s*(?:本轮|这轮)?(?:只|仅)(?:谈|说|做|作)判断(?=$|[，。！？；：\\s])");
    private static final Pattern IMPLIED_GAP_QUESTION = Pattern.compile(
            "(^|[，,。！？；：\\n])([ \\t]*)(?:有)?哪(?:一)?[处点]还(?:没有|没)立住"
                    + "(?=[。！？?；]\\s*(?:本轮|这轮)?(?:只|仅)(?:谈|说|做|作)判断[。！？!\\s]*$)");
    private static final Pattern REQUEST_JUDGMENT = Pattern.compile(
            "(?:^|[，。；：\\n])\\s*(?:你(?:再)?(?:说说|判断|怎么看)|按[^。；\\n]{0,36}再判断|只谈判断|请(?:你)?判断)");

    private ChapterDiscussionPromptV9() {
    }

    public static boolean applies(ConversationReplyTaskInputV1 input) {
        return supports(input.policyVersion())
                && ChapterDiscussionPromptV8.isSingleDirectionDiscussion(
                        input.replyMode(), input.replyScope(), input.proseObjectId());
    }

    static boolean supports(String version) {
        return POLICY_VERSION.equals(version) || ChapterReplyGrounding.EVIDENCE_POLICY_VERSION.equals(version)
                || ParagraphEvidenceReview.POLICY_VERSION.equals(version);
    }

    public static List<LlmMessage> generationMessages(List<StoryContextItem> items) {
        return generationMessages(items, ChapterDiscussionPromptV9::modelAuthorInput);
    }

    static List<LlmMessage> generationMessages(List<StoryContextItem> items, UnaryOperator<String> currentInput) {
        return items.stream().map(item -> {
            LlmRole role = LlmRole.valueOf(item.messageRole());
            if (role == LlmRole.SYSTEM && item.authorityStatus() == StoryContextAuthorityStatus.CANDIDATE) {
                role = LlmRole.ASSISTANT;
            }
            String content = item.sourceType() == StoryContextSourceType.USER_INPUT && role == LlmRole.USER
                    ? currentInput.apply(item.content()) : item.content();
            return new LlmMessage(role, content);
        }).toList();
    }

    public static String modelAuthorInput(String authorMessage) {
        return IMPLIED_GAP_QUESTION.matcher(authorMessage).replaceFirst("$1$2这些变化是否已经立住");
    }

    public static String compile(ConversationReplyTaskInputV1 input, String authorMessage) {
        String depth = input.replyDepth() == ReplyDepth.BALANCED ? ""
                : ConversationReplyPromptTemplatesV5.depth(input.replyMode(), input.replyDepth());
        return """
                你是作者的小说讨论伙伴。用作者已给的动作回答本轮，保留谁开口、谁接手、动作落在什么人或物上。
                讨论中不写正文，不邀作者起稿。
                """ + turnTask(authorMessage) + depth + ConversationReplyPromptTemplatesV5.authority()
                + ConversationReplyPromptTemplatesV5.conversation(
                        input.consecutiveQuestionSuppressed(), input.crossChapterRequested());
    }

    private static String turnTask(String authorMessage) {
        String latest = authorMessage == null ? "" : authorMessage;
        if (CLOSE_DISCUSSION.matcher(latest).find()) {
            return "作者在收束讨论。只答最后的问题，分别说各自主动做了什么、对方怎样接住，答完就停。\n";
        }
        if (JUDGMENT_ONLY.matcher(latest).find()) {
            return "本轮只交付阅读判断，写成一段。选作者这轮点明的一层变化，把这轮最能体现它的一个动作，"
                    + "与前面直接呼应的一个动作连起来读。指出原话里谁主动做、谁接手，再说明读者能否从这两笔读出变化。"
                    + "这两笔读得通，就以这层已立住收束；确实读不通，只说现有动作在哪里使理解中断。"
                    + "答到判断为止，不给补写方案。\n";
        }
        if (REQUEST_JUDGMENT.matcher(latest).find()) {
            return "用最能说明变化的两处已有动作回答作者。若问是否有缺口，只检验作者问的那层变化。"
                    + "把能够接起来的动作讲清楚，就可以判断它已成立；小细节还有别的写法不影响这个判断。\n";
        }
        return "作者发问就只答那一问；作者补充构思时，只给一处读感：挑一个已经给出的动作或来回，"
                + "说它让人物的相处显出什么变化，说完就停。\n";
    }
}
