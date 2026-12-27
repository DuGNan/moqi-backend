package com.dugnan.moqi.context;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import com.dugnan.moqi.context.entity.StoryContextSnapshotEntity;
import com.dugnan.moqi.context.mapper.StoryContextSnapshotMapper;
import com.dugnan.moqi.llm.LlmStreamStatus;
import com.dugnan.moqi.release.mapper.StoryToolMapper;
import com.dugnan.moqi.release.mapper.StoryToolMapper.Scope;

/**
 * @author dgn
 * @date 2026-12-13
 * @description 在独立快照作用域内追加查证范围、调用占位与带出处的结果，原任务快照始终不变。
 */
@Service
public class StoryToolJournal {

    private static final String ROOT = "story-tools-v1:";
    private final StoryContextSnapshotMapper snapshots;
    private final StoryToolMapper mapper;
    private final ObjectMapper json;
    private final boolean enabled;

    public StoryToolJournal(StoryContextSnapshotMapper snapshots, StoryToolMapper mapper, ObjectMapper json,
            @Value("${moqi.chapter.story-tools-enabled:false}") boolean enabled) {
        this.snapshots = snapshots;
        this.mapper = mapper;
        this.json = json;
        this.enabled = enabled;
    }

    public static String discussion(Long snapshotId, Long messageId) {
        return ROOT + "reply:" + snapshotId + ":" + messageId;
    }

    public static String evaluation(long reportId) {
        return ROOT + "evaluation:" + reportId;
    }

    public boolean enabled() {
        return enabled;
    }

    /** 在初次建立任务依据的同一短事务内冻结。旧任务、没有生效发布的作品不自动补绑。 */
    public void bind(String key, Long workId, Long chapterId, Long taskId, String fingerprint) {
        if (!enabled || workId == null || chapterId == null || taskId == null) {
            return;
        }
        Scope scope = mapper.current(workId, chapterId);
        if (scope != null) {
            append(key, 1, new Entry(scope, fingerprint, taskId, Stage.SCOPE, "bound", null, null, 0, List.of()));
        }
    }

    /** 开关仅禁止新绑定和新查询，已冻结任务始终可以按原范围读取证据。 */
    public History read(String key, long workId, long chapterId) {
        List<StoryContextSnapshotEntity> rows = snapshots.selectList(
                new LambdaQueryWrapper<StoryContextSnapshotEntity>()
                        .eq(StoryContextSnapshotEntity::getScopeKey, key)
                        .eq(StoryContextSnapshotEntity::getWorkId, workId)
                        .eq(StoryContextSnapshotEntity::getChapterId, chapterId)
                        .eq(StoryContextSnapshotEntity::getDeleted, 0)
                        .orderByAsc(StoryContextSnapshotEntity::getSnapshotVersion));
        if (rows.isEmpty()) {
            return null;
        }
        List<Entry> entries = new ArrayList<>();
        String previous = null;
        for (StoryContextSnapshotEntity row : rows) {
            Entry entry = decode(row.getSnapshotJson());
            boolean first = entries.isEmpty();
            boolean linked = first ? entry.stage() == Stage.SCOPE
                    : entry.scope().equals(entries.get(0).scope()) && Objects.equals(previous, entry.parent());
            if (!linked || row.getSnapshotVersion() != entries.size() + 1L || entry.scope().workId() != workId
                    || entry.scope().chapterId() != chapterId || !digest(entry).equals(row.getContentHash())) {
                throw new IllegalStateException("补查快照与任务范围或记录顺序不一致");
            }
            entries.add(entry);
            previous = row.getContentHash();
        }
        return new History(key, previous, entries);
    }

    /** 先占位再发起模型调用。版本唯一约束阻止并发任务重复消费同一额度。 */
    History next(History history, long taskId, Stage stage, String status, String logicalId,
            Long modelCallId, long elapsedMillis, List<Step> steps) {
        Entry entry = new Entry(history.scope(), history.hash(), taskId, stage, status, logicalId,
                modelCallId, elapsedMillis, steps);
        String hash = append(history.key(), history.entries().size() + 1L, entry);
        List<Entry> records = new ArrayList<>(history.entries());
        records.add(entry);
        return new History(history.key(), hash, records);
    }

    private String append(String key, long version, Entry entry) {
        StoryContextSnapshotEntity row = new StoryContextSnapshotEntity();
        row.setScopeKey(key);
        row.setWorkId(entry.scope().workId());
        row.setChapterId(entry.scope().chapterId());
        row.setProfile(StoryContextProfile.CONSISTENCY_REVIEW.name());
        row.setSchemaVersion(3);
        row.setSnapshotVersion(version);
        row.setContentHash(digest(entry));
        row.setSnapshotJson(encode(Map.of("items", List.of(), "decisions", List.of(), "toolTrace", entry)));
        row.setContextWindowTokens(0);
        row.setOutputReserveTokens(0);
        row.setInputBudgetTokens(0);
        row.setEstimatedInputTokens(0);
        row.setDeleted(0);
        row.setVersion(0);
        if (snapshots.insert(row) != 1) {
            throw new IllegalStateException("补查快照未写入");
        }
        return row.getContentHash();
    }

    private String digest(Entry entry) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(encode(entry).getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("无法验证补查快照", exception);
        }
    }

    private String encode(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("补查快照无法序列化", exception);
        }
    }

    private Entry decode(String value) {
        try {
            return json.treeToValue(json.readTree(value).required("toolTrace"), Entry.class);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("补查快照无法读取", exception);
        }
    }

    public enum Stage {
        /** 首次绑定作品、发布和时点。 */
        SCOPE,
        /** 讨论回复生成前补查。 */
        DISCUSSION,
        /** 对候选回复独立查证。 */
        CHECK,
        /** 独立整章评价。 */
        EVALUATION
    }

    public record Evidence(String sourceId, long revisionId, int chapterNo, int revisionNo,
            int sourceVersion, Integer startOffset, Integer endOffset, String text) {
    }

    public record Step(String id, String name, String arguments, String status, String result,
            List<Evidence> evidence) {
        static final String EMPTY = "empty";
        static final String FOUND = "found";

        public Step {
            evidence = List.copyOf(evidence);
        }
    }

    public record Entry(Scope scope, String parent, long taskId, Stage stage, String status,
            String logicalId, Long modelCallId, long elapsedMillis, List<Step> steps) {
        public Entry {
            steps = List.copyOf(steps);
        }
    }

    public record History(String key, String hash, List<Entry> entries) {
        public History {
            entries = List.copyOf(entries);
        }

        public Scope scope() {
            return entries.get(0).scope();
        }

        /** 生成重放只使用生成时已知的链尾，排除后来检查器独自查到的材料。 */
        String fingerprint(Stage stage) {
            if (stage == Stage.DISCUSSION) {
                for (Entry entry : entries) {
                    if (entry.stage() == Stage.CHECK) {
                        return entry.parent();
                    }
                }
            }
            return hash;
        }

        public List<Evidence> evidence(Stage stage) {
            return entries.stream().filter(entry -> entry.stage() == stage
                            || stage == Stage.CHECK && entry.stage() == Stage.DISCUSSION)
                    .flatMap(entry -> entry.steps().stream())
                    .flatMap(step -> step.evidence().stream()).distinct().toList();
        }

        /** 仅明确返回空的查询属于未命中。没有查询、工具异常、拒绝和已选引文重复均不算。 */
        boolean searchedWithoutMatch(Stage stage) {
            List<Entry> rounds = entries.stream().filter(entry -> entry.stage() == stage).toList();
            if (rounds.isEmpty()) {
                return false;
            }
            Entry last = rounds.get(rounds.size() - 1);
            if (last.steps().isEmpty() && !LlmStreamStatus.COMPLETED.name().equals(last.status())) {
                return false;
            }
            List<Step> steps = rounds.stream().flatMap(entry -> entry.steps().stream()).toList();
            return !steps.isEmpty() && steps.stream().allMatch(step -> Step.EMPTY.equals(step.status()));
        }

        public int used() {
            return entries.stream().mapToInt(entry -> entry.steps().size()).sum();
        }

        public long elapsedMillis() {
            return entries.stream().mapToLong(Entry::elapsedMillis).sum();
        }
    }
}
