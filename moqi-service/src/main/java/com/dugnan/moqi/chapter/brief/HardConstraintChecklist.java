package com.dugnan.moqi.chapter.brief;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

import com.dugnan.moqi.chapter.brief.ChapterGenerationBrief.HardConstraint;
import com.dugnan.moqi.chapter.entitycard.GenerationEntityCard;

/**
 * @author dgn
 * @date 2026-12-09
 * @description 依来源顺序编排五类硬约束，每类单独限额以保留结局和禁写边界。
 */
final class HardConstraintChecklist {
    private static final int CATEGORY_LIMIT = 24;
    private static final Set<String> PLACEHOLDERS = Set.of("完成本章任务", "本章行动告一段落", "承接前文", "承接当前资料", "未标注");
    private static final Pattern SENTENCE_END = Pattern.compile("(?<=[。！？])|\\R");
    private static final Pattern COMMITMENT = Pattern.compile("约好|约定|答应|明天|次日|今晚|明早|上午|下午|傍晚|点前|负责|等着|上章|前章");
    private final List<HardConstraint> items = new ArrayList<>();
    private final Set<String> seen = new LinkedHashSet<>();

    static List<HardConstraint> extract(ChapterGenerationBriefSource source, List<String> endings) {
        HardConstraintChecklist list = new HardConstraintChecklist();
        var decisions = list.new Group("author_decision", "作者明确决定");
        source.consensus().confirmedDecisions().forEach(value -> decisions.add(value, "已确认章节共识"));
        decisions.add(source.consensus().chapterTask(), "本章任务");
        decisions.add(source.consensus().keyPush(), "关键推进");
        decisions.add(source.outline().chapterGoal(), "已发布章纲");

        var time = list.new Group("previous_commitment_or_time", "前章承诺与时间锚点");
        if (!source.scenes().isEmpty()) {
            time.add(source.scenes().get(0).content().timeAnchor(), "本章首场时间");
        }
        if (source.previousChapterEnding() != null) {
            for (String sentence : SENTENCE_END.split(source.previousChapterEnding())) {
                if (COMMITMENT.matcher(sentence).find()) {
                    time.add(sentence, "上章结尾原文");
                }
            }
        }
        time.add(source.previousChapterSummary(), "上章已确认摘要");
        source.previousKeyEvents().forEach(value -> time.add(value, "上章关键事件"));
        source.scenes().forEach(scene -> scene.content().causalPreconditions().stream()
                .filter(value -> COMMITMENT.matcher(value).find()).forEach(value -> time.add(value, "场景前置条件")));

        var identity = list.new Group("entity_identity_or_life", "人物身份代称与生死状态");
        for (GenerationEntityCard card : source.entityCards()) {
            identity.attribute(card.name(), "代称固定为", card.pronoun());
            identity.attribute(card.name(), "性别为", card.gender());
            identity.attribute(card.name(), "生死状态为", card.lifeStatus());
        }
        var outcome = list.new Group("key_discovery_or_outcome", "不可遗漏的关键发现与结局");
        endings.forEach(value -> outcome.add(value, "本章结尾要求"));
        source.scenes().forEach(scene -> {
            scene.content().readerMustKnow().forEach(value -> outcome.add(value, "读者必知"));
            scene.content().stateChanges().forEach(value -> outcome.add(value, "必经状态变化"));
        });
        var boundary = list.new Group("epistemic_or_prohibition_boundary", "角色认知与禁写边界");
        for (GenerationEntityCard card : source.entityCards()) {
            boundary.attribute(card.name(), "认知限于", card.characterKnowledge());
            boundary.attribute(card.name(), "禁止推断", card.prohibitedInference());
        }
        source.consensus().writingBoundaries().forEach(value -> boundary.add(value, "作者写作边界"));
        source.outline().constraints().forEach(value -> boundary.add(value, "章纲约束"));
        source.scenes().forEach(scene -> {
            scene.content().continuityConstraints().forEach(value -> boundary.add(value, "场景连续性要求"));
            scene.content().doNotInvent().forEach(value -> boundary.add(value, "场景禁写事项"));
        });
        return List.copyOf(list.items);
    }

    private final class Group {
        private final String category;
        private final String label;
        private int count;

        Group(String category, String label) {
            this.category = category;
            this.label = label;
        }

        void attribute(String name, String description, String value) {
            if (value != null && !value.isBlank()) {
                add("「" + name + "」" + description + "：" + value, "已确认实体资料");
            }
        }

        void add(String value, String source) {
            if (value == null || value.isBlank() || count >= CATEGORY_LIMIT) {
                return;
            }
            String key = value.replaceAll("[\\s。；]+", "");
            if (!key.isEmpty() && !PLACEHOLDERS.contains(key) && seen.add(key)) {
                count++;
                items.add(new HardConstraint(category + "-" + count, category, label, value.strip(), source));
            }
        }
    }
}
