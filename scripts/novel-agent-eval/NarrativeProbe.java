import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import com.dugnan.moqi.chapter.interaction.DiscussionInteractionCodec.StructuredOutputException;
import com.dugnan.moqi.chapter.policy.ChapterReplyGrounding;
import com.dugnan.moqi.llm.LlmMessage;
import com.dugnan.moqi.llm.LlmRole;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * @author dgn
 * @date 2026-12-28
 * @description 离线核对独立检查入口的请求编译、编号校验和修订应用，不调用模型或数据库。
 */
public final class NarrativeProbe {
    private NarrativeProbe() {
    }

    public static void main(String[] args) throws java.io.IOException {
        ObjectMapper mapper = new ObjectMapper();
        ArrayNode results = mapper.createArrayNode();
        for (JsonNode job : mapper.readTree(Path.of(args[0]).toFile())) {
            List<LlmMessage> sources = new ArrayList<>();
            for (JsonNode source : job.get("sources")) {
                sources.add(new LlmMessage(LlmRole.valueOf(source.get("role").asText()), source.get("text").asText()));
            }
            String candidate = job.get("candidate").asText();
            String raw = job.get("raw").asText();
            ObjectNode result = results.addObject();
            result.put("id", job.get("id").asText());
            result.set("messages", mapper.valueToTree(ChapterReplyGrounding.request(
                    sources, candidate, ChapterReplyGrounding.OUTPUT_TOKENS, false, true).messages()));
            try {
                result.put("displayed", ChapterReplyGrounding.apply(candidate, raw, sources, mapper, true));
                result.put("rejected", false);
            } catch (StructuredOutputException exception) {
                result.putNull("displayed");
                result.put("rejected", true);
                result.put("reason", exception.getMessage());
            }
        }
        Files.write(Path.of(args[1]), mapper.writeValueAsBytes(results));
    }
}
