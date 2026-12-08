package com.dugnan.moqi.llm;

import com.dugnan.moqi.chapter.mapper.LlmModelCallMapper;

/**
 * @author dgn
 * @date 2026-12-08
 * @description 缓存单次模型调用的有界文本并在落库前脱敏。
 */
final class LlmEvalOutput {

    private static final int MAX_CHARS = 128 * 1024;

    private final StringBuilder content = new StringBuilder();
    private boolean truncated;

    synchronized void append(String text) {
        if (text == null || text.isEmpty()) {
            return;
        }
        int count = Math.min(text.length(), MAX_CHARS - content.length());
        content.append(text, 0, count);
        truncated |= count < text.length();
    }

    synchronized void persist(LlmModelCallMapper mapper, Long callId, String apiKey) {
        if (content.isEmpty()) {
            return;
        }
        if (!content.isEmpty() && Character.isHighSurrogate(content.charAt(content.length() - 1))) {
            content.setLength(content.length() - 1);
        }
        String original = content.toString();
        String safe = apiKey == null || apiKey.isEmpty() ? original : original.replace(apiKey, "[REDACTED]");
        boolean redacted = !safe.equals(original);
        if (truncated && apiKey != null && !apiKey.isEmpty()) {
            for (int length = Math.min(apiKey.length() - 1, safe.length()); length > 0; length--) {
                if (safe.endsWith(apiKey.substring(0, length))) {
                    safe = safe.substring(0, safe.length() - length);
                    redacted = true;
                    break;
                }
            }
        }
        mapper.insertEvalOutput(callId, safe, truncated, redacted);
    }
}
