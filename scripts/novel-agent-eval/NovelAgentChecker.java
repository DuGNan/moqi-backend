import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;

import com.dugnan.moqi.chapter.policy.ChapterReplyGrounding;
import com.dugnan.moqi.config.service.UserConfigService;
import com.dugnan.moqi.config.service.impl.UserConfigServiceImpl;
import com.dugnan.moqi.credential.CredentialCipher;
import com.dugnan.moqi.credential.EnvironmentCredentialKeyRing;
import com.dugnan.moqi.credential.LlmCredentialService;
import com.dugnan.moqi.llm.DefaultLlmProviderFactory;
import com.dugnan.moqi.llm.LlmCallContext;
import com.dugnan.moqi.llm.LlmCallObservationService;
import com.dugnan.moqi.llm.LlmExecutionConfig;
import com.dugnan.moqi.llm.LlmMessage;
import com.dugnan.moqi.llm.LlmOptions;
import com.dugnan.moqi.llm.LlmProvider;
import com.dugnan.moqi.llm.LlmProviderFactory;
import com.dugnan.moqi.llm.LlmRequest;
import com.dugnan.moqi.llm.LlmRole;
import com.dugnan.moqi.llm.LlmStreamEvent;
import com.dugnan.moqi.llm.LlmStreamResult;
import com.dugnan.moqi.llm.LlmStreamStatus;
import com.dugnan.moqi.llm.ModelTaskRole;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.Banner;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * @author dgn
 * @date 2026-12-02
 * @description 在隔离数据库中单独运行真实产品的编号证据检查，保留校验前后文本和调用标识。
 */
public class NovelAgentChecker {

    protected record Review(String template, LlmRequest request, UnaryOperator<String> revise) {
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    @MapperScan({"com.dugnan.moqi.config.mapper", "com.dugnan.moqi.credential.mapper",
            "com.dugnan.moqi.chapter.mapper", "com.dugnan.moqi.llm.mapper"})
    @Import({UserConfigServiceImpl.class, LlmCredentialService.class, EnvironmentCredentialKeyRing.class,
            CredentialCipher.class, DefaultLlmProviderFactory.class, LlmCallObservationService.class})
    static class DiagnosticConfig {
    }

    public static void main(String[] args) throws Exception {
        new NovelAgentChecker().run(args, "legacy");
    }

    protected final void run(String[] args, String mode) throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        JsonNode input = mapper.readTree(Path.of(args[0]).toFile());
        if (!mode.equals(input.path("checkerMode").asText("legacy"))) {
            throw new IllegalArgumentException("checker mode mismatch");
        }
        Map<String, Object> output = new LinkedHashMap<>();
        output.put("mode", "isolated_product_checker");
        output.put("checkerMode", mode);
        try (ConfigurableApplicationContext ctx = new SpringApplicationBuilder(DiagnosticConfig.class)
                .web(WebApplicationType.NONE).bannerMode(Banner.Mode.OFF)
                .run("--spring.flyway.enabled=false", "--spring.sql.init.mode=never")) {
            String db = ctx.getBean(JdbcTemplate.class).queryForObject("SELECT DATABASE()", String.class);
            if (!input.path("database").asText().equals(db)) {
                throw new IllegalStateException("isolated database does not match mapping");
            }
            LlmExecutionConfig config = ctx.getBean(UserConfigService.class)
                    .requireAvailableExecutionConfig(ModelTaskRole.EVALUATION_REASONING);
            if (!input.path("provider").asText().equals(config.descriptor().provider())
                    || !input.path("model").asText().equals(config.descriptor().model())
                    || input.path("configVersion").asInt(-1) != config.descriptor().configVersion()) {
                throw new IllegalStateException("model configuration drift");
            }
            execute(ctx, config, input, mapper, output);
        } catch (Exception error) {
            output.put("status", "evaluator_failed");
            output.put("errorClass", error.getClass().getSimpleName());
            if (error instanceof IllegalStateException
                    && ("isolated database does not match mapping".equals(error.getMessage())
                    || "model configuration drift".equals(error.getMessage()))) {
                output.put("reason", error.getMessage());
            }
            if ("StructuredOutputException".equals(error.getClass().getSimpleName())) {
                output.put("reason", error.getMessage());
            }
        }
        Files.writeString(Path.of(args[1]), mapper.writeValueAsString(output), StandardCharsets.UTF_8);
    }

    protected Review compile(String draft, List<LlmMessage> sources, int budget, ObjectMapper mapper) {
        return new Review("chapter-reply-grounding-v3",
                ChapterReplyGrounding.request(sources, draft, budget, false, true),
                raw -> ChapterReplyGrounding.apply(draft, raw, sources, mapper, true));
    }

    private void execute(ConfigurableApplicationContext ctx, LlmExecutionConfig config, JsonNode input,
            ObjectMapper mapper, Map<String, Object> output) throws Exception {
        List<LlmMessage> sources = new ArrayList<>();
        for (JsonNode source : input.path("sources")) {
            sources.add(new LlmMessage(LlmRole.valueOf(source.path("role").asText()), source.path("text").asText()));
        }
        String draft = input.path("candidate").asText();
        int budget = Math.min(input.path("outputTokens").asInt(), ChapterReplyGrounding.OUTPUT_TOKENS);
        Review review = compile(draft, sources, budget, mapper);
        LlmRequest compiled = review.request();
        output.put("template", review.template());
        LlmOptions options = compiled.options();
        LlmRequest request = new LlmRequest(compiled.messages(), new LlmOptions(options.maxOutputTokens(),
                options.temperature(), options.stopSequences(), options.responseFormat(),
                !Boolean.FALSE.equals(config.runtimeConfig().thinkingEnabled())));
        output.put("request", request);
        LlmProvider provider = ctx.getBean(LlmProviderFactory.class).createObserved(config,
                LlmCallContext.builder("novel_agent_eval", "review_reply")
                        .logicalCallId(input.path("key").asText()).promptTemplateVersion(review.template())
                        .build());
        StringBuilder raw = new StringBuilder();
        LlmStreamResult response = provider.stream(request, event -> {
            if (event instanceof LlmStreamEvent.TextDelta delta && delta.text() != null) {
                raw.append(delta.text());
            }
        }).await();
        output.put("metadata", response.metadata());
        output.put("streamStatus", response.status());
        output.put("rawJudgment", raw.toString());
        if (response.status() != LlmStreamStatus.COMPLETED) {
            output.put("error", response.error());
            output.put("status", "evaluator_failed");
            return;
        }
        if (response.metadata() != null && ("length".equalsIgnoreCase(response.metadata().finishReason())
                || "max_tokens".equalsIgnoreCase(response.metadata().finishReason()))) {
            output.put("error", "truncated_response");
            output.put("status", "evaluator_failed");
            return;
        }
        output.put("displayed", review.revise().apply(raw.toString()));
        output.put("status", "collected");
    }
}
