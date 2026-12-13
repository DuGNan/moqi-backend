import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;

import com.dugnan.moqi.context.PublishedPassageRetriever;
import com.dugnan.moqi.release.mapper.PublishedPassageMapper;
import com.dugnan.moqi.release.mapper.PublishedPassageMapper.Hit;

/**
 * @author dgn
 * @date 2026-12-13
 * @description 使用后端包内检索器和内存候选验证分词、排序和前五条截断，不连接数据库或模型。
 */
public final class RagProbe {
    private static final ObjectMapper JSON = new ObjectMapper();

    private RagProbe() {
    }

    public static void main(String[] args) throws Exception {
        ArrayNode rows = JSON.createArrayNode();
        for (JsonNode job : JSON.readTree(Path.of(args[0]).toFile())) {
            var retriever = new PublishedPassageRetriever(mapper(job.required("passages")), JSON);
            var recall = retriever.retrieve(1L, job.required("at").asInt(), job.required("question").asText());
            rows.addObject().put("key", job.required("key").asText()).set("retrieval", JSON.valueToTree(recall));
        }
        JSON.writeValue(Path.of(args[1]).toFile(), rows);
    }

    private static PublishedPassageMapper mapper(JsonNode passages) {
        Class<PublishedPassageMapper> type = PublishedPassageMapper.class;
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type},
                (proxy, method, args) -> {
                    if (!"searchTop".equals(method.getName())) {
                        throw new UnsupportedOperationException(method.getName());
                    }
                    return search(passages, (int) args[1], JSON.readTree((String) args[2]), (int) args[4]);
                }));
    }

    private static List<Hit> search(JsonNode passages, int at, JsonNode terms, int limit) {
        List<Hit> hits = new ArrayList<>();
        for (JsonNode row : passages) {
            int chapter = row.required("chapter").asInt();
            String text = row.required("text").asText();
            int score = 0;
            for (JsonNode term : terms) {
                String word = term.asText();
                if (text.contains(word)) {
                    int length = word.codePointCount(0, word.length());
                    score += length * length;
                }
            }
            if (score > 0 && chapter <= at) {
                hits.add(new Hit(1L, 1L, chapter, chapter, chapter, 1, 0, text.length(), text, score));
            }
        }
        return hits.stream().sorted(Comparator.comparingInt(Hit::score).reversed()
                .thenComparing(Comparator.comparingInt(Hit::chapterNo).reversed())).limit(limit).toList();
    }
}
