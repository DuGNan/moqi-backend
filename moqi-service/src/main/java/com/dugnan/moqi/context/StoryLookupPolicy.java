package com.dugnan.moqi.context;

import java.text.Normalizer;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * @author dgn
 * @date 2026-12-13
 * @description 判断是否值得为证据缺口额外请求模型；不决定事实真伪，也不跳过原有回复检查。
 */
final class StoryLookupPolicy {

    private static final Pattern SOURCE_LABEL = Pattern.compile(
            "^(?:【[^】]+】)?(?:(第\\d+章第\\d+版)(?:已确认设定|章节摘要|伏笔原句)?：)?");
    private static final Pattern RECHECK = Pattern.compile("重新查|再查|查证|核实|核对|找原文|查原文|查一下|记错|说错|不对吧");
    private static final Pattern CONTINUATION = Pattern.compile(
            "(?<!其)[他她它]|对方|两人|上次|上回|刚才|前面说|刚说|上一?轮|后来|之后|隔天|当初|具体是|"
                    + "(?:说的|提到的|指的|问的是)[那这]|^\\s*(?:那|这|再|还有|然后|当时|接着)");
    private static final Pattern SENTENCE = Pattern.compile(
            "[。！？；!?;\\n]+|[，,]\\s*(?=当时|当初|那时|此前|后来|之后|如今|现在|眼下)");
    private static final Pattern JUDGMENT = Pattern.compile("^(?:可以|不可以|不能|能|是的|不是|知道了?|不知道|对|不对)$");
    private static final Pattern EXPLANATION = Pattern.compile(
            "(?:为什么|(?:请)?(?:给我|给出|指出|标明|附上|给)(?:一个|一处|一条)?(?:前文|原文)?(?:依据|出处|原句|前文|原文))");
    private static final String REFERENCE = "(第\\d+章(?:第\\d+版)?)";
    private static final Pattern CITATION = Pattern.compile(
            "\\(?(?:这(?:些|两处)?(?:都)?|以上)?(?:是|出自|见|来自|依据是|出处是|引自)?" + REFERENCE
                    + "(?:(?:里|中)?(?:写(?:定|明)?的|的?(?:原句|原话|原文)))?\\)?");
    private static final Pattern REFERENCE_PREFIX = Pattern.compile(
            "^(?:到|在)?" + REFERENCE + "(?:里|中)?(?:写的是|写明|原文|原话|原句)?[，,：:]?");
    private static final Pattern QUOTES = Pattern.compile("[“”「」『』\"]");
    private static final Pattern QUOTED_TEXT = Pattern.compile("[“「『\"]([^”」』\"\\n]{2,})[”」』\"]");
    private static final Pattern CLAUSE = Pattern.compile("[，,。！？；：!?;:\\n]+");
    private static final int MIN_CLAUSE_LENGTH = 4;
    private static final Pattern QUESTION_TOPIC = Pattern.compile(
            "^[^，,：:]*?(?:多少|几成|哪里|何时|与否|在不在|有没有|的情况)(?:[，,]|(?=没|未|无法))");
    private static final Pattern UNCERTAIN = Pattern.compile(
            "(?:目前|现有|当前|所给)?的?(?:资料|材料|选段|原文|前文|正文|文中|书里)?"
                    + "(?:里|中)?(?:还|都|并)?(?:没(?:有)?(?:写明?|确认|交代|提到|说清)|未(?:知|提及|说明|交代)|"
                    + "(?:无法|不能|没法)(?:判断|确认|确定|推断)|不清楚)");
    private static final Pattern COMMA = Pattern.compile("[，,]");
    private static final Pattern UNRESOLVED = Pattern.compile(
            "(?:现在|之后|后来|原文|前文|正文)?(?:也|还|仍)?(?:(?:无法|没法|不能)(?:确认|判断|确定)|没有交代)"
                    + "(?!.*(?:但|却|其实|不过|只是|已经|[：:]))[^，,]+");
    private static final Pattern OPEN_QUESTION = Pattern.compile(
            "(?:之后|后来|现在)?(?:有没有|是否)[^，,：:]+(?:没有交代|没写明|未知|无法确认)");
    private static final Pattern LIMITATION = Pattern.compile("^从(?:当前|现有|已有)(?:内容|资料|选段)(?:来看|看)?[，,]");
    private static final Pattern KNOWN_DETAIL = Pattern.compile(
            "(?:只有|只知道|只能确定到?)(?:当时|当初|那时)?那?(.+?)(?:这个数量|这个数)?");
    private static final Pattern ANSWER_FIELD = Pattern.compile("(.+?)(?:就是|是|只有)(.+?)(?:这(?:一)?句(?:话)?)?");
    private static final Pattern NEW_TIME = Pattern.compile("后来|之后|如今|现在|眼下|当前|目前|此后");
    private static final Pattern RETELLING = Pattern.compile("^(?:当时|当初|那时)|的是|是");
    private static final Pattern PARTICLES = Pattern.compile("[上下过着了]?的");

    private StoryLookupPolicy() {
    }

    /** 前一轮可帮助理解追问，不能凭一处重名把已换话题的助手建议送给查证模型。 */
    static boolean refersToExchange(String latest, String author, String reply) {
        return CONTINUATION.matcher(latest).find() || covered(latest, "", List.of(author, reply));
    }

    static boolean additionalLead(String question) {
        return RECHECK.matcher(question).find() || SENTENCE.splitAsStream(question).map(String::strip)
                .filter(part -> !part.isEmpty() && !EXPLANATION.matcher(part).matches()).limit(2).count() == 2;
    }

    static boolean needsLookup(String author, String precedingAuthor, String draft, List<String> evidence) {
        if (draft == null && RECHECK.matcher(author).find()) {
            return true;
        }
        List<String> sources = evidence.stream().map(StoryLookupPolicy::sourceText).toList();
        // 一件事有出处不代表另一件事或另一个时点也有。候选的事实须由材料独立支持。
        String text = draft == null ? author : QUOTES.matcher(normalize(draft)).replaceAll("");
        List<String> parts = SENTENCE.splitAsStream(text).map(String::strip)
                .filter(part -> !part.isEmpty()).toList();
        if (draft == null) {
            // 单独追问出处时仍要查。与事实问题一起提出的格式要求，不再单独算一件事。
            boolean hasQuestion = parts.stream().anyMatch(part -> !EXPLANATION.matcher(part).matches());
            return parts.stream().filter(part -> !hasQuestion || !EXPLANATION.matcher(part).matches())
                    .anyMatch(part -> !covered(part, precedingAuthor, sources));
        }
        if (parts.stream().flatMap(COMMA::splitAsStream).map(String::strip)
                .anyMatch(part -> missingReference(part, evidence))) {
            return true;
        }
        List<String> quoted = quotedSources(draft, text, sources);
        return parts.stream().filter(part -> !isNonClaim(part))
                .map(part -> REFERENCE_PREFIX.matcher(part).replaceFirst(""))
                .anyMatch(part -> !coveredPart(part, sources, quoted, author));
    }

    private static boolean coveredPart(String part, List<String> sources, List<String> quoted, String author) {
        // 引文和新断言可能由逗号相连，不能用前半句的两个匹配词替后半句免查。
        String plain = PARTICLES.matcher(part).replaceAll("");
        boolean checkEachClause = COMMA.matcher(part).find() && quoted.stream().anyMatch(plain::contains);
        if (!checkEachClause && covered(part, "", sources)) {
            return true;
        }
        return COMMA.splitAsStream(part).map(String::strip).allMatch(clause -> isNonClaim(clause)
                || quoted.stream().anyMatch(quote -> repeatsQuote(clause, quote, author))
                || checkEachClause && covered(clause, "", sources));
    }

    /** 单独标注来源也要核对可见章节和版次。正文中碰巧提到别章，不能代替来源标签。 */
    private static boolean missingReference(String part, List<String> evidence) {
        var citation = CITATION.matcher(part);
        var prefix = REFERENCE_PREFIX.matcher(part);
        boolean standalone = citation.matches();
        if (!standalone && !prefix.find()) {
            return false;
        }
        String reference = standalone ? citation.group(1) : prefix.group(1);
        return evidence.stream().noneMatch(source -> {
            var label = SOURCE_LABEL.matcher(source);
            return label.lookingAt() && label.group(1) != null && label.group(1).startsWith(reference);
        });
    }

    private static List<String> quotedSources(String draft, String text, List<String> sources) {
        // 引用整句时允许省去相邻的状语或改用逗号连接。短回复需有引号且在可见资料中逐字出现。
        var excerpts = QUOTED_TEXT.matcher(draft).results().map(match -> normalize(match.group(1)))
                .filter(literal -> sources.stream().anyMatch(source -> source.contains(literal)));
        var clauses = sources.stream().map(source -> QUOTES.matcher(source).replaceAll(""))
                .flatMap(source -> quotedClauses(source, text));
        return Stream.concat(clauses, excerpts).distinct()
                .map(source -> PARTICLES.matcher(source).replaceAll("")).filter(s -> !s.isBlank()).toList();
    }

    private static Stream<String> quotedClauses(String source, String text) {
        boolean whole = text.contains(source);
        return CLAUSE.splitAsStream(source).map(String::strip)
                .filter(clause -> whole || clause.length() >= MIN_CLAUSE_LENGTH && text.contains(clause));
    }

    /** 对照实际引用过的片段，不能把邻句中未引过的内容算进来。 */
    private static boolean repeatsQuote(String clause, String quote, String author) {
        return repeatsDetail(clause, quote, author)
                || RETELLING.splitAsStream(clause).filter(piece -> !piece.isBlank())
                        .allMatch(piece -> quote.contains(PARTICLES.matcher(piece).replaceAll("")));
    }

    private static boolean repeatsDetail(String clause, String quote, String author) {
        var known = KNOWN_DETAIL.matcher(clause);
        if (known.matches() && quote.contains(known.group(1))) {
            return true;
        }
        var field = ANSWER_FIELD.matcher(clause);
        // 提问中出现过的时点并非引文中已经给出的字段，不能把起初的数值挪到后来。
        return field.matches() && !NEW_TIME.matcher(field.group(1)).find()
                && author.contains(field.group(1)) && quote.contains(field.group(2));
    }

    private static boolean isNonClaim(String part) {
        if (JUDGMENT.matcher(part).matches() || CITATION.matcher(part).matches()) {
            return true;
        }
        String statement = QUESTION_TOPIC.matcher(LIMITATION.matcher(part).replaceFirst("")).replaceFirst("");
        return !statement.isBlank() && COMMA.splitAsStream(statement).map(String::strip)
                .allMatch(clause -> UNCERTAIN.matcher(clause).matches() || UNRESOLVED.matcher(clause).matches()
                        || OPEN_QUESTION.matcher(clause).matches());
    }

    private static String sourceText(String content) {
        return normalize(SOURCE_LABEL.matcher(content).replaceFirst(""));
    }

    private static String normalize(String text) {
        return Normalizer.normalize(text, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
    }

    private static boolean covered(String target, String precedingAuthor, List<String> sources) {
        List<String> terms = PublishedPassageRetriever.terms(target);
        if (terms.isEmpty()) {
            return true;
        }
        List<String> context = PublishedPassageRetriever.terms(precedingAuthor);
        for (String source : sources) {
            for (String term : terms) {
                int start = source.indexOf(term);
                if (start < 0) {
                    continue;
                }
                // 至少一处来自本轮，另一处可以是上一轮作者给出的指代对象。单个人名不足以免查。
                String remainder = source.substring(0, start) + "\n" + source.substring(start + term.length());
                if (anotherMatch(terms, term, remainder) || anotherMatch(context, term, remainder)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean anotherMatch(List<String> terms, String first, String remainder) {
        return terms.stream().anyMatch(term -> !first.contains(term) && remainder.contains(term));
    }
}
