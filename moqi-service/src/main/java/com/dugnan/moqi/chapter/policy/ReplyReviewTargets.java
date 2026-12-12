package com.dugnan.moqi.chapter.policy;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * @author dgn
 * @date 2026-12-12
 * @description 为检查请求和修订共用同一份候选编号，保留各句在原稿中的位置与所属段落。
 */
record ReplyReviewTargets(boolean bySentence, List<Target> entries) {
    /** 引号内的问答可带后置主语，保留在同一处。英文句点也可能是小数点或缩写。 */
    private static final Pattern SENTENCE_END = Pattern.compile("[。！？；!?;]++(?![”’」』])|(\\R)");

    ReplyReviewTargets {
        entries = List.copyOf(entries);
    }

    static ReplyReviewTargets from(String draft, boolean bySentence) {
        List<Target> entries = new ArrayList<>();
        int offset = 0;
        int number = 0;
        for (String paragraph : ChapterReplyGrounding.paragraphs(draft)) {
            number++;
            int start = draft.indexOf(paragraph, offset);
            if (bySentence) {
                addSentences(entries, paragraph, number, start);
            } else {
                entries.add(new Target(number, start, paragraph));
            }
            offset = start + paragraph.length();
        }
        return new ReplyReviewTargets(bySentence, entries);
    }

    private static void addSentences(List<Target> entries, String paragraph, int number, int offset) {
        Matcher matcher = SENTENCE_END.matcher(paragraph);
        int start = 0;
        while (start < paragraph.length()) {
            boolean found = matcher.find();
            int end = found ? matcher.end() : paragraph.length();
            int textEnd = found && matcher.group(1) != null ? matcher.start() : end;
            String text = paragraph.substring(start, textEnd);
            if (!text.isBlank()) {
                entries.add(new Target(number, offset + start, text));
            }
            start = end;
        }
    }

    static boolean isSingleSentence(String text) {
        Matcher matcher = SENTENCE_END.matcher(text);
        return !matcher.find() || matcher.group(1) == null && matcher.end() == text.length();
    }

    String field() {
        return bySentence ? "句" : ChapterReplyGrounding.PARAGRAPH;
    }

    String originalField() {
        return bySentence ? "错处" : "原句";
    }

    String numberedText() {
        StringBuilder result = new StringBuilder();
        for (int index = 0; index < entries.size(); index++) {
            Target target = entries.get(index);
            if (index > 0) {
                result.append(entries.get(index - 1).paragraph() == target.paragraph() ? "\n" : "\n\n");
            }
            result.append("【候选").append(field()).append(' ').append(index + 1).append('】');
            if (!bySentence) {
                result.append('\n');
            }
            result.append(target.text());
        }
        return result.toString();
    }

    record Target(int paragraph, int start, String text) {
    }
}
