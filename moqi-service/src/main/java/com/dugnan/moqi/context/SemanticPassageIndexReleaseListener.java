package com.dugnan.moqi.context;

import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import com.dugnan.moqi.release.StoryReleaseActivatedEvent;

/**
 * @author dgn
 * @date 2026-12-10
 * @description 发布提交成功后调度作品补齐缺失向量。
 */
@Component
public class SemanticPassageIndexReleaseListener {
    private final MysqlSemanticPassageIndex index;

    public SemanticPassageIndexReleaseListener(MysqlSemanticPassageIndex index) {
        this.index = index;
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onRelease(StoryReleaseActivatedEvent event) {
        index.schedule(event.workId());
    }
}
