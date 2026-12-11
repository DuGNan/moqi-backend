package com.dugnan.moqi.release;

/**
 * @author dgn
 * @date 2026-12-10
 * @description 标记当前作品的生效发布已切换。
 */
public record StoryReleaseActivatedEvent(long workId, long releaseId) {
}
