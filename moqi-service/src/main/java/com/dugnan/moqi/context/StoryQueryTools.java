package com.dugnan.moqi.context;

import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;

import com.dugnan.moqi.context.PublishedPassageRecall.Passage;
import com.dugnan.moqi.context.StoryToolJournal.Evidence;
import com.dugnan.moqi.context.StoryToolJournal.Step;
import com.dugnan.moqi.llm.LlmCallContext;
import com.dugnan.moqi.llm.LlmTool;
import com.dugnan.moqi.llm.LlmToolCall;
import com.dugnan.moqi.release.mapper.StoryToolMapper;
import com.dugnan.moqi.release.mapper.StoryToolMapper.Scope;
import com.dugnan.moqi.release.mapper.StoryToolMapper.Source;

/**
 * @author dgn
 * @date 2026-12-13
 * @description 校验模型提出的查询条件，唯一的作用域来自服务端已绑定的故事快照。
 */
@Service
public class StoryQueryTools {

    static final String SEARCH = "search_published_passages";
    static final String CARD = "get_entity_card";
    static final String SUMMARY = "get_chapter_summary";
    static final String OPEN = "list_open_foreshadowings";
    private static final int QUERY_LIMIT = 96;
    private static final int NAME_LIMIT = 48;
    private static final String DENIED = "此查询不可用，请仅依据已提供的资料。";
    static final List<LlmTool> DEFINITIONS = List.of(
            new LlmTool(SEARCH, "查已发布正文。用空格分开人名、动作和关系的近义词，避免只用待核实的结论作检索词。",
                    schema("query", Map.of("type", "string", "maxLength", QUERY_LIMIT))),
            new LlmTool(CARD, "按姓名或别名查有出处的已确认设定。",
                    schema("name", Map.of("type", "string", "maxLength", NAME_LIMIT))),
            new LlmTool(SUMMARY, "查指定章节的已确认摘要，摘要不能充当逐字引文。",
                    schema("chapter", Map.of("type", "integer", "minimum", 1))),
            new LlmTool(OPEN, "查仍待回收的伏笔原句。",
                    Map.of("type", "object", "properties", Map.of(), "additionalProperties", false)));

    private final StoryToolMapper sources;
    private final PublishedPassageRetriever passages;
    private final ObjectReader reader;

    public StoryQueryTools(StoryToolMapper sources, PublishedPassageRetriever passages, ObjectMapper json) {
        this.sources = sources;
        this.passages = passages;
        this.reader = json.readerFor(JsonNode.class).with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
                .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    }

    private static Map<String, Object> schema(String field, Map<String, Object> specification) {
        return Map.of("type", "object", "properties", Map.of(field, specification), "required", List.of(field),
                "additionalProperties", false);
    }

    Step run(Scope scope, LlmToolCall call, LlmCallContext context, Duration timeout) {
        try {
            JsonNode fields = reader.readValue(call.arguments());
            if (!valid(call.name(), fields, scope.maxChapterNo())) {
                return rejected(call, "denied");
            }
            if (!scope.equals(sources.current(scope.workId(), scope.chapterId()))) {
                return rejected(call, "stale");
            }
            List<Evidence> result = query(scope, call.name(), fields, context, timeout);
            if (!scope.equals(sources.current(scope.workId(), scope.chapterId()))) {
                return rejected(call, "stale");
            }
            String content = result.isEmpty() ? "未找到充分匹配的资料，不能据此否定原文。可换用描述事实的日常用语。"
                    : result.stream().map(Evidence::text).collect(Collectors.joining("\n"));
            return new Step(call.id(), call.name(), call.arguments(), result.isEmpty() ? Step.EMPTY : Step.FOUND,
                    content, result);
        } catch (JsonProcessingException exception) {
            return rejected(call, "malformed");
        } catch (DataAccessException exception) {
            return rejected(call, "unavailable");
        }
    }

    private boolean valid(String name, JsonNode fields, int cutoff) {
        if (fields == null || !fields.isObject() || fields.size() != (OPEN.equals(name) ? 0 : 1)) {
            return false;
        }
        JsonNode chapter = fields.path("chapter");
        return switch (name) {
            case SEARCH -> validText(fields.path("query"), QUERY_LIMIT);
            case CARD -> validText(fields.path("name"), NAME_LIMIT);
            case SUMMARY -> chapter.isIntegralNumber() && chapter.canConvertToInt()
                    && chapter.intValue() > 0 && chapter.intValue() <= cutoff;
            case OPEN -> true;
            default -> false;
        };
    }

    private boolean validText(JsonNode node, int limit) {
        return node.isTextual() && !node.textValue().isBlank() && node.textValue().length() <= limit
                && node.textValue().codePoints().noneMatch(Character::isISOControl);
    }

    private List<Evidence> query(Scope scope, String name, JsonNode fields, LlmCallContext context, Duration timeout) {
        return switch (name) {
            case SEARCH -> search(scope, fields.get("query").textValue().strip(), context, timeout);
            case CARD -> knowledge(scope, sources.cards(scope, fields.get("name").textValue().strip()), "已确认设定");
            case SUMMARY -> knowledge(scope, sources.summary(scope, fields.get("chapter").intValue()), "章节摘要");
            case OPEN -> knowledge(scope, sources.openThreads(scope), "伏笔原句");
            default -> throw new IllegalArgumentException("不支持的故事查询");
        };
    }

    private List<Evidence> search(Scope scope, String query, LlmCallContext context, Duration timeout) {
        List<Passage> visible = passages.lookup(scope, query, context, timeout).stream()
                .filter(p -> p.workId() == scope.workId() && p.releaseId() == scope.releaseId()
                        && p.chapterNo() > 0 && p.chapterNo() <= scope.maxChapterNo()).toList();
        List<String> words = Arrays.stream(query.split("\\s+")).distinct().toList();
        if (words.size() > 1 && visible.size() > 1) {
            // 多段只有同一个词命中时，常常只查到了人名。保留语义召回，词法结果优先取关系与主体同现的段落。
            List<Passage> focused = visible.stream()
                    .filter(p -> p.channels() != null && p.channels().semanticRank() != null
                            || words.stream().filter(p.text()::contains).limit(2).count() > 1).toList();
            boolean sameWordOnly = words.stream()
                    .anyMatch(word -> visible.stream().allMatch(p -> p.text().contains(word)));
            if (!focused.isEmpty() || sameWordOnly) {
                return focused.stream().filter(hit -> !onlySharedWords(hit, focused, words))
                        .limit(3).map(this::passage).toList();
            }
        }
        return visible.stream().limit(3).map(this::passage).toList();
    }

    /** 同一对人物在多章共现时，优先保留多命中了具体动作的原段。不同动作与语义召回各自保留。 */
    private boolean onlySharedWords(Passage hit, List<Passage> focused, List<String> words) {
        if (hit.channels() != null && hit.channels().semanticRank() != null) {
            return false;
        }
        List<String> matched = words.stream().filter(hit.text()::contains).toList();
        return matched.size() == 2 && focused.stream().anyMatch(other -> other != hit
                && matched.stream().allMatch(other.text()::contains)
                && words.stream().anyMatch(word -> !matched.contains(word) && other.text().contains(word)));
    }

    private Evidence passage(Passage passage) {
        return new Evidence("正文-" + passage.sourceId(), passage.revisionId(), passage.chapterNo(),
                passage.revisionNo(), passage.revisionNo(), passage.startOffset(), passage.endOffset(),
                passage.citedText());
    }

    private List<Evidence> knowledge(Scope scope, List<Source> rows, String label) {
        return rows.stream().filter(row -> row.chapterNo() > 0 && row.chapterNo() <= scope.maxChapterNo())
                .map(row -> new Evidence(label + "-" + row.sourceId(), row.revisionId(), row.chapterNo(),
                        row.revisionNo(), row.sourceVersion(), null, null,
                        "第" + row.chapterNo() + "章第" + row.revisionNo() + "版" + label + "：" + row.excerpt()))
                .toList();
    }

    static Step rejected(LlmToolCall call, String reason) {
        return new Step(call.id(), call.name(), call.arguments(), reason, DENIED, List.of());
    }
}
