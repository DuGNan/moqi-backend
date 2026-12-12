package com.dugnan.moqi.chapter.policy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;

import org.junit.jupiter.api.Test;

import com.dugnan.moqi.context.StoryContextAuthorityStatus;
import com.dugnan.moqi.context.StoryContextItem;
import com.dugnan.moqi.context.StoryContextSourceType;
import com.dugnan.moqi.llm.LlmMessage;
import com.dugnan.moqi.llm.LlmRole;

/**
 * @author dgn
 * @date 2026-08-26
 * @description 验证章节讨论策略只编译为模型可理解的自然中文。
 */
class ConversationReplyPromptCompilerTest {

    private static final List<String> FORBIDDEN_TERMS = List.of(
            "primaryIntent",
            "allowedChanges",
            "maxCandidates",
            "权威状态",
            "confirmed",
            "candidate",
            "pending",
            "rejected",
            "evidence",
            "约 150 至 400 字",
            "最多出现一个问号",
            "schemaVersion",
            "single_choice",
            "open_question",
            "questionId",
            "optionId",
            "allowCustom",
            "content",
            "interaction");

    private final ConversationReplyPromptCompiler compiler = new ConversationReplyPromptCompiler();

    @Test
    void compilesNaturalChineseWithoutInternalPolicyTerms() {
        for (ReplyMode mode : ReplyMode.values()) {
            for (ReplyDepth depth : ReplyDepth.values()) {
                String prompt = compiler.compile(input(mode, depth, scope(mode)));

                assertThat(prompt).doesNotContain(FORBIDDEN_TERMS.toArray(String[]::new));
                assertThat(prompt).contains("作者").containsPattern("本轮|这一轮");
            }
        }
    }

    @Test
    void selectsQuestionsForNewChapterExplorationOnly() {
        var explore = scope(ReplyMode.EXPLORE);
        String marker = "回应要推进理解";
        assertThat(compiler.compile(input(ReplyMode.EXPLORE, ReplyDepth.BALANCED, explore,
                "chapter-reply-policy-v8")))
                .contains(marker, "已有动作", "不生成正文或催起稿")
                .doesNotContain("作者换一个答案");
        assertThat(compiler.compile(input(ReplyMode.EXPLORE, ReplyDepth.BALANCED, explore)))
                .doesNotContain(marker, "作者换一个答案");
        assertThat(DefaultReplyPolicyResolver.POLICY_VERSION).isEqualTo("chapter-reply-policy-v5");
        assertThat(compiler.compile(input(ReplyMode.EXPLORE, ReplyDepth.BALANCED, explore,
                "chapter-reply-policy-v7"))).contains("作者换一个答案").doesNotContain(marker);
        assertThat(compiler.compile(input(ReplyMode.EXPLORE, ReplyDepth.BALANCED, explore,
                "chapter-reply-policy-v5"))).doesNotContain(marker);
        assertThat(compiler.compile(input(ReplyMode.DRAFT, ReplyDepth.BALANCED, scope(ReplyMode.DRAFT))))
                .doesNotContain(marker);
    }

    @Test
    void compilesIntentFirstDiscussionOnlyForFrozenPreviewPolicy() {
        var explore = scope(ReplyMode.EXPLORE);
        var preview = input(ReplyMode.EXPLORE, ReplyDepth.BALANCED, explore,
                ChapterDiscussionPromptV9.POLICY_VERSION);
        assertThat(compiler.compile(preview, "她接过钥匙，只说晚上见。"))
                .contains("挑一个已经给出的动作或来回")
                .doesNotContain("若问是否有缺口");
        assertThat(compiler.compile(preview, "她接过钥匙。你说说这段关系有没有变化。"))
                .contains("只检验作者问的那层变化", "动作落在什么人或物上");
        assertThat(compiler.compile(preview, "你说说他们各自做了什么，今天讨论到这里。"))
                .contains("作者在收束讨论")
                .doesNotContain("若问是否有缺口");
        var evidencePreview = input(ReplyMode.EXPLORE, ReplyDepth.BALANCED, explore,
                ChapterReplyGrounding.EVIDENCE_POLICY_VERSION);
        assertThat(compiler.compile(evidencePreview, "她接过钥匙，只说晚上见。"))
                .isEqualTo(compiler.compile(preview, "她接过钥匙，只说晚上见。"));
        assertThat(ChapterReplyGrounding.usesEvidenceReview(evidencePreview)).isTrue();
        assertThat(ChapterReplyGrounding.usesCombinedReview(preview)).isTrue();
        assertThat(ChapterReplyGrounding.required(input(ReplyMode.EXPLORE, ReplyDepth.BALANCED, explore))).isFalse();
        assertThat(compiler.compile(input(ReplyMode.DRAFT, ReplyDepth.BALANCED, scope(ReplyMode.DRAFT),
                ChapterDiscussionPromptV9.POLICY_VERSION))).doesNotContain("挑一个已经给出的动作或来回");
    }

    @Test
    void keepsExplicitJudgmentOnlyTurnsOnExistingActions() {
        var preview = input(ReplyMode.EXPLORE, ReplyDepth.BALANCED, scope(ReplyMode.EXPLORE),
                ChapterDiscussionPromptV9.POLICY_VERSION);

        assertThat(compiler.compile(preview, "她等他坐下，把伞交给他。你说说这里有没有立住。只谈判断。"))
                .contains("前面直接呼应的一个动作", "答到判断为止")
                .doesNotContain("只检验作者问的那层变化");
        assertThat(compiler.compile(preview, "你说说这里有没有立住。我不只谈判断，还想讨论改法。"))
                .contains("只检验作者问的那层变化")
                .doesNotContain("本轮只交付阅读判断");
    }

    @Test
    void keepsFeedbackAndJudgmentWhenTheAuthorClosesTheConversation() {
        var preview = input(ReplyMode.EXPLORE, ReplyDepth.BALANCED, scope(ReplyMode.EXPLORE),
                ChapterDiscussionPromptV12.EVIDENCE_POLICY_VERSION);
        String text = "你说两个人都让了一步，我没太听明白。她让在哪？先只谈判断。今天就聊到这里。";
        assertThat(compiler.compile(preview, text))
                .contains("先把那句话讲明白", "只给阅读判断", "答完前面的疑问就停")
                .doesNotContain("分别说各自主动做了什么", "挑一个已经给出的动作");
        assertThat(ChapterReplyGrounding.usesParagraphReview(preview)).isTrue();
        assertThat(ChapterReplyGrounding.usesEvidenceReview(preview)).isTrue();
    }

    @Test
    void keepsTheWritingGoalAndAllowsJudgmentWithoutForcingAGap() {
        var scope = scope(ReplyMode.EXPLORE);
        var preview = input(ReplyMode.EXPLORE, ReplyDepth.BALANCED, scope, ChapterDiscussionPromptV12.POLICY_VERSION);
        var reviewed = input(ReplyMode.EXPLORE, ReplyDepth.BALANCED, scope,
                ChapterDiscussionPromptV12.EVIDENCE_POLICY_VERSION);
        var checked = input(ReplyMode.EXPLORE, ReplyDepth.BALANCED, scope,
                ParagraphEvidenceReview.SENTENCE_POLICY_VERSION);
        String text = "他把伞放在门外。我想让人觉得她记得那个约定。";
        assertThat(compiler.compile(checked, text)).isEqualTo(compiler.compile(reviewed, text));
        assertThat(ChapterReplyGrounding.usesSentenceReview(checked)).isTrue();
        assertThat(ChapterReplyGrounding.usesSentenceReview(reviewed)).isFalse();
        assertThat(ChapterReplyGrounding.usesSentenceReview(preview)).isFalse();
        assertThat(compiler.compile(preview, text)).isEqualTo(compiler.compile(reviewed, text))
                .contains("本轮只回答这一句", "省去双方都知道的经过", "不提问、不列建议")
                .doesNotContain("先把那句话讲明白", "只给阅读判断", "作者要结束讨论");
        assertThat(compiler.compile(preview, "有哪一处还没立住。只谈判断。")).contains("可以没有缺口");
        assertThat(compiler.compile(preview, "我不只谈判断，还想谈改法。")).doesNotContain("不给补写方案");
        assertThat(compiler.compile(preview, "他问她：“你还来吗？”我想写他的迟疑。"))
                .contains("本轮只回答这一句");
        assertThat(compiler.compile(preview, "他把伞递给她，自己先走。"))
                .contains("本轮只给一处读感");
        assertThat(compiler.compile(preview, "你觉得这里转得急吗？"))
                .contains("只答作者本轮关心的问题").doesNotContain("本轮只给一处读感");
        assertThat(ChapterReplyGrounding.usesCombinedReview(preview)).isTrue();
        assertThat(ChapterReplyGrounding.usesEvidenceReview(preview)).isFalse();
        assertThat(ChapterReplyGrounding.usesParagraphReview(preview)).isFalse();
        var deep = input(ReplyMode.EXPLORE, ReplyDepth.DEEP, scope, ChapterDiscussionPromptV12.POLICY_VERSION);
        assertThat(compiler.compile(deep, text)).contains("深入推演当前问题");
    }

    @Test
    void neutralizesTheImpliedGapOnlyInTheAuthorsFinalJudgmentQuestion() {
        String action = "他问：“有哪一处还没立住？”她接过伞。";
        String question = "你说说相处变了什么，有哪一处还没立住。";
        String latest = action + question + "只谈判断。";
        var current = new StoryContextItem(StoryContextSourceType.USER_INPUT, "latest", null, null,
                "USER", latest, true, 0, 0, 10, 10, null, StoryContextAuthorityStatus.EVIDENCE);
        assertThat(ChapterDiscussionPromptV9.generationMessages(List.of(current)))
                .extracting(LlmMessage::content)
                .containsExactly(action + "你说说相处变了什么，这些变化是否已经立住。只谈判断。");
        assertThat(current.content()).isEqualTo(latest);
        assertThat(ChapterDiscussionPromptV12.generationMessages(List.of(current)))
                .containsExactly(new LlmMessage(LlmRole.USER, latest));
        assertThat(ChapterDiscussionPromptV9.modelAuthorInput(action + question)).isEqualTo(action + question);
        assertThat(ChapterDiscussionPromptV9.modelAuthorInput(action + "只谈判断。")).isEqualTo(action + "只谈判断。");
    }

    @Test
    void usesAnAssistantRoleForUnconfirmedSystemCandidatesOnly() {
        var rules = new StoryContextItem(StoryContextSourceType.TASK_RULE, "rule", null, null,
                "SYSTEM", "只聊当前问题", true, 0, 0, 10, 10, null, StoryContextAuthorityStatus.CONFIRMED);
        var summary = new StoryContextItem(StoryContextSourceType.CHAPTER_SUMMARY, "summary", null, null,
                "SYSTEM", "待作者确认的问题", false, 0, 1, 10, 10, null, StoryContextAuthorityStatus.CANDIDATE);
        var author = new StoryContextItem(StoryContextSourceType.USER_INPUT, "author", null, null,
                "USER", "先聊人物的动作", true, 0, 2, 10, 10, null, StoryContextAuthorityStatus.EVIDENCE);
        assertThat(ChapterDiscussionPromptV9.generationMessages(List.of(rules, summary, author))).containsExactly(
                new LlmMessage(LlmRole.SYSTEM, rules.content()),
                new LlmMessage(LlmRole.ASSISTANT, summary.content()),
                new LlmMessage(LlmRole.USER, author.content()));
        assertThat(ChapterDiscussionPromptV12.generationMessages(List.of(rules, summary, author))).containsExactly(
                new LlmMessage(LlmRole.ASSISTANT, summary.content()),
                new LlmMessage(LlmRole.SYSTEM, rules.content()),
                new LlmMessage(LlmRole.USER, author.content()));
    }

    @Test
    void putsReaderTaskNextToCurrentInputWithoutSplittingPriorTurns() {
        var rule = new StoryContextItem(StoryContextSourceType.TASK_RULE, "task", null, null,
                "SYSTEM", "只读本轮", true, 0, 0, 10, 10, null, StoryContextAuthorityStatus.CONFIRMED);
        var question = new StoryContextItem(StoryContextSourceType.CONVERSATION_TURN, "q", null, null,
                "USER", "读起来有区别吗？", false, 0, 1, 10, 10, null, StoryContextAuthorityStatus.EVIDENCE);
        var answer = new StoryContextItem(StoryContextSourceType.CONVERSATION_TURN, "a", null, null,
                "ASSISTANT", "有区别。", false, 0, 2, 10, 10, null, StoryContextAuthorityStatus.CANDIDATE);
        var latest = new StoryContextItem(StoryContextSourceType.USER_INPUT, "latest", null, null,
                "USER", "我想让她听得真有兴致。", true, 0, 3, 10, 10, null, StoryContextAuthorityStatus.EVIDENCE);
        var items = List.of(rule, question, answer, latest);
        assertThat(ChapterDiscussionPromptV12.generationMessages(items)).containsExactly(
                new LlmMessage(LlmRole.USER, question.content()), new LlmMessage(LlmRole.ASSISTANT, answer.content()),
                new LlmMessage(LlmRole.SYSTEM, rule.content()), new LlmMessage(LlmRole.USER, latest.content()));
        assertThat(ChapterDiscussionPromptV9.generationMessages(items).get(0).content()).isEqualTo(rule.content());
    }

    @Test
    void keepsActionScopeAndDepthConsistent() {
        String compareDeep = compiler.compile(input(
                ReplyMode.COMPARE,
                ReplyDepth.DEEP,
                new ReplyScope("compare_candidates", "current_discussion", null,
                        "candidate_summaries", 1, false)));
        String exploreDeep = compiler.compile(input(
                ReplyMode.EXPLORE,
                ReplyDepth.DEEP,
                new ReplyScope("explore_direction", "current_focus", "主角的选择",
                        "changes_only", 1, false)));
        String exploreCandidates = compiler.compile(input(
                ReplyMode.EXPLORE,
                ReplyDepth.BALANCED,
                new ReplyScope("explore_direction", "current_discussion", null,
                        "discussion_expansion", 3, false)));

        assertThat(compareDeep)
                .contains("比较")
                .contains("本轮深入比较")
                .contains("对象数量按实际识别结果")
                .contains("标题", "说明", "取舍")
                .doesNotContain("schemaVersion", "single_choice", "questionId", "optionId", "allowCustom");
        assertThat(exploreDeep)
                .contains("沿作者当前想法继续讨论")
                .contains("主角的选择")
                .contains("本轮深入推演")
                .contains("不要自行补造作者未给出的机制、事件、证据、阶段或结局")
                .contains("触发条件、选择方式、先后顺序、强弱程度和可控性都保持未知")
                .contains("不用具体人物、事件或经历替作者补充例子")
                .contains("不推定其他人物知道什么或采取什么行动")
                .contains("不能借此补入新前提或新过程")
                .contains("把作者已经给出的事实视为封闭清单")
                .contains("输出只能复述清单项、连接清单项或标明清单缺口")
                .contains("不得给任何清单项新增性质、例子、人物行为、发生过程或额外后果")
                .contains("缺少依据的连接保持未知，不用‘可能’或‘可以’补齐")
                .contains("完成当前推演后直接结束")
                .contains("只分析已有代价形成的选择压力")
                .contains("不替作者给出具体选择或结局")
                .contains("不追加下一步建议、可继续讨论的角度、可选方向或不同结局")
                .doesNotContain("本轮提供两个", "本轮提供三个", "本轮提供四个", "本轮提供五个")
                .doesNotContain("因果压力", "因果落点", "一条连贯因果链", "尚未确认的候选");
        assertThat(exploreCandidates)
                .contains("本轮提供三个实质不同的方向")
                .doesNotContain("作者没有要求多个方向时")
                .doesNotContain("作者指定的焦点")
                .doesNotContain("JSON", "single_choice", "interaction", "立即选择");
    }

    @Test
    void protectsCorrectionClarificationComparisonAndSummaryBoundaries() {
        String correction = compiler.compile(input(
                ReplyMode.EXPLORE,
                ReplyDepth.BRIEF,
                new ReplyScope("explore_direction", "current_focus", null,
                        "fact_correction", 1, false)));
        String clarification = compiler.compile(input(
                ReplyMode.CLARIFY, ReplyDepth.BRIEF, scope(ReplyMode.CLARIFY)));
        String comparison = compiler.compile(input(
                ReplyMode.COMPARE,
                ReplyDepth.DEEP,
                new ReplyScope("compare_candidates", "current_discussion", null,
                        "candidate_summaries", 1, false)));
        String summary = compiler.compile(input(
                ReplyMode.CONVERGE, ReplyDepth.DEEP, scope(ReplyMode.CONVERGE)));

        assertThat(correction)
                .contains("只回复作者消息中更正后的事实")
                .contains("不追加确认语或其他说明")
                .doesNotContain("作者刚刚更正为")
                .doesNotContain("当前作品资料", "作者最新消息")
                .doesNotContain("沿作者当前想法继续讨论", "平衡回答", "深入推演", "助手此前的建议");
        assertThat(clarification)
                .contains("只澄清一个会明显改变回答的关键歧义")
                .contains("得到答案后下一轮再讨论怎么改")
                .contains("‘回复’结合对话简短说明无法确定的具体内容")
                .contains("需要作者回答的内容只写在‘问题’中")
                .contains("只确认这一歧义具体指向什么")
                .contains("只使用对话中已经出现的对象")
                .contains("不同时询问如何修改")
                .doesNotContain("必须逐字", "具体指的是哪一项？", "{\"回复\"")
                .doesNotContain("主要依据和直接影响", "schemaVersion", "open_question", "questionId", "allowCustom");
        assertThat(comparison)
                .contains("本轮只比较作者提出或要求的方向")
                .contains("分别说明各自的效果和代价，把选择留给作者")
                .contains("从作者最新消息和已有对话识别实际比较对象")
                .contains("永久、不可逆、否定和未知边界必须保持不变")
                .contains("不能为了比较引入恢复、例外或反转")
                .contains("不补造血统、市场、组织或能力效果")
                .contains("资料不足时明确说明取决于后续设定")
                .contains("不要用可能形成的血统、市场、组织、偏见、阶层规则或额外能力机制填满维度")
                .contains("比较正文、说明和取舍只能复述清单项、对照清单项或标明清单缺口")
                .contains("不得给任何清单项新增性质、例子、人物行为、心理反应、能力表现、交易规则、恢复条件或额外后果")
                .contains("缺少依据的维度明确写待定，不用‘可能’补齐")
                .contains("不能可靠识别时")
                .contains("标题", "说明", "取舍")
                .doesNotContain("{\"回复\"")
                .doesNotContain("content", "interaction", "options", "schemaVersion", "single_choice")
                .doesNotContain("二至两个");
        assertThat(summary)
                .contains("准确地复述作者要求总结的内容")
                .contains("以作者消息为准")
                .contains("保持原有的确定、待定或否定状态")
                .contains("保留当前上下文中每一项仍然有效的决定、候选、纠正、否定和待决内容")
                .contains("回复深度只控制压缩和说明程度，不得用来删减事项")
                .contains("多项内容用分行或分段保持清楚，不把项目首尾粘连在一起")
                .contains("先准确复述各项决定")
                .contains("共同产生的直接效果")
                .contains("事实名词只复用作者原话")
                .contains("只把作者已经说出的事项连起来")
                .contains("不补充作者未说出的背景、原因、证据或过程")
                .contains("不要把‘未知’改写成无法验证或缺少证据")
                .contains("不要引入叙述者、情节安排或验证方式")
                .contains("不解释缺少什么，也不推定人物如何理解")
                .contains("开头直接进入内容")
                .contains("本轮深入总结")
                .doesNotContain("原话依据", "明确采纳作为依据", "未新增事实", "边界说明")
                .doesNotContain("本轮深入推演")
                .doesNotContain("三个简短段落", "暂无作者明确", "占位语输出");
    }

    @Test
    void preservesCompleteCurrentPromptSnapshots() {
        String exploreBalanced = compiler.compile(input(
                ReplyMode.EXPLORE,
                ReplyDepth.BALANCED,
                new ReplyScope("explore_direction", "current_focus", "主角是否坦白",
                        "changes_only", 1, false)));
        String convergeDeep = compiler.compile(input(
                ReplyMode.CONVERGE,
                ReplyDepth.DEEP,
                new ReplyScope("converge_consensus", "current_discussion", null,
                        "confirmed_and_pending_summary", 1, false)));

        assertThat(exploreBalanced).isEqualTo(
                "使用自然、直接、容易理解的中文，回应作者当前提出的问题。"
                        + "本轮沿作者当前想法继续讨论；缺失信息会明显改变回答时再提问。"
                        + "本轮平衡回答，说明主要依据和直接影响，信息充分后收束。"
                        + "只沿当前回答方向展开，不在结尾追加多个可选分支。"
                        + "当前只处理本章中作者指定的焦点：主角是否坦白。"
                        + "结合当前作品资料理解问题，以作者最新消息为准。"
                        + "复述作者内容时，保留原有的否定和不确定措辞。");
        assertThat(convergeDeep).isEqualTo(
                "使用自然、直接、容易理解的中文，回应作者当前提出的问题。"
                        + "本轮直接、准确地复述作者要求总结的内容，以作者消息为准，保持原有的确定、待定或否定状态。"
                        + "作者没有明确缩小总结范围时，保留当前上下文中每一项仍然有效的决定、候选、纠正、否定和待决内容；"
                        + "回复深度只控制压缩和说明程度，不得用来删减事项。"
                        + "多项内容用分行或分段保持清楚，不把项目首尾粘连在一起。"
                        + "开头直接进入内容，不说明整理过程或是否新增事实。"
                        + "本轮深入总结，先准确复述各项决定，再说明它们共同产生的直接效果。"
                        + "事实名词只复用作者原话；关系说明只把作者已经说出的事项连起来，"
                        + "不补充作者未说出的背景、原因、证据或过程。"
                        + "不要把‘未知’改写成无法验证或缺少证据，也不要引入叙述者、情节安排或验证方式。"
                        + "共同效果只说明这些确定、未知和否定事项并置后，作者要求保留的状态如何继续成立；"
                        + "不解释缺少什么，也不推定人物如何理解。"
                        + "当前范围是本章正在讨论的问题。"
                        + "结合当前作品资料理解问题，以作者最新消息为准。"
                        + "复述作者内容时，保留原有的否定和不确定措辞。");
    }

    @Test
    void supportsKnownLegacySnapshotMappings() {
        ConversationReplyTaskInputV1 legacy = input(
                ReplyMode.DRAFT,
                ReplyDepth.DEEP,
                new ReplyScope("draft_prose", "chapter_draft", null,
                        "requested_draft", 1, true),
                "chapter-reply-policy-v3");

        assertThat(compiler.compile(legacy)).contains("正文草稿").contains("深入回复");
    }

    @Test
    void preservesVersionThreePromptForLegacyTasksWithoutChangingTheirSavedPolicy() {
        ConversationReplyTaskInputV1 legacy = input(
                ReplyMode.EXPLORE, ReplyDepth.BALANCED, scope(ReplyMode.EXPLORE),
                "chapter-reply-policy-v3");

        assertThat(compiler.compile(legacy))
                .contains("因果压力")
                .contains("一条连贯因果链");
    }

    @Test
    void preservesVersionFourPromptForTasksCreatedBeforeTheNewContract() {
        ConversationReplyTaskInputV1 versionFour = input(
                ReplyMode.CLARIFY, ReplyDepth.BALANCED, scope(ReplyMode.CLARIFY),
                "chapter-reply-policy-v4");

        assertThat(compiler.compile(versionFour))
                .contains("你是墨契的章节共创搭档")
                .contains("schemaVersion=1", "type=open_question", "questionId", "allowCustom=true");
    }

    @Test
    void preservesProseObjectApplicationBoundaryInVersionFivePrompt() {
        ResolvedReplyPolicy policy = new ResolvedReplyPolicy(
                ReplyMode.EXPLORE,
                ReplyDepth.BALANCED,
                scope(ReplyMode.EXPLORE),
                "message",
                DefaultReplyPolicyResolver.POLICY_VERSION,
                false,
                null,
                false,
                false,
                null);
        ConversationReplyTaskInputV1 input = ConversationReplyTaskInputV1.forProseObject(
                11L, 8L, policy, null, "candidate:18", 4, "frozen-hash", "冻结候选正文");

        assertThat(compiler.compile(input))
                .contains("当前是在正文工作区讨论一个已保存正文对象")
                .contains("不得宣称正文、候选或规划已经保存、应用或采纳")
                .doesNotContain("candidate:18", "frozen-hash", "冻结候选正文");
    }

    @Test
    void rejectsMissingOrUnknownMappings() {
        assertThatThrownBy(() -> compiler.compile(input(
                ReplyMode.EXPLORE,
                ReplyDepth.BALANCED,
                new ReplyScope("new_internal_intent", "current_discussion", null,
                        "discussion_expansion", 1, false))))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("primaryIntent");
        assertThatThrownBy(() -> compiler.compile(input(
                ReplyMode.EXPLORE,
                ReplyDepth.BALANCED,
                new ReplyScope("explore_direction", null, null,
                        "discussion_expansion", 1, false))))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("targetType");
        assertThatThrownBy(() -> compiler.compile(new ConversationReplyTaskInputV1(
                ConversationReplyTaskInputV1.SCHEMA_VERSION,
                11L,
                8L,
                ReplyMode.EXPLORE,
                null,
                scope(ReplyMode.EXPLORE),
                "system",
                DefaultReplyPolicyResolver.POLICY_VERSION,
                ConversationReplyTaskInputV1.AUTHORITY_VERSION,
                false,
                null,
                null,
                false,
                false,
                null,
                null,
                null,
                null,
                null))).isInstanceOf(IllegalStateException.class).hasMessageContaining("replyDepth");
        assertThatThrownBy(() -> compiler.compile(input(
                ReplyMode.COMPARE,
                ReplyDepth.BALANCED,
                new ReplyScope("compare_candidates", "current_discussion", null,
                        "candidate_summaries", 1, false),
                "chapter-reply-policy-v4")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("至少需要两个候选");
        assertThatThrownBy(() -> compiler.compile(input(
                ReplyMode.EXPLORE, ReplyDepth.BALANCED, scope(ReplyMode.EXPLORE),
                "chapter-reply-policy-v99")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("policyVersion");
    }

    private ConversationReplyTaskInputV1 input(ReplyMode mode, ReplyDepth depth, ReplyScope scope) {
        return input(mode, depth, scope, DefaultReplyPolicyResolver.POLICY_VERSION);
    }

    private ConversationReplyTaskInputV1 input(
            ReplyMode mode,
            ReplyDepth depth,
            ReplyScope scope,
            String policyVersion) {
        return new ConversationReplyTaskInputV1(
                ConversationReplyTaskInputV1.SCHEMA_VERSION,
                11L,
                8L,
                mode,
                depth,
                scope,
                "system",
                policyVersion,
                ConversationReplyTaskInputV1.AUTHORITY_VERSION,
                false,
                null,
                null,
                false,
                false,
                null,
                null,
                null,
                null,
                null);
    }

    private ReplyScope scope(ReplyMode mode) {
        return switch (mode) {
            case EXPLORE -> new ReplyScope(
                    "explore_direction", "current_discussion", null, "discussion_expansion", 1, false);
            case CLARIFY -> new ReplyScope(
                    "clarify_direction", "current_discussion", null, "question_only", 1, false);
            case COMPARE -> new ReplyScope(
                    "compare_candidates", "current_discussion", null, "candidate_summaries", 1, false);
            case CONVERGE -> new ReplyScope(
                    "converge_consensus", "current_discussion", null,
                    "confirmed_and_pending_summary", 1, false);
            case PLAN -> new ReplyScope(
                    "build_plan", "chapter_plan", null, "requested_plan", 1, true);
            case DRAFT -> new ReplyScope(
                    "write_draft", "chapter_prose", null, "requested_draft", 1, true);
        };
    }
}
