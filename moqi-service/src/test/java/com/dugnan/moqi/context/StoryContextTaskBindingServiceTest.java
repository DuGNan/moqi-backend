package com.dugnan.moqi.context;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.withSettings;
import static org.mockito.Mockito.when;

import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import com.dugnan.moqi.chapter.entity.AiTaskEntity;
import com.dugnan.moqi.chapter.mapper.AiTaskMapper;

/**
 * @author dgn
 * @date 2026-07-28
 * @description 验证上下文快照与运行中 AI 任务的版本条件关联。
 */
@ExtendWith(MockitoExtension.class)
class StoryContextTaskBindingServiceTest {

    @Mock
    private StoryContextEngine contextEngine;
    @Mock
    private AiTaskMapper taskMapper;
    @Mock
    private StoryToolJournal journal;

    @Test
    void buildsSnapshotAndAdvancesTaskVersion() {
        StoryContextSnapshot snapshot = org.mockito.Mockito.mock(StoryContextSnapshot.class);
        when(snapshot.id()).thenReturn(88L);
        when(contextEngine.build(any(StoryContextBuildCommand.class))).thenReturn(snapshot);
        when(taskMapper.update(any(), any())).thenReturn(1);
        AiTaskEntity task = task();

        task.setWorkId(3L);
        task.setChapterId(4L);
        StoryContextBuildCommand command = mock(StoryContextBuildCommand.class);
        when(command.profile()).thenReturn(StoryContextProfile.CHAPTER_DISCUSSION);
        when(command.currentMessageId()).thenReturn(17L);
        when(snapshot.contentHash()).thenReturn("original");
        StoryContextSnapshot result = new StoryContextTaskBindingService(contextEngine, taskMapper, journal)
                .buildAndAttach(command, task);

        assertThat(result).isSameAs(snapshot);
        assertThat(task.getContextSnapshotId()).isEqualTo(88L);
        assertThat(task.getVersion()).isEqualTo(2);
        verify(taskMapper).update(any(), any(UpdateWrapper.class));
        verify(journal).bind(StoryToolJournal.discussion(88L, 17L), 3L, 4L, 12L, "original");
    }

    @Test
    void rejectsCancellationRaceWithoutReturningUnattachedSnapshot() {
        StoryContextSnapshot snapshot = org.mockito.Mockito.mock(StoryContextSnapshot.class);
        when(snapshot.id()).thenReturn(88L);
        when(contextEngine.build(any(StoryContextBuildCommand.class))).thenReturn(snapshot);
        when(taskMapper.update(any(), any())).thenReturn(0);

        assertThatThrownBy(() -> new StoryContextTaskBindingService(contextEngine, taskMapper, journal)
                .buildAndAttach(org.mockito.Mockito.mock(StoryContextBuildCommand.class), task()))
                .isInstanceOf(StoryContextTaskBindingException.class);
        org.mockito.Mockito.verifyNoInteractions(journal);
    }

    @Test
    void reusesExistingSnapshotDuringRetryAndRecovery() {
        StoryContextEngine engineWithQuery = mock(
                StoryContextEngine.class,
                withSettings().extraInterfaces(StoryContextSnapshotQueryPort.class));
        StoryContextSnapshot snapshot = mock(StoryContextSnapshot.class);
        when(((StoryContextSnapshotQueryPort) engineWithQuery).load(77L)).thenReturn(snapshot);
        AiTaskEntity task = task();
        task.setContextSnapshotId(77L);

        StoryContextSnapshot result = new StoryContextTaskBindingService(engineWithQuery, taskMapper, journal)
                .buildAndAttach(mock(StoryContextBuildCommand.class), task);

        assertThat(result).isSameAs(snapshot);
        verify(engineWithQuery, never()).build(any());
        verify(taskMapper, never()).update(any(), any());
        org.mockito.Mockito.verifyNoInteractions(journal);
    }

    private AiTaskEntity task() {
        AiTaskEntity task = new AiTaskEntity();
        task.setId(12L);
        task.setVersion(1);
        task.setTaskStatus("running");
        task.setDeleted(0);
        return task;
    }
}
