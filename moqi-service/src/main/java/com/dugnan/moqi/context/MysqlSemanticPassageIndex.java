package com.dugnan.moqi.context;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.dugnan.moqi.config.service.UserConfigService;
import com.dugnan.moqi.context.PublishedPassageRecall.Passage;
import com.dugnan.moqi.context.PublishedPassageRecall.SemanticSummary;
import com.dugnan.moqi.llm.LlmCallContext;
import com.dugnan.moqi.llm.LlmEmbeddingRequest;
import com.dugnan.moqi.llm.LlmExecutionConfig;
import com.dugnan.moqi.llm.LlmProviderException;
import com.dugnan.moqi.llm.LlmProviderFactory;
import com.dugnan.moqi.release.mapper.PublishedPassageEmbeddingMapper;
import com.dugnan.moqi.release.mapper.PublishedPassageEmbeddingMapper.Embedding;
import com.dugnan.moqi.release.mapper.PublishedPassageEmbeddingMapper.Missing;
import com.dugnan.moqi.release.mapper.PublishedPassageEmbeddingMapper.VectorRow;
import com.dugnan.moqi.release.mapper.StoryToolMapper.Scope;

/**
 * @author dgn
 * @date 2026-12-10
 * @description 在当前发布可见范围内补齐缺失向量并对单位向量做余弦排序。
 */
@Service
public class MysqlSemanticPassageIndex implements SemanticPassageIndex {
    private static final Logger LOGGER = LoggerFactory.getLogger(MysqlSemanticPassageIndex.class);
    private static final int BATCH_SIZE = 32;
    private static final int FOREGROUND_LIMIT = 512;
    private static final int LOOKUP_VECTOR_LIMIT = 4096;
    private static final long BUDGET_NANOS = Duration.ofSeconds(6).toNanos();
    private static final int CACHE_LIMIT = 256;
    private static final double MIN_SIMILARITY = 0.18;
    private static final Comparator<VectorRow> LOCATION = Comparator.comparingInt(VectorRow::chapterNo).reversed()
            .thenComparing(Comparator.comparingLong(VectorRow::revisionId).reversed())
            .thenComparingInt(VectorRow::startOffset);

    private final PublishedPassageEmbeddingMapper mapper;
    private final UserConfigService configs;
    private final LlmProviderFactory providers;
    private final Executor executor;
    private final Set<Long> indexing = ConcurrentHashMap.newKeySet();
    private final Set<Long> deferred = ConcurrentHashMap.newKeySet();
    private final Set<Long> queued = ConcurrentHashMap.newKeySet();
    private final Map<QueryKey, float[]> queries = new LinkedHashMap<>(32, 0.75f, true);

    public MysqlSemanticPassageIndex(PublishedPassageEmbeddingMapper mapper, UserConfigService configs,
            LlmProviderFactory providers, @Qualifier("chapterAiTaskExecutor") Executor executor) {
        this.mapper = mapper;
        this.configs = configs;
        this.providers = providers;
        this.executor = executor;
    }

    @Override
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public Result search(long workId, int chapterNo, String query) {
        var available = configs.findAvailableEmbeddingConfig();
        if (available.isEmpty() || query.isBlank()) {
            return Result.unconfigured();
        }
        var config = available.get();
        String model = modelKey(config);
        try {
            float[] vector = queryVector(workId, query, config);
            int inserted = 0;
            boolean backfillFailed = false;
            if (indexing.add(workId)) {
                int attempted = 0;
                long deadline = System.nanoTime() + BUDGET_NANOS;
                boolean more = true;
                try {
                    while (more && attempted < FOREGROUND_LIMIT && System.nanoTime() < deadline) {
                        Batch batch = indexBatch(workId, chapterNo, config, deadline);
                        attempted += batch.selected();
                        inserted += batch.inserted();
                        more = batch.selected() == BATCH_SIZE && batch.inserted() > 0;
                    }
                } catch (RuntimeException failure) {
                    warn(workId, chapterNo, model, failure);
                    backfillFailed = true;
                    more = false;
                } finally {
                    releaseWork(workId);
                }
                if (more || System.nanoTime() >= deadline) {
                    schedule(workId);
                }
            }
            List<VectorRow> visible = mapper.selectVisibleEmbeddings(workId, chapterNo, model);
            if (visible.isEmpty()) {
                return backfillFailed ? degraded(model, query) : Result.unconfigured();
            }
            return new Result(new SemanticSummary("active", model, visible.size(), inserted, query,
                    mapper.countMissing(workId, chapterNo, model)),
                    rank(vector, visible), visible.get(0).releaseId());
        } catch (RuntimeException failure) {
            warn(workId, chapterNo, model, failure);
            return degraded(model, query);
        }
    }

    @Override
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public Result searchExisting(Scope scope, String query, LlmCallContext context, Duration timeout) {
        var available = configs.findAvailableEmbeddingConfig();
        if (available.isEmpty() || query.isBlank()) {
            return Result.unconfigured();
        }
        LlmExecutionConfig config = available.get();
        String model = modelKey(config);
        try {
            List<VectorRow> rows = mapper.frozenVectors(scope.workId(), scope.maxChapterNo(), scope.releaseId(), model);
            if (rows.isEmpty() || rows.size() > LOOKUP_VECTOR_LIMIT) {
                return Result.unconfigured();
            }
            var request = new LlmEmbeddingRequest(List.of(query), null, timeout);
            var response = providers.createObserved(config, context).embed(request);
            float[] vector = Float16VectorCodec.normalize(response.embeddings().get(0));
            return new Result(new SemanticSummary("active", model, rows.size(), 0, query),
                    rank(vector, rows), scope.releaseId());
        } catch (RuntimeException failure) {
            // 索引读取超时、向量无效或供应商不可用时仍保留本轮已取得的词法候选。
            warn(scope.workId(), scope.maxChapterNo(), model, failure);
            return degraded(model, query);
        }
    }

    private Result degraded(String model, String query) {
        return new Result(new SemanticSummary("degraded", model, 0, 0, query), List.of());
    }

    static List<Candidate> rank(float[] query, List<VectorRow> visible) {
        Map<String, VectorRow> unique = new HashMap<>(visible.size());
        for (VectorRow row : visible) {
            if (row.dimensions() == query.length) {
                unique.merge(row.text(), row, (a, b) -> LOCATION.compare(a, b) <= 0 ? a : b);
            }
        }
        List<Candidate> matches = new ArrayList<>();
        for (VectorRow row : unique.values()) {
            double score = Float16VectorCodec.dotProduct(query, row.vector(), row.dimensions());
            if (Double.isFinite(score) && score >= MIN_SIMILARITY) {
                var passage = new Passage(0, 0, row.releaseId(), row.workId(), row.chapterId(), row.chapterNo(),
                        row.revisionId(), row.revisionNo(), row.startOffset(), row.endOffset(), row.text());
                matches.add(new Candidate(passage, score));
            }
        }
        return matches.stream().sorted(Comparator.comparingDouble(Candidate::similarity).reversed()
                .thenComparing(c -> c.passage().chapterNo(), Comparator.reverseOrder())
                .thenComparingInt(c -> c.passage().startOffset()).thenComparingLong(c -> c.passage().revisionId()))
                .limit(20).toList();
    }

    public void schedule(long workId) {
        deferred.add(workId);
        if (indexing.contains(workId) || !queued.add(workId)) {
            return;
        }
        try {
            executor.execute(() -> {
                try {
                    deferred.remove(workId);
                    indexCurrentRelease(workId);
                } catch (RuntimeException failure) {
                    warn(workId, Integer.MAX_VALUE, "", failure);
                } finally {
                    queued.remove(workId);
                    if (deferred.contains(workId) && !indexing.contains(workId)) {
                        schedule(workId);
                    }
                }
            });
        } catch (RejectedExecutionException rejected) {
            queued.remove(workId);
            deferred.remove(workId);
            warn(workId, Integer.MAX_VALUE, "", rejected);
        }
    }

    void indexCurrentRelease(long workId) {
        var available = configs.findAvailableEmbeddingConfig();
        if (available.isEmpty()) {
            return;
        }
        if (!indexing.add(workId)) {
            deferred.add(workId);
            return;
        }
        try {
            Batch batch;
            do {
                batch = indexBatch(workId, Integer.MAX_VALUE, available.get(), Long.MAX_VALUE);
            } while (batch.selected() == BATCH_SIZE && batch.inserted() > 0);
        } finally {
            releaseWork(workId);
        }
    }

    private void releaseWork(long workId) {
        indexing.remove(workId);
        if (deferred.contains(workId)) {
            schedule(workId);
        }
    }

    private Batch indexBatch(long workId, int cutoff, LlmExecutionConfig config, long deadline) {
        String model = modelKey(config);
        List<Missing> rows = mapper.selectMissingVisiblePassages(workId, cutoff, model, BATCH_SIZE);
        if (rows.isEmpty()) {
            return new Batch(0, 0);
        }
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0) {
            return new Batch(BATCH_SIZE, 0);
        }
        var context = LlmCallContext.builder("passage_semantic_index", "embed_passages").workId(workId).build();
        var request = new LlmEmbeddingRequest(rows.stream().map(Missing::text).toList(), null,
                Duration.ofNanos(remaining));
        var response = providers.createObserved(config, context).embed(request);
        List<Embedding> batch = new ArrayList<>(rows.size());
        for (int i = 0; i < rows.size(); i++) {
            Missing row = rows.get(i);
            batch.add(new Embedding(row.revisionId(), row.startOffset(), row.contentHash(), row.text(),
                    response.dimensions(), Float16VectorCodec.encodeNormalized(response.embeddings().get(i))));
        }
        return new Batch(rows.size(), mapper.insertIgnoreBatch(model, batch));
    }

    private float[] queryVector(long workId, String query, LlmExecutionConfig config) {
        QueryKey key = new QueryKey(modelKey(config), config.runtimeConfig().baseUrl(), query.strip());
        synchronized (queries) {
            float[] cached = queries.get(key);
            if (cached != null) {
                return cached;
            }
        }
        var context = LlmCallContext.builder("story_context_retrieval", "embed_query").workId(workId).build();
        var response = providers.createObserved(config, context).embed(new LlmEmbeddingRequest(List.of(key.query())));
        float[] vector = Float16VectorCodec.normalize(response.embeddings().get(0));
        synchronized (queries) {
            queries.put(key, vector);
            if (queries.size() > CACHE_LIMIT) {
                queries.remove(queries.keySet().iterator().next());
            }
        }
        return vector;
    }

    private static String modelKey(LlmExecutionConfig config) {
        return config.descriptor().provider() + ":" + config.descriptor().model();
    }

    private static void warn(long workId, int cutoff, String model, RuntimeException failure) {
        LOGGER.warn("正文向量检索降级 workId={}, chapterNo={}, modelKey={}, error={}",
                workId, cutoff, model, failure instanceof LlmProviderException providerFailure
                        ? providerFailure.getError().name() : failure.getClass().getSimpleName());
    }

    private record QueryKey(String model, String endpoint, String query) {
    }

    private record Batch(int selected, int inserted) {
    }
}
