package com.dugnan.moqi.llm;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * @author dgn
 * @date 2026-07-22
 * @description 使用本机 HTTP 服务验证真实 DeepSeekApi 请求和安全错误映射。
 */
class DeepSeekLlmProviderTest {

    private static final String TEST_API_KEY = "test-only-provider-key";
    private static final String MODEL = "deepseek-flash";
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    private HttpServer server;

    @AfterEach
    void stopServer() {
        if (server != null) {
            server.stop(0);
        }
    }

    /**
     * 验证路径、Bearer、模型、64 token 和普通 content 成功响应。
     */
    @Test
    void sendsExpectedConnectionTestRequestAndAcceptsContent() throws Exception {
        AtomicReference<String> authorization = new AtomicReference<>();
        AtomicReference<JsonNode> requestBody = new AtomicReference<>();
        start(exchange -> {
            authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            requestBody.set(OBJECT_MAPPER.readTree(exchange.getRequestBody()));
            json(exchange, 200, completion("OK", null));
        });

        provider(Duration.ofSeconds(2)).testConnection();

        assertThat(authorization.get()).isEqualTo("Bearer " + TEST_API_KEY);
        assertThat(requestBody.get().get("model").asText()).isEqualTo(MODEL);
        assertThat(requestBody.get().get("max_tokens").asInt()).isEqualTo(64);
        assertThat(requestBody.get().get("messages").get(0).get("content").asText())
                .isEqualTo("仅回复 OK");
    }

    /**
     * 验证只有 reasoning_content 时也视为合法响应。
     */
    @Test
    void acceptsReasoningContent() throws Exception {
        start(exchange -> json(exchange, 200, completion(null, "OK")));

        provider(Duration.ofSeconds(2)).testConnection();
    }

    /**
     * 验证 HTTP 状态只映射为固定安全错误。
     */
    @Test
    void mapsHttpStatusToSafeErrors() throws Exception {
        assertStatusError(401, LlmProviderError.AUTHENTICATION);
        assertStatusError(403, LlmProviderError.AUTHENTICATION);
        assertStatusError(429, LlmProviderError.RATE_LIMITED);
        assertStatusError(400, LlmProviderError.REQUEST_REJECTED);
        assertStatusError(503, LlmProviderError.SERVICE_UNAVAILABLE);
    }

    /**
     * 验证非法 JSON 和空内容映射为响应格式异常。
     */
    @Test
    void mapsMalformedOrEmptyResponseToInvalidResponse() throws Exception {
        start(exchange -> json(exchange, 200, "not-json"));
        assertProviderError(provider(Duration.ofSeconds(2)), LlmProviderError.INVALID_RESPONSE);
        stopServer();
        server = null;

        start(exchange -> json(exchange, 200, completion("", "")));
        assertProviderError(provider(Duration.ofSeconds(2)), LlmProviderError.INVALID_RESPONSE);
        stopServer();
        server = null;

        start(exchange -> json(exchange, 200,
                "{\"id\":\"test\",\"object\":\"chat.completion\","
                        + "\"created\":1,\"model\":\"deepseek-v4-flash\",\"choices\":[null]}"));
        assertProviderError(provider(Duration.ofSeconds(2)), LlmProviderError.INVALID_RESPONSE);
    }

    /**
     * 验证格式失败诊断只保留受限摘要，不记录完整模型输出。
     */
    @Test
    void summarizesInvalidJsonContentWithoutLoggingTheWholeResponse() {
        String content = "{\"opening\":\"" + "a".repeat(100) + "\",\"ending\":\"tail\"}";

        String summary = DeepSeekLlmProvider.summarizeInvalidJsonContent(content);

        assertThat(summary).contains("length=130", "head=");
        assertThat(summary).contains("tail");
        assertThat(summary).doesNotContain(content);
    }

    /**
     * 验证读取超时不会暴露底层 URL 或密钥。
     */
    @Test
    void mapsReadTimeoutToSafeTimeout() throws Exception {
        start(exchange -> {
            try {
                Thread.sleep(500);
                json(exchange, 200, completion("OK", null));
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
            }
        });

        assertProviderError(provider(Duration.ofMillis(50)), LlmProviderError.TIMEOUT);
    }

    /**
     * 验证未建立 HTTP 响应的断连映射为网络错误。
     */
    @Test
    void mapsDisconnectedServerToNetworkError() throws Exception {
        start(HttpExchange::close);

        assertProviderError(provider(Duration.ofSeconds(2)), LlmProviderError.NETWORK);
    }

    /**
     * 验证 DeepSeek SSE 文本增量按上游到达顺序转发给调用方。
     */
    @Test
    void streamsTextDeltasInArrivalOrder() throws Exception {
        AtomicReference<String> authorization = new AtomicReference<>();
        AtomicReference<JsonNode> requestBody = new AtomicReference<>();
        start(exchange -> {
            authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            requestBody.set(OBJECT_MAPPER.readTree(exchange.getRequestBody()));
            eventStream(exchange,
                    "data: {\"choices\":[{\"delta\":{\"reasoning_content\":\"私有分析\"}}]}\n\n"
                            + "data: {\"id\":\"stream-test\",\"choices\":[{\"delta\":{\"content\":\"你好\"}}]}\n\n"
                            + "data: {\"id\":\"stream-test\",\"choices\":[{\"delta\":{\"content\":\"，墨契\"}}]}\n\n"
                            + "data: {\"id\":\"stream-test\",\"model\":\"deepseek-flash\","
                            + "\"choices\":[{\"delta\":{\"content\":\"\"},\"finish_reason\":\"stop\"}],"
                            + "\"usage\":{\"prompt_tokens\":7,\"completion_tokens\":3,\"total_tokens\":10,\"completion_tokens_details\":{\"reasoning_tokens\":2}}}\n\n"
                            + "data: [DONE]\n\n");
        });
        List<LlmStreamEvent> events = new ArrayList<>();

        LlmStreamResult result = provider(Duration.ofSeconds(2))
                .stream(request(128), events::add)
                .await();

        assertThat(authorization.get()).isEqualTo("Bearer " + TEST_API_KEY);
        assertThat(requestBody.get().get("stream").asBoolean()).isTrue();
        assertThat(requestBody.get().get("model").asText()).isEqualTo(MODEL);
        assertThat(requestBody.get().get("max_tokens").asInt()).isEqualTo(128);
        assertThat(requestBody.get().path("thinking").path("type").asText())
                .isEqualTo("disabled");
        assertThat(result.status()).isEqualTo(LlmStreamStatus.COMPLETED);
        assertThat(events.stream()
                .filter(LlmStreamEvent.TextDelta.class::isInstance)
                .map(LlmStreamEvent.TextDelta.class::cast)
                .map(LlmStreamEvent.TextDelta::text))
                .containsExactly("你好", "，墨契");
        assertThat(events).anyMatch(LlmStreamEvent.Metadata.class::isInstance);
        assertThat(events).anyMatch(LlmStreamEvent.Completed.class::isInstance);
        assertThat(result.metadata().totalTokens()).isEqualTo(10);
        assertThat(result.metadata().reasoningTokens()).isEqualTo(2);
    }

    /**
     * 验证配置对象字符串表示不会泄露 API Key。
     */
    @Test
    void masksApiKeyInProviderConfigToString() {
        LlmProviderRuntimeConfig config = new LlmProviderRuntimeConfig(
                "deepseek", "https://api.deepseek.com", TEST_API_KEY, MODEL);

        assertThat(config.toString())
                .contains("apiKey=****")
                .doesNotContain(TEST_API_KEY);
    }

    private void assertStatusError(int status, LlmProviderError expected) throws Exception {
        start(exchange -> json(exchange, status, "upstream-body-must-not-leak"));
        assertProviderError(provider(Duration.ofSeconds(2)), expected);
        stopServer();
        server = null;
    }

    private void assertProviderError(DeepSeekLlmProvider provider, LlmProviderError expected) {
        assertThatThrownBy(provider::testConnection)
                .isInstanceOf(LlmProviderException.class)
                .satisfies(throwable -> {
                    LlmProviderException exception = (LlmProviderException) throwable;
                    assertThat(exception.getError()).isEqualTo(expected);
                    assertThat(exception.getMessage()).isEqualTo(expected.safeMessage());
                    assertThat(exception.getMessage()).doesNotContain(TEST_API_KEY, "upstream-body");
                });
    }

    private DeepSeekLlmProvider provider(Duration readTimeout) {
        LlmProviderRuntimeConfig config =
                new LlmProviderRuntimeConfig("deepseek", baseUrl(), TEST_API_KEY, MODEL);
        return new DeepSeekLlmProvider(config, Duration.ofSeconds(1), readTimeout);
    }

    /**
     * 验证多轮顺序、通用选项、JSON object 与完整响应元数据。
     */
    @Test
    void generatesStructuredResponseWithMetadata() throws Exception {
        AtomicReference<JsonNode> requestBody = new AtomicReference<>();
        start(exchange -> {
            requestBody.set(OBJECT_MAPPER.readTree(exchange.getRequestBody()));
            json(exchange, 200, completion("{\"answer\":\"OK\"}", null));
        });
        LlmRequest request = new LlmRequest(
                request(128).messages(),
                new LlmOptions(128, 0.5, List.of("停止"), LlmResponseFormat.JSON_OBJECT));

        LlmResponse response = provider(Duration.ofSeconds(2)).generate(request);

        assertThat(requestBody.get().get("messages"))
                .extracting(node -> node.get("role").asText())
                .containsExactly("system", "user", "assistant", "user");
        assertThat(requestBody.get().get("temperature").asDouble()).isEqualTo(0.5);
        assertThat(requestBody.get().get("stop").get(0).asText()).isEqualTo("停止");
        assertThat(requestBody.get().get("response_format").get("type").asText())
                .isEqualTo("json_object");
        assertThat(requestBody.get().path("thinking").path("type").asText())
                .isEqualTo("disabled");
        assertThat(response.structuredContent().get("answer").asText()).isEqualTo("OK");
        assertThat(response.metadata().provider()).isEqualTo("deepseek");
        assertThat(response.metadata().model()).isEqualTo(MODEL);
        assertThat(response.metadata().finishReason()).isEqualTo("stop");
        assertThat(response.metadata().inputTokens()).isEqualTo(7);
        assertThat(response.metadata().outputTokens()).isEqualTo(3);
        assertThat(response.metadata().totalTokens()).isEqualTo(10);
        assertThat(response.metadata().providerRequestId()).isEqualTo("test-response");
    }

    @Test
    void enablesThinkingOnlyWhenExplicitlyRequested() throws Exception {
        AtomicReference<JsonNode> requestBody = new AtomicReference<>();
        start(exchange -> {
            requestBody.set(OBJECT_MAPPER.readTree(exchange.getRequestBody()));
            json(exchange, 200, completion("{\"answer\":\"OK\"}", null));
        });
        var options = new LlmOptions(128, null, List.of(), LlmResponseFormat.JSON_OBJECT, true);
        provider(Duration.ofSeconds(2)).generate(new LlmRequest(request(128).messages(), options));
        assertThat(requestBody.get().path("thinking").path("type").asText()).isEqualTo("enabled");
        assertThat(OBJECT_MAPPER.valueToTree(LlmOptions.defaults()).has("thinkingEnabled")).isFalse();
    }

    /**
     * 验证能力声明只包含当前实现实际接入的能力。
     */
    @Test
    void declaresImplementedCapabilities() throws Exception {
        start(exchange -> json(exchange, 200, completion("OK", null)));

        LlmProviderCapabilities capabilities = provider(Duration.ofSeconds(2)).capabilities();

        assertThat(capabilities.streaming()).isTrue();
        assertThat(capabilities.structuredOutput()).isTrue();
        assertThat(capabilities.toolCalling()).isTrue();
        assertThat(capabilities.maxContextTokens()).isEqualTo(1_000_000);
        assertThat(capabilities.maxOutputTokens()).isEqualTo(384_000);
    }

    @Test
    void acceptsToolOnlyCompletionAndCorrelatesTheResultWithoutHiddenFields() throws Exception {
        List<JsonNode> requests = new ArrayList<>();
        start(exchange -> {
            requests.add(OBJECT_MAPPER.readTree(exchange.getRequestBody()));
            json(exchange, 200, requests.size() == 1 ? """
                    {"id":"r1","model":"deepseek-flash","choices":[{"index":0,"finish_reason":"tool_calls",
                    "message":{"role":"assistant","content":null,"reasoning_content":"不保留",
                    "tool_calls":[{"id":"a","type":"function","function":{"name":"search","arguments":"{}"}}]}}]}
                    """ : completion("已查到", null));
        });
        LlmProvider client = provider(Duration.ofSeconds(2));
        LlmRequest first = lookup(Duration.ofSeconds(2));
        LlmResponse response = client.generate(first);
        assertThat(response.toolCalls()).containsExactly(new LlmToolCall("a", "search", "{}"));
        assertThat(response.content()).isNull();
        List<LlmMessage> history = new ArrayList<>(first.messages());
        history.add(LlmMessage.calls(response.toolCalls()));
        history.add(LlmMessage.result("a", "第三章提到了老家。"));
        assertThat(client.generate(new LlmRequest(history, first.options())).content()).isEqualTo("已查到");
        assertThat(requests.get(0).at("/tools/0/function/name").textValue()).isEqualTo("search");
        assertThat(requests.get(1).at("/messages/1/tool_calls/0/id").textValue()).isEqualTo("a");
        assertThat(requests.get(1).at("/messages/2/tool_call_id").textValue()).isEqualTo("a");
        assertThat(requests.get(1).at("/messages/2/role").textValue()).isEqualTo("tool");
        assertThat(requests.get(1).toString()).doesNotContain("不保留", "reasoning_content");
        assertThatThrownBy(() -> client.generate(new LlmRequest(
                List.of(LlmMessage.result("old", "无来源")), first.options())))
                .isInstanceOf(LlmProviderException.class);
    }

    @Test
    void assemblesInterleavedFunctionArgumentsWithoutRenderingThem() throws Exception {
        start(exchange -> eventStream(exchange, """
                data: {"choices":[{"delta":{"content":"准备查找"}}]}

                data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"a","type":"function",\
                "function":{"name":"search","arguments":"{"}},{"index":1,"id":"b","type":"function",\
                "function":{"name":"search","arguments":"{}"}}]}}]}

                data: {"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":"}"}}]}}]}

                data: {"choices":[{"delta":{},"finish_reason":"tool_calls"}]}

                data: {"choices":[],"usage":{"prompt_tokens":8,"completion_tokens":2,"total_tokens":10}}

                data: [DONE]

                """));
        List<LlmStreamEvent> emitted = new ArrayList<>();
        LlmStreamResult result = provider(Duration.ofSeconds(2)).stream(lookup(Duration.ofSeconds(5)), emitted::add)
                .await();
        assertThat(result.status()).isEqualTo(LlmStreamStatus.COMPLETED);
        assertThat(result.metadata().totalTokens()).isEqualTo(10);
        assertThat(emitted).noneMatch(LlmStreamEvent.TextDelta.class::isInstance);
        assertThat(emitted).containsOnlyOnce(new LlmStreamEvent.ToolCalls(
                List.of(new LlmToolCall("a", "search", "{}"), new LlmToolCall("b", "search", "{}"))));
    }

    @Test
    void preservesOrdinaryTextWhenTheModelDeclinesTheTools() throws Exception {
        start(exchange -> eventStream(exchange, """
                data: {"choices":[{"delta":{"content":"无需"}}]}

                data: {"choices":[{"delta":{"content":"补查"},"finish_reason":"stop"}]}

                data: [DONE]

                """));
        var events = new ArrayList<LlmStreamEvent>();
        var result = provider(Duration.ofSeconds(2)).stream(lookup(Duration.ofSeconds(3)), events::add).await();
        assertThat(result.status()).isEqualTo(LlmStreamStatus.COMPLETED);
        assertThat(events).containsOnlyOnce(new LlmStreamEvent.TextDelta("无需补查"));
        assertThat(events).noneMatch(LlmStreamEvent.ToolCalls.class::isInstance);
    }

    @Test
    void rejectsIncompleteToolCallsAndUnrequestedFunctions() throws Exception {
        start(exchange -> eventStream(exchange, """
                data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"a","type":"function",\
                "function":{"name":"search","arguments":"{"}}]},"finish_reason":"length"}]}

                data: [DONE]

                """));
        LlmProvider client = provider(Duration.ofSeconds(2));
        List<LlmStreamEvent> emitted = new ArrayList<>();
        LlmRequest request = lookup(Duration.ofSeconds(3));
        assertThat(client.stream(request, emitted::add).await().error()).isEqualTo(LlmProviderError.INVALID_RESPONSE);
        assertThat(emitted).noneMatch(LlmStreamEvent.ToolCalls.class::isInstance);
        assertThatThrownBy(() -> new DeepSeekToolProtocol().finish(false, "tool_calls"))
                .isInstanceOf(LlmProviderException.class);
    }

    @Test
    void limitsTheWholeToolRoundIncludingTimeToFirstByte() throws Exception {
        start(exchange -> {
            Thread.sleep(500);
            eventStream(exchange, "data: [DONE]\n\n");
        });
        LlmStreamResult result = provider(Duration.ofSeconds(2))
                .stream(lookup(Duration.ofMillis(75)), ignored -> { }).await();
        assertThat(result.error()).isEqualTo(LlmProviderError.TIMEOUT);
    }

    private LlmRequest lookup(Duration timeout) {
        return new LlmRequest(List.of(new LlmMessage(LlmRole.USER, "查证出处")),
                new LlmOptions(128, null, List.of(), LlmResponseFormat.TEXT, false),
                List.of(new LlmTool("search", "查询生效原文", Map.of("type", "object"))), timeout);
    }

    /**
     * 验证调用方可在首个 token 之前主动取消 Reactor 上游订阅。
     */
    @Test
    void cancelsStreamBeforeFirstToken() throws Exception {
        start(exchange -> {
            try {
                Thread.sleep(500);
                eventStream(exchange,
                        "data: {\"id\":\"late\",\"choices\":[{\"delta\":{\"content\":\"迟到\"}}]}\n\n"
                                + "data: [DONE]\n\n");
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
            }
        });

        LlmStreamCall call = provider(Duration.ofSeconds(2)).stream(request(128), ignored -> {
        });
        boolean isFirstCancellation = call.cancel();

        assertThat(isFirstCancellation).isTrue();
        assertThat(call.await().status()).isEqualTo(LlmStreamStatus.CANCELED);
        assertThat(call.isDone()).isTrue();
    }

    private LlmRequest request(Integer maxTokens) {
        return new LlmRequest(
                List.of(
                        new LlmMessage(LlmRole.SYSTEM, "系统提示"),
                        new LlmMessage(LlmRole.USER, "第一问"),
                        new LlmMessage(LlmRole.ASSISTANT, "第一答"),
                        new LlmMessage(LlmRole.USER, "用户问题")),
                new LlmOptions(
                        maxTokens,
                        0.5,
                        List.of("停止"),
                        LlmResponseFormat.TEXT));
    }

    @Test
    void embeddingDeadlineCoversDelayedResponseBody() throws Exception {
        start("/embeddings", exchange -> {
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, 0);
            try {
                exchange.getResponseBody().write(' ');
                exchange.getResponseBody().flush();
                Thread.sleep(300);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } finally {
                exchange.close();
            }
        });
        var config = new LlmProviderRuntimeConfig("deepseek", baseUrl() + "/", TEST_API_KEY, "vector", false, true, null);
        var request = new LlmEmbeddingRequest(List.of("测试"), null, Duration.ofMillis(100));
        assertThatThrownBy(() -> new DeepSeekLlmProvider(config).embed(request))
                .isInstanceOfSatisfying(LlmProviderException.class,
                        error -> assertThat(error.getError()).isEqualTo(LlmProviderError.TIMEOUT));
    }

    @Test
    void alignsBatchedVectorsAndRejectsMalformedCoordinates() throws Exception {
        AtomicReference<JsonNode> request = new AtomicReference<>();
        AtomicReference<String> body = new AtomicReference<>("""
                {"data":[{"index":1,"embedding":[0,1]},{"index":0,"embedding":[1,0]}],
                 "usage":{"prompt_tokens":7,"total_tokens":7},"id":"vector-call"}
                """);
        start("/embeddings", exchange -> {
            request.set(OBJECT_MAPPER.readTree(exchange.getRequestBody()));
            json(exchange, 200, body.get());
        });
        var config = new LlmProviderRuntimeConfig("deepseek", baseUrl(), TEST_API_KEY, "vector", false, true, null);
        var provider = new DeepSeekLlmProvider(config);
        var batch = new LlmEmbeddingRequest(List.of("春", "秋"), 2);
        var response = provider.embed(batch);
        assertThat(request.get().path("input")).hasSize(2);
        assertThat(request.get().path("dimensions").asInt()).isEqualTo(2);
        assertThat(response.embeddings().get(0)).containsExactly(1, 0);
        assertThat(response.metadata().totalTokens()).isEqualTo(7);
        String valid = body.get();
        for (String invalid : List.of(valid.replace("[1,0]", "[1]"), valid.replace("[1,0]", "[1e999,0]"),
                valid.replace("[1,0]", "[NaN,0]"), valid.replace("\"index\":1", "\"index\":0"))) {
            body.set(invalid);
            assertThatThrownBy(() -> provider.embed(batch)).isInstanceOfSatisfying(LlmProviderException.class,
                    error -> assertThat(error.getError()).isEqualTo(LlmProviderError.INVALID_RESPONSE));
        }
    }

    @Test
    void validatesEmbeddingEndpointWithVectorProbe() throws Exception {
        start("/embeddings", exchange -> json(exchange, 200, "{\"data\":[{\"embedding\":[0.25,0.75]}]}"));
        var config = new LlmProviderRuntimeConfig("deepseek", baseUrl(), TEST_API_KEY, "embedding-test", false, true, null);
        new DeepSeekLlmProvider(config).testConnection();
    }

    @Test
    void forwardsOnlyConfiguredEffortAndCapturesUsageWhenNoAnswerFits() throws Exception {
        AtomicReference<JsonNode> sent = new AtomicReference<>();
        start(exchange -> {
            sent.set(OBJECT_MAPPER.readTree(exchange.getRequestBody()));
            var response = OBJECT_MAPPER.readTree(completion(null, "不返回给作者的推理"));
            ((com.fasterxml.jackson.databind.node.ObjectNode) response.path("usage"))
                    .putObject("completion_tokens_details").put("reasoning_tokens", 3);
            json(exchange, 200, response.toString());
        });
        var config = new LlmProviderRuntimeConfig("deepseek", baseUrl(), TEST_API_KEY, MODEL, true, false, "low");
        assertThatThrownBy(() -> new DeepSeekLlmProvider(config).generate(request(128)))
                .isInstanceOfSatisfying(LlmProviderException.class,
                        error -> {
                            assertThat(error).isInstanceOf(LlmProviderException.EmptyCompletionException.class);
                            assertThat(error.metadata().reasoningTokens()).isEqualTo(3);
                        });
        assertThat(sent.get().path("reasoning_effort").asText()).isEqualTo("low");
    }

    private void start(ThrowingHandler handler) throws IOException {
        start("/chat/completions", handler);
    }

    private void start(String endpoint, ThrowingHandler handler) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(endpoint, exchange -> {
            try {
                handler.handle(exchange);
            } catch (Exception exception) {
                exchange.close();
            }
        });
        server.start();
    }

    private String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private String completion(String content, String reasoningContent) throws Exception {
        var root = OBJECT_MAPPER.createObjectNode();
        root.put("id", "test-response");
        root.put("object", "chat.completion");
        root.put("created", 1);
        root.put("model", MODEL);
        var message = root.putArray("choices").addObject()
                .put("index", 0)
                .put("finish_reason", "stop")
                .putObject("message")
                .put("role", "assistant");
        if (content == null) {
            message.putNull("content");
        } else {
            message.put("content", content);
        }
        if (reasoningContent != null) {
            message.put("reasoning_content", reasoningContent);
        }
        root.putObject("usage")
                .put("prompt_tokens", 7)
                .put("completion_tokens", 3)
                .put("total_tokens", 10);
        return OBJECT_MAPPER.writeValueAsString(root);
    }

    private void json(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    private void eventStream(HttpExchange exchange, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
        exchange.sendResponseHeaders(200, 0);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    @FunctionalInterface
    private interface ThrowingHandler {
        void handle(HttpExchange exchange) throws Exception;
    }
}
