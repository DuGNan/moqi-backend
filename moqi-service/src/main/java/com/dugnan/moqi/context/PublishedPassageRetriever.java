package com.dugnan.moqi.context;

import java.text.Normalizer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import com.dugnan.moqi.common.api.ErrorCode;
import com.dugnan.moqi.common.exception.BusinessException;
import com.dugnan.moqi.context.PublishedPassageRecall.Continuity;
import com.dugnan.moqi.context.PublishedPassageRecall.Cue;
import com.dugnan.moqi.context.PublishedPassageRecall.Match;
import com.dugnan.moqi.context.PublishedPassageRecall.Passage;
import com.dugnan.moqi.llm.LlmCallContext;
import com.dugnan.moqi.release.mapper.PublishedPassageMapper;
import com.dugnan.moqi.release.mapper.PublishedPassageMapper.Anchor;
import com.dugnan.moqi.release.mapper.PublishedPassageMapper.Hit;
import com.dugnan.moqi.release.mapper.StoryToolMapper.Scope;

/**
 * @author dgn
 * @date 2026-12-10
 * @description 把创作任务转换为有界的词组查询，返回当前故事时点生效的已发布正文。
 */
@Service
public class PublishedPassageRetriever {

    private static final int QUERY_CODEPOINT_LIMIT = 512;
    private static final int TERM_LIMIT = 160;
    private static final int WORD_LIMIT = 32;
    private static final int TOP_LIMIT = 5;
    private static final int CANDIDATE_POOL_LIMIT = 20;
    private static final int CAST_LIMIT = 3;
    private static final int CUE_LIMIT = 24;
    private static final int INFERRED_SUPPORT = 2;
    private static final int NAME_LENGTH = 4;
    private static final Pattern NAME = Pattern.compile("[\\p{L}\\p{M}·]{2,32}");
    private static final Pattern PERSONAL_REFERENCE = Pattern.compile("(?<![其吉])他|她|两人|二人|双方|对方|彼此");
    private static final Pattern SUBJECT = Pattern.compile(
            "([\\p{IsHan}]{2,4}?)(?=开口|回答|点头|摇头|转身|说|问|答|喊|叫|请|把|将|给|向|推|走)");
    private static final Set<String> ANONYMOUS = Set.of("他们", "她们", "两人", "二人", "对方", "双方",
            "自己", "大家", "有人", "众人", "主角", "主人公", "角色", "人物", "未标注", "未知", "不详");
    private static final Pattern WORD = Pattern.compile("\\p{IsHan}+|[\\p{L}\\p{N}&&[^\\p{IsHan}]]+");
    private static final Set<String> STOP = Set.of("什么", "怎么", "如何", "哪个", "哪些", "这个", "那个",
            "的话", "的是", "的是谁", "已经", "没有", "可以", "是否", "前文", "后面", "目前", "这里",
            "给我", "作者", "写出", "一章", "根据", "说明", "一下", "一下子", "给出", "一个");
    private static final String STRATEGY = "release-passage-lexical-v1";

    private final PublishedPassageMapper mapper;
    private final ObjectMapper json;

    private final SemanticPassageIndex semanticIndex;

    public PublishedPassageRetriever(PublishedPassageMapper mapper, ObjectMapper json) {
        this(mapper, json, SemanticPassageIndex.noop());
    }

    @Autowired
    public PublishedPassageRetriever(PublishedPassageMapper mapper, ObjectMapper json, SemanticPassageIndex index) {
        this.semanticIndex = index;
        this.mapper = mapper;
        this.json = json;
    }

    public PublishedPassageRecall retrieve(long workId, int chapterNo, String input) {
        return retrieve(workId, chapterNo, input, List.of(), null, false);
    }

    /** 复用词组和重排策略。工具查询必须携带原始发布，不能触发任何前台或后台索引补建。 */
    public List<Passage> lookup(Scope scope, String query, LlmCallContext context, Duration timeout) {
        List<String> words = terms(query);
        List<Passage> lexical = new ArrayList<>();
        if (!words.isEmpty()) {
            List<Hit> hits = mapper.searchFrozen(scope.workId(), scope.maxChapterNo(), scope.releaseId(),
                    json(words), expression(words), CANDIDATE_POOL_LIMIT);
            for (Hit hit : hits) {
                lexical.add(passage(lexical.size() + 1, hit.score(), hit));
            }
        }
        var semantic = semanticIndex.searchExisting(scope, query, context, timeout);
        if (semantic.active() && Long.valueOf(scope.releaseId()).equals(semantic.releaseId())) {
            return new PassageRankFusion().rank(lexical, semantic.candidates(), List.of());
        }
        return lexical.stream().limit(TOP_LIMIT).toList();
    }

    public PublishedPassageRecall retrieveForGeneration(long workId, int chapterNo, String input,
            List<String> participants, String previousEnding) {
        return retrieve(workId, chapterNo, input, participants, endingTail(previousEnding), true);
    }

    private PublishedPassageRecall retrieve(long workId, int chapterNo, String input, List<String> participants,
            String ending, boolean generation) {
        String query = bounded(input == null ? "" : input.strip());
        List<String> words = terms(query);
        List<Passage> lexical = new ArrayList<>();
        if (!words.isEmpty()) {
            for (Hit hit : mapper.searchTop(workId, chapterNo, json(words), expression(words), CANDIDATE_POOL_LIMIT)) {
                lexical.add(passage(lexical.size() + 1, hit.score(), hit));
            }
        }
        var direct = new PublishedPassageRecall(STRATEGY, query, lexical.stream().limit(TOP_LIMIT).toList());
        if (query.isBlank()) {
            return direct;
        }
        List<String> participantsInScene = participants.stream().filter(this::eligibleName).distinct().toList();
        List<Anchor> anchors = generation ? verifiedAnchors(workId, chapterNo, direct, ending, participantsInScene)
                : List.of();
        List<String> names = anchors.stream().map(Anchor::term).toList();
        boolean enhance = !names.isEmpty()
                && (PERSONAL_REFERENCE.matcher(query).find() || names.stream().noneMatch(query::contains));
        String semanticQuery = enhance ? String.join(" ", names) + "\n" + query : query;
        var semantic = semanticIndex.search(workId, chapterNo, semanticQuery);
        String basis = participantsInScene.isEmpty() ? "previous_ending_recurring_subjects" : "scene_participants";
        if (sameRelease(workId, semantic, anchors, lexical)) {
            return hybrid(workId, chapterNo, query, lexical, semantic, names, anchors, ending, basis);
        }
        return lexicalFallback(workId, chapterNo, direct, names, anchors, ending, basis);
    }

    private boolean sameRelease(long workId, SemanticPassageIndex.Result semantic, List<Anchor> anchors,
            List<Passage> lexical) {
        if (!semantic.active() || semantic.releaseId() == null) {
            return false;
        }
        long release = semantic.releaseId();
        boolean anchorMatches = anchors.isEmpty() || anchors.get(0).releaseId() == release;
        return anchorMatches && semantic.releaseId().equals(mapper.visibleReleaseId(workId))
                && lexical.stream().allMatch(hit -> hit.releaseId() == release);
    }

    private PublishedPassageRecall lexicalFallback(long workId, int chapterNo, PublishedPassageRecall direct,
            List<String> names, List<Anchor> anchors, String ending, String basis) {
        int slots = TOP_LIMIT - direct.top5().size();
        if (anchors.isEmpty() || slots == 0) {
            return direct;
        }
        List<String> directTexts = direct.top5().stream().map(Passage::text).toList();
        var extra = mapper.continuity(workId, chapterNo - 1, anchors.get(0).releaseId(), json(names),
                expression(names), ending, json(directTexts), slots);
        if (extra.isEmpty()) {
            return direct;
        }
        List<Passage> ranked = new ArrayList<>(direct.top5());
        List<Match> matches = new ArrayList<>();
        for (Hit hit : extra) {
            List<String> matched = names.stream().filter(hit.text()::contains).toList();
            Passage passage = passage(ranked.size() + 1, matched.size(), hit);
            ranked.add(passage);
            matches.add(new Match(passage.rank(), passage.sourceId(), matched));
        }
        var continuity = new Continuity(basis, directTexts.size(), anchors.stream()
                .map(anchor -> new Cue(anchor.term(), anchor.chapters())).toList(), matches);
        return new PublishedPassageRecall("release-passage-lexical-continuity-v2", direct.query(), ranked, continuity);
    }

    private List<Anchor> verifiedAnchors(long workId, int chapterNo, PublishedPassageRecall direct, String ending,
            List<String> names) {
        boolean infer = names.isEmpty();
        boolean missingSubject = infer && !PERSONAL_REFERENCE.matcher(direct.query()).find();
        if (chapterNo <= 1 || direct.query().isBlank() || names.size() > CAST_LIMIT || missingSubject) {
            return List.of();
        }
        List<String> cues = infer ? inferredCues(ending) : names;
        if (cues.isEmpty()) {
            return List.of();
        }
        List<Anchor> anchors = distinctAnchors(mapper.anchors(workId, chapterNo - 1, json(cues), expression(cues),
                infer ? INFERRED_SUPPORT : 1, ending));
        if (anchors.isEmpty() || anchors.size() > CAST_LIMIT
                || direct.top5().stream().anyMatch(hit -> hit.releaseId() != anchors.get(0).releaseId())) {
            return List.of();
        }
        return anchors;
    }

    private PublishedPassageRecall hybrid(long workId, int chapterNo, String query, List<Passage> lexical,
            SemanticPassageIndex.Result semantic, List<String> names, List<Anchor> anchors, String ending,
            String basis) {
        long release = semantic.releaseId();
        List<Passage> history = anchors.isEmpty() ? List.of() : mapper.continuity(workId, chapterNo - 1,
                release, json(names), expression(names), ending, "[]", CANDIDATE_POOL_LIMIT).stream()
                .map(hit -> passage(0, Long.bitCount(hit.score()), hit)).toList();
        var top = new PassageRankFusion().rank(lexical, semantic.candidates(), history);
        List<Match> matches = top.stream().filter(hit -> hit.channels().continuityRank() != null)
                .map(hit -> new Match(hit.rank(), hit.sourceId(), names.stream().filter(hit.text()::contains).toList()))
                .toList();
        Continuity continuity = anchors.isEmpty() ? null : new Continuity(basis, lexical.size(),
                anchors.stream().map(a -> new Cue(a.term(), a.chapters())).toList(), matches);
        String strategy = history.isEmpty() ? "release-passage-hybrid-rrf-v1" : "release-passage-hybrid-continuity-rrf-v1";
        return new PublishedPassageRecall(strategy, query, top, continuity, semantic.summary());
    }

    private List<String> inferredCues(String ending) {
        Matcher subjects = SUBJECT.matcher(ending);
        Set<String> cues = new LinkedHashSet<>();
        while (subjects.find() && cues.size() < CUE_LIMIT) {
            String subject = subjects.group(1);
            int length = subject.codePointCount(0, subject.length());
            for (int n = 2; n <= Math.min(NAME_LENGTH, length) && cues.size() < CUE_LIMIT; n++) {
                String candidate = subject.substring(subject.offsetByCodePoints(subject.length(), -n));
                if (eligibleName(candidate)) {
                    cues.add(candidate);
                }
            }
        }
        return List.copyOf(cues);
    }

    private boolean eligibleName(String value) {
        return value != null && NAME.matcher(value).matches() && !ANONYMOUS.contains(value) && !STOP.contains(value);
    }

    private List<Anchor> distinctAnchors(List<Anchor> candidates) {
        List<Anchor> anchors = new ArrayList<>();
        for (Anchor candidate : candidates) {
            boolean sameMention = anchors.stream().anyMatch(other -> other.term().endsWith(candidate.term())
                    || candidate.term().endsWith(other.term()));
            if (!sameMention) {
                anchors.add(candidate);
            }
        }
        return anchors;
    }

    private String endingTail(String value) {
        if (value == null) {
            return "";
        }
        int size = value.codePointCount(0, value.length());
        return size <= QUERY_CODEPOINT_LIMIT ? value
                : value.substring(value.offsetByCodePoints(value.length(), -QUERY_CODEPOINT_LIMIT));
    }

    private String expression(List<String> terms) {
        return terms.stream().map(term -> "\"" + term + "\"").collect(Collectors.joining(" "));
    }

    private Passage passage(int rank, int score, Hit hit) {
        return new Passage(rank, score, hit.releaseId(), hit.workId(), hit.chapterId(), hit.chapterNo(),
                hit.revisionId(), hit.revisionNo(), hit.startOffset(), hit.endOffset(), hit.text());
    }

    private String bounded(String input) {
        if (input.codePointCount(0, input.length()) <= QUERY_CODEPOINT_LIMIT) {
            return input;
        }
        return input.substring(0, input.offsetByCodePoints(0, QUERY_CODEPOINT_LIMIT));
    }

    static List<String> terms(String query) {
        String normalized = Normalizer.normalize(query, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
        Matcher words = WORD.matcher(normalized);
        Set<String> terms = new LinkedHashSet<>();
        while (words.find() && terms.size() < TERM_LIMIT) {
            String word = words.group();
            int[] points = word.codePoints().toArray();
            if (Character.UnicodeScript.of(points[0]) == Character.UnicodeScript.HAN) {
                for (int i = 0; i + 1 < points.length && terms.size() < TERM_LIMIT; i++) {
                    addTerm(terms, new String(points, i, 2));
                    if (i + 2 < points.length && terms.size() < TERM_LIMIT) {
                        addTerm(terms, new String(points, i, 3));
                    }
                }
            } else if (points.length >= 2 && points.length <= WORD_LIMIT) {
                addTerm(terms, word);
            }
        }
        return List.copyOf(terms);
    }

    private static void addTerm(Set<String> terms, String term) {
        if (!STOP.contains(term)) {
            terms.add(term);
        }
    }

    private String json(List<String> terms) {
        try {
            return json.writeValueAsString(terms);
        } catch (JsonProcessingException e) {
            throw new BusinessException(ErrorCode.INTERNAL_ERROR, "正文检索词序列化失败", e);
        }
    }
}
