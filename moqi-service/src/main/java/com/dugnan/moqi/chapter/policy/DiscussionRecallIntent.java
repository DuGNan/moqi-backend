package com.dugnan.moqi.chapter.policy;

import java.util.regex.Pattern;

/**
 * @author dgn
 * @date 2026-12-13
 * @description 区分作者回顾聊天、同时核对正文和普通共创，避免把作品里的问话当成作者的要求。
 */
enum DiscussionRecallIntent {
    /** 常规讨论、读感或新任务。 */
    NONE,
    /** 只查此前的发言。 */
    CHAT,
    /** 还要核对作品原文。 */
    WITH_STORY;

    private static final Pattern QUOTED = Pattern.compile("“[^“”]*+”|「[^「」]*+」|『[^『』]*+』|‘[^‘’]*+’|\"[^\"]*+\"");
    private static final String START = "(?:^|[，,。？?！!：:；;\\s]|是|哪些|说一下|把|"
            + "(?:回顾|梳理|记得|说说|回想|回忆|核对|查查?|找出?|列出?)(?:一下)?)";
    private static final String BOTH = "(?:我们俩?|咱们|咱俩|我俩)";
    private static final String PARTICIPANT = "(?:" + BOTH + "|你|我)";
    private static final String WHEN = "(?:之前|此前|先前|刚才|前面|上一?轮|上次|上回|当时|当初|最初|那次|以前)";
    private static final String TOPIC = "(?:(?:对(?![他她])|关于|就|在)[^。！？?，,\\n]{1,24})?";
    private static final String TALK = "(?:讨论|聊|谈|提议|提出|提到|提|建议|说|定|商量|决定|选)";
    private static final String HOW = "怎么(?:说|聊|讨论|商量|决定|定|选)";
    /**
     * “我们”“咱俩”可以接在话题之后，其余人称要有起点，避免截取角色名之后的“上次”。
     */
    private static final Pattern HISTORY = Pattern.compile("(?:" + START
            + "(?:" + WHEN + PARTICIPANT + "?|[你我]" + WHEN + ")|" + BOTH + WHEN + "?)"
            + "(?:一起|只|也|曾经|都|有没有|是不是|给[你我])?" + TOPIC
            + "(?:" + TALK + "(?:过|了|的)|提议|提出|聊到|是?" + HOW + "的|"
            + "给[你我]?的[^。！？?，,\\n]{0,12}(?:建议|方案|点子|想法))");
    private static final Pattern PERSONAL = Pattern.compile(START + PARTICIPANT + "(?:有没有|是不是)?" + TALK + "过");
    private static final Pattern RECALL = Pattern.compile(
            "哪些|哪几|(?<!为)什么|谁|哪个|哪一|回顾|梳理|回想|记得|区分|原话|有没有|是不是|找(?:出|一下)|列(?:出|一下)|" + HOW
                    + "|还是[^，,。！？?\\n]{1,32}[?？]|[过了][^，,。！？?\\n]{0,48}吗[?？。\\s]*$");
    private static final String PROPOSAL_VERB = "(?:提(?:出|议)?|建议|说|想到|想出)";
    private static final String SPEAKER_VERB = "(?:" + PROPOSAL_VERB + "|想|出(?=的))";
    private static final String FIRST = "(?:先|最先|最早)";
    private static final String CHOICE = "(?:你还是我|我还是你)";
    /**
     * 两个说话人必须不同，且第二人仍在回答归属问题。避免把“还是你来写”当成追问。
     */
    private static final Pattern SPEAKER_CHOICE = Pattern.compile(
            "([你我])" + FIRST + "?" + SPEAKER_VERB + "(?:过|的(?:主意)?|了[^，,。！？?\\n]{0,32})[，,\\s]*还是(?!\\1)[你我]"
                    + "(?=" + FIRST + "?" + SPEAKER_VERB + "|[呢吗？?。]|$)|"
                    + "是[你我]" + FIRST + "?(?:想|出|" + PROPOSAL_VERB + "[^，,。！？?\\n]{0,32})的吗[？?。\\s]*$|"
                    + "谁" + FIRST + SPEAKER_VERB + "的[，,？?\\s]*(?:是)?" + CHOICE + "|"
                    + CHOICE + FIRST + "?" + SPEAKER_VERB + "|" + BOTH + "谁" + FIRST + SPEAKER_VERB);
    private static final Pattern NEW_TASK = Pattern.compile(
            "再(?:想|给|提|补|写|编|设计)|新(?:想|方案|解释)|继续|往下|推演|扩写|改写|续写");
    /**
     * 只从任务识别中排除被作者禁止的动作，转折后的要求仍需执行。
     */
    private static final Pattern NEGATED_FOLLOW_UP = Pattern.compile(
            "(?:不要|不用|不需要|无需|不必|(?<![告分区])别)(?:你|再|帮我|给我|去|额外|另外){0,4}"
                    + "(?:继续(?:往下)?(?:写|扩写|改写|续写)?|往下写|想|写|补充?|提供|提出?|给出?|编|设计|推演|扩写|改写|续写|"
                    + "比较|对比|分析|评价|打分|评分|(?=新))(?:新的?(?:方案|解释|想法))?");
    private static final Pattern ANALYSIS = Pattern.compile(
            "(?:比较|对比)(?:一下|下|两|这|各|它|方案)|"
                    + "(?:请|帮我|再|做个|分别)(?:比较|对比|分析|评价)|打分|评分|优缺点|优劣|利弊");
    private static final Pattern NEW_JUDGMENT = Pattern.compile(
            "更(?:好|合适|自然)|你觉得|怎么看|怎么改|(?<!原文)(?<!正文)怎么写(?!的)|"
                    + "帮我(?:选|挑|写|润色)|怎么(?:选|处理)(?!的)|像台词|你(?:会|想|建议)选|评价一下|分析一下|"
                    + "(?:可行|合适|合理|自然|能用|成立|有问题)吗|好不好|有什么建议|接下来|要不要|需不需要");
    /**
     * 借上次讨论指明人物、另查作品事实时，需要正常补查和作答。
     */
    private static final Pattern CHARACTER_LOOKUP = Pattern.compile(
            "(?:查找?|核实|寻找|确认)(?:一下|一查)?[^。！？?，,\\n]{0,20}(?:身份|身世|来历|人物关系)");
    private static final Pattern STORY_RECORD = Pattern.compile(
            "正文|原文|写定|写过|写进|写了|已写|写明|前文|第.{1,6}章|书里|书中|小说|故事里|故事中|"
                    + "引文|出处|后来发生|实际写|(?:主角|角色)(?:自己)?说");
    private static final Pattern KNOWLEDGE = Pattern.compile(
            "设定表|人物设定|角色设定|人物卡|设定卡|摘要|关键事件|伏笔(?:原句|记录|清单)|(?:查|核对|对照|回收).*伏笔|伏笔.*回收");
    private static final Pattern MOTIVE = Pattern.compile(
            "动机|理由|原因|缘由|用意|来意|意图|目的(?!地)|出于什么|图什么|为什么|为何|为啥|为了什么");
    private static final Pattern FIRST_QUOTE_ONLY = Pattern.compile(
            "(?<![不非])只(?:要|引用?|摘录|列出|贴出|给我|看)(?:最早|最初|最先|第一次?)"
                    + "(?:提出?[^。！？，,?\\n]{0,12}的|说的|的)?那?一?(?:句(?:话|原话)?|条(?:发言)?|原话)[。！？?\\s]*$");

    static boolean asksForNewWriting(String question) {
        return NEW_TASK.matcher(NEGATED_FOLLOW_UP.matcher(question).replaceAll(" ")).find();
    }

    static boolean asksForKnowledge(String message) {
        return message != null && KNOWLEDGE.matcher(withoutQuotes(message)).find();
    }

    static boolean asksForProse(String message) {
        return message != null && STORY_RECORD.matcher(withoutQuotes(message)).find();
    }

    static boolean asksAboutMotive(String message) {
        return message != null && MOTIVE.matcher(withoutQuotes(message)).find();
    }

    static boolean onlyRequestsFirstQuote(String message) {
        return message != null && FIRST_QUOTE_ONLY.matcher(withoutQuotes(message)).find();
    }

    private static String withoutQuotes(String message) {
        // 仅在识别任务时略过引语，发送给模型的问题和历史原话均保持原样。
        return QUOTED.matcher(message).replaceAll(" ");
    }

    static DiscussionRecallIntent detect(String message) {
        if (message == null) {
            return NONE;
        }
        String question = withoutQuotes(message);
        String requested = NEGATED_FOLLOW_UP.matcher(question).replaceAll(" ");
        if (NEW_TASK.matcher(requested).find() || NEW_JUDGMENT.matcher(requested).find()
                || ANALYSIS.matcher(requested).find() || CHARACTER_LOOKUP.matcher(requested).find()) {
            return NONE;
        }
        boolean past = HISTORY.matcher(question).find() || PERSONAL.matcher(question).find();
        boolean historicalQuestion = past && RECALL.matcher(question).find();
        if (!historicalQuestion && !SPEAKER_CHOICE.matcher(question).find()) {
            return NONE;
        }
        return STORY_RECORD.matcher(question).find() || KNOWLEDGE.matcher(question).find() ? WITH_STORY : CHAT;
    }
}
