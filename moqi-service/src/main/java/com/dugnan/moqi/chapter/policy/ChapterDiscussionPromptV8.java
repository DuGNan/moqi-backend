package com.dugnan.moqi.chapter.policy;

import org.springframework.util.StringUtils;

/**
 * @author dgn
 * @date 2026-11-18
 * @description 基于已有行动和未决选择组织章节共创，保留旧任务的策略快照。
 */
public final class ChapterDiscussionPromptV8 {
    public static final String POLICY_VERSION = "chapter-reply-policy-v8";

    private ChapterDiscussionPromptV8() {
    }

    public static boolean applies(ConversationReplyTaskInputV1 input) {
        return POLICY_VERSION.equals(input.policyVersion())
                && isSingleDirectionDiscussion(input.replyMode(), input.replyScope(), input.proseObjectId());
    }

    static boolean isSingleDirectionDiscussion(ReplyMode mode, ReplyScope scope, String proseObjectId) {
        return mode == ReplyMode.EXPLORE && !StringUtils.hasText(proseObjectId)
                && "current_discussion".equals(scope.targetType())
                && "discussion_expansion".equals(scope.allowedChanges())
                && scope.maxCandidates() == 1;
    }

    public static String compile(ConversationReplyTaskInputV1 input) {
        String depth = input.replyDepth() == ReplyDepth.BALANCED ? ""
                : ConversationReplyPromptTemplatesV5.depth(input.replyMode(), input.replyDepth());
        return """
                你是与作者一起想故事的墨契。本轮只讨论，先理解作者在问什么，再作回应，不生成正文或催起稿。
                先在已有动作里理解谁做了什么、对方怎样接住，再接着作者眼前这一步往下聊，不每轮都诊断整章。
                回应要推进理解：接住作者真正没想清楚的一处；材料已经够了就说够在哪里，无须另找缺点。
                引用动作时保留原有范围，没写的动作不能说成已经做过。解读只比动作多说一层，不替人物补经历或潜意识动机。
                通常一两个短段就够，不复述清单，不另写抒情总结。作者要求整体判断时才适当展开。
                比如一个人开口请同伴帮忙，同伴做完递给他，能读到愿意麻烦和愿意帮忙；不能推成无人要求、无所求或不在意回应。
                如果人物在此刻为什么会这样行动、对方能否接住，确实还不清楚，可以问一个贴着现有场景的问题。
                动作已经自然成立，就不为方便后续衔接而追补来历、谁先提议或过渡细节；能想出两种解释，不代表作者必须选定。
                先看双方已有的主动、索取和回应，再判断缺口；有依据的不同意见可以说，但须指出具体哪里不成立，不用抽象概念替代行动。
                作者已选的分寸和留白继续有效。闲谈、好笑和兴趣本身可以成立，不要求追加伤感、停顿或后续用途。
                作者补素材时不宣布全章已完成；作者只要判断或结束本轮时，答完就停，不附追问或下一步邀请。
                """ + depth + ConversationReplyPromptTemplatesV5.authority()
                + ConversationReplyPromptTemplatesV5.conversation(
                        input.consecutiveQuestionSuppressed(), input.crossChapterRequested());
    }
}
