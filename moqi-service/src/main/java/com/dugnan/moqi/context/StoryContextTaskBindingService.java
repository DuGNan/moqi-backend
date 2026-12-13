package com.dugnan.moqi.context;

import java.time.LocalDateTime;

import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.dugnan.moqi.chapter.entity.AiTaskEntity;
import com.dugnan.moqi.chapter.mapper.AiTaskMapper;

/**
 * @author dgn
 * @date 2026-07-28
 * @description 在同一短事务内绑定 AI 任务的上下文快照及只读查询范围。
 */
@Service
public class StoryContextTaskBindingService {

    private static final String TASK_STATUS_RUNNING = "running";

    private final StoryContextEngine contextEngine;
    private final AiTaskMapper taskMapper;
    private final StoryToolJournal toolJournal;

    /**
     * 创建上下文快照绑定服务。
     *
     * @param contextEngine 故事上下文引擎
     * @param taskMapper AI 任务数据访问对象
     * @param toolJournal 与初始快照共同冻结的补查范围
     */
    public StoryContextTaskBindingService(StoryContextEngine contextEngine, AiTaskMapper taskMapper,
            StoryToolJournal toolJournal) {
        this.contextEngine = contextEngine;
        this.taskMapper = taskMapper;
        this.toolJournal = toolJournal;
    }

    /**
     * 创建快照并以任务版本条件绑定。
     *
     * @param command 上下文构建命令
     * @param task 正在运行的 AI 任务
     * @return 已绑定的上下文快照
     */
    @Transactional(rollbackFor = RuntimeException.class)
    public StoryContextSnapshot buildAndAttach(StoryContextBuildCommand command, AiTaskEntity task) {
        if (task.getContextSnapshotId() != null) {
            if (contextEngine instanceof StoryContextSnapshotQueryPort queryPort) {
                return queryPort.load(task.getContextSnapshotId());
            }
            throw new IllegalStateException("故事上下文引擎不支持读取已绑定快照");
        }
        StoryContextSnapshot snapshot = contextEngine.build(command);
        int version = task.getVersion() == null ? 0 : task.getVersion();
        int updated = taskMapper.update(null, new UpdateWrapper<AiTaskEntity>()
                .eq("id", task.getId())
                .eq("deleted", 0)
                .eq("version", version)
                .eq("task_status", TASK_STATUS_RUNNING)
                .set("context_snapshot_id", snapshot.id())
                .set("version", version + 1)
                .set("gmt_modified", LocalDateTime.now()));
        if (updated != 1) {
            throw new StoryContextTaskBindingException();
        }
        task.setContextSnapshotId(snapshot.id());
        if (command.profile() == StoryContextProfile.CHAPTER_DISCUSSION && command.currentMessageId() != null) {
            toolJournal.bind(StoryToolJournal.discussion(snapshot.id(), command.currentMessageId()),
                    task.getWorkId(), task.getChapterId(), task.getId(), snapshot.contentHash());
        }
        task.setVersion(version + 1);
        return snapshot;
    }
}
