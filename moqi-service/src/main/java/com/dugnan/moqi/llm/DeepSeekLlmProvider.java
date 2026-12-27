package com.dugnan.moqi.llm;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.deepseek.api.DeepSeekApi.ChatCompletion;
import org.springframework.ai.deepseek.api.DeepSeekApi.ChatCompletionChunk;
import org.springframework.ai.deepseek.api.DeepSeekApi.ChatCompletionFinishReason;
import org.springframework.ai.deepseek.api.DeepSeekApi.ChatCompletionMessage;
import org.springframework.ai.deepseek.api.DeepSeekApi.ChatCompletionMessage.Role;
import org.springframework.ai.deepseek.api.DeepSeekApi.ChatCompletionRequest;
import org.springframework.ai.deepseek.api.DeepSeekApi.Usage;
import org.springframework.ai.deepseek.api.ResponseFormat;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.http.converter.HttpMessageConversionException;
import org.springframework.util.StringUtils;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientResponseException;

import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * @author dgn
 * @date 2026-07-27
 * @description 使用现有 Spring AI DeepSeekApi 实现 Provider V2 与可取消流式调用。
 */
public class DeepSeekLlmProvider implements LlmProvider {

    private static final Logger LOGGER = LoggerFactory.getLogger(DeepSeekLlmProvider.class);

    static final int CONNECTION_TEST_MAX_TOKENS = 64;
    private static final int MAX_STOP_SEQUENCES = 16;
    private static final int INVALID_RESPONSE_PREVIEW_LENGTH = 64;
    private static final int INVALID_RESPONSE_PREVIEW_PART_COUNT = 2;
    private static final int MAX_CONTEXT_TOKENS = 1_000_000;
    private static final int MAX_OUTPUT_TOKENS = 384_000;
    private static final String SSE_DONE = "[DONE]";
    private static final String CHAT_COMPLETIONS_PATH = "/chat/completions";
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration READ_TIMEOUT = Duration.ofSeconds(60);
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper()
            .disable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
    private static final LlmProviderCapabilities CAPABILITIES =
            new LlmProviderCapabilities(true, true, true, MAX_CONTEXT_TOKENS, MAX_OUTPUT_TOKENS);

    private final RestClient restClient;
    private final WebClient webClient;
    private final String model;
    private final Boolean defaultThinking;
    private final boolean embedding;
    private final Duration embeddingTimeout;
    private final HttpClient httpClient;
    private final URI embeddingUri;
    private final String authorization;
    private final String reasoningEffort;

    /**
     * 使用默认连接与读取超时创建 DeepSeek Provider。
     *
     * @param config 供应商运行时配置
     */
    public DeepSeekLlmProvider(LlmProviderRuntimeConfig config) {
        this(config, CONNECT_TIMEOUT, config.embedding() ? Duration.ofSeconds(15) : Boolean.TRUE.equals(config.thinkingEnabled())
                ? Duration.ofMinutes(3) : READ_TIMEOUT);
    }

    DeepSeekLlmProvider(
            LlmProviderRuntimeConfig config,
            Duration connectTimeout,
            Duration readTimeout) {
        this.httpClient = HttpClient.newBuilder().connectTimeout(connectTimeout).build();
        String base = config.baseUrl();
        this.embeddingUri = URI.create(base + (base.endsWith("/") ? "embeddings" : "/embeddings"));
        this.authorization = "Bearer " + config.apiKey();
        JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(httpClient);
        requestFactory.setReadTimeout(readTimeout);
        this.restClient = RestClient.builder()
                .baseUrl(config.baseUrl())
                .defaultHeader(HttpHeaders.AUTHORIZATION, "Bearer " + config.apiKey())
                .defaultHeader(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                .requestFactory(requestFactory)
                .defaultStatusHandler(new DeepSeekResponseErrorHandler())
                .build();
        this.webClient = WebClient.builder()
                .baseUrl(config.baseUrl())
                .defaultHeader(HttpHeaders.AUTHORIZATION, "Bearer " + config.apiKey())
                .defaultHeader(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                .build();
        this.model = config.model();
        this.defaultThinking = config.thinkingEnabled();
        this.embedding = config.embedding();
        this.embeddingTimeout = readTimeout;
        this.reasoningEffort = config.reasoningEffort();
    }

    @Override
    public LlmResponse generate(LlmRequest request) {
        return generate(request, content -> { });
    }

    @Override
    public LlmResponse generate(LlmRequest request, Consumer<String> rawOutput) {
        try {
            ResponseEntity<JsonNode> response =
                    restClient.post()
                            .uri(CHAT_COMPLETIONS_PATH)
                            .body(apiRequestBody(request, false))
                            .retrieve()
                            .toEntity(JsonNode.class);
            JsonNode raw = response.getBody();
            ChatCompletion body = raw == null ? null : OBJECT_MAPPER.convertValue(raw, ChatCompletion.class);
            if (body == null || body.choices() == null || body.choices().isEmpty()) {
                logInvalidStructuredResponse("empty_choices", null);
                throw new LlmProviderException(LlmProviderError.INVALID_RESPONSE);
            }
            ChatCompletion.Choice choice = body.choices().get(0);
            LlmResponseMetadata responseMetadata = metadata(body.id(), body.model(),
                    choice == null ? null : choice.finishReason(), body.usage(), reasoningTokens(raw));
            DeepSeekToolProtocol protocol = new DeepSeekToolProtocol();
            protocol.accept(raw.path("choices").path(0).path("message").path("tool_calls"), false);
            List<LlmToolCall> calls = protocol.finish(!request.tools().isEmpty(), responseMetadata.finishReason());
            if (!calls.isEmpty()) {
                return new LlmResponse(null, null, responseMetadata, calls);
            }
            if (choice == null || choice.message() == null
                    || !StringUtils.hasText(choice.message().content())) {
                logInvalidStructuredResponse("empty_content", null);
                if (choice != null && choice.message() != null && choice.finishReason() == ChatCompletionFinishReason.STOP) {
                    throw new LlmProviderException.EmptyCompletionException(responseMetadata);
                }
                throw new LlmProviderException(LlmProviderError.INVALID_RESPONSE, responseMetadata);
            }
            String content = choice.message().content();
            rawOutput.accept(content);
            try {
                return new LlmResponse(content, structuredContent(request, content), responseMetadata);
            } catch (LlmProviderException exception) {
                throw new LlmProviderException(exception.getError(), responseMetadata);
            }
        } catch (RuntimeException exception) {
            throw mapException(exception);
        }
    }

    @Override
    public LlmStreamCall stream(LlmRequest request, Consumer<LlmStreamEvent> consumer) {
        if (consumer == null) {
            throw new IllegalArgumentException("流式事件消费者不能为空");
        }
        try {
            DeepSeekStreamCall call = new DeepSeekStreamCall(consumer, !request.tools().isEmpty());
            Disposable disposable = streamChunks(request)
                    .doOnNext(call::onChunk)
                    .subscribe(ignored -> { }, call::onError, call::onComplete);
            call.bind(disposable);
            return call;
        } catch (RuntimeException exception) {
            throw mapException(exception);
        }
    }

    @Override
    public LlmProviderCapabilities capabilities() {
        return embedding ? new LlmProviderCapabilities(false, false, false, null, null) : CAPABILITIES;
    }

    @Override
    public void testConnection() {
        if (embedding) {
            testEmbeddingConnection();
            return;
        }
        LlmRequest request = new LlmRequest(
                List.of(new LlmMessage(LlmRole.USER, "仅回复 OK")),
                new LlmOptions(CONNECTION_TEST_MAX_TOKENS, null, List.of(), LlmResponseFormat.TEXT));
        try {
            ResponseEntity<ChatCompletion> response =
                    restClient.post()
                            .uri(CHAT_COMPLETIONS_PATH)
                            .body(apiRequestBody(request, false))
                            .retrieve()
                            .toEntity(ChatCompletion.class);
            ChatCompletion body = response.getBody();
            if (body == null || body.choices() == null || body.choices().isEmpty()) {
                throw new LlmProviderException(LlmProviderError.INVALID_RESPONSE);
            }
            ChatCompletion.Choice choice = body.choices().get(0);
            if (!hasConnectionTestContent(choice)) {
                throw new LlmProviderException(LlmProviderError.INVALID_RESPONSE);
            }
        } catch (RuntimeException exception) {
            throw mapException(exception);
        }
    }

    private void testEmbeddingConnection() {
        embed(new LlmEmbeddingRequest(List.of("连接检测")));
    }

    @Override
    public LlmEmbeddingResponse embed(LlmEmbeddingRequest request) {
        if (!embedding) {
            throw new LlmProviderException(LlmProviderError.UNSUPPORTED_CAPABILITY);
        }
        ObjectNode body = OBJECT_MAPPER.createObjectNode();
        body.put("model", model);
        body.set("input", OBJECT_MAPPER.valueToTree(request.inputs()));
        if (request.dimensions() != null) {
            body.put("dimensions", request.dimensions());
        }
        try {
            Duration timeout = request.timeout() != null && request.timeout().compareTo(embeddingTimeout) < 0
                    ? request.timeout() : embeddingTimeout;
            JsonNode result = sendEmbedding(body, timeout);
            return embeddingResponse(request, result);
        } catch (RuntimeException exception) {
            throw mapException(exception);
        }
    }

    private JsonNode sendEmbedding(ObjectNode body, Duration timeout) {
        HttpRequest request = HttpRequest.newBuilder(embeddingUri).timeout(timeout)
                .header(HttpHeaders.AUTHORIZATION, authorization)
                .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                .POST(HttpRequest.BodyPublishers.ofString(body.toString())).build();
        var pending = httpClient.sendAsync(request, HttpResponse.BodyHandlers.ofByteArray());
        try {
            // 限时涵盖响应体传输，不能仅依赖等待响应头的连接超时。
            HttpResponse<byte[]> response = pending.get(timeout.toNanos(), TimeUnit.NANOSECONDS);
            if (response.statusCode() >= HttpStatus.BAD_REQUEST.value()) {
                throw statusError(response.statusCode());
            }
            return OBJECT_MAPPER.readTree(response.body());
        } catch (InterruptedException interrupted) {
            pending.cancel(true);
            Thread.currentThread().interrupt();
            throw new LlmProviderException(LlmProviderError.NETWORK);
        } catch (TimeoutException expired) {
            pending.cancel(true);
            throw new LlmProviderException(LlmProviderError.TIMEOUT);
        } catch (ExecutionException failure) {
            throw mapException(failure.getCause());
        } catch (IOException malformed) {
            throw new LlmProviderException(LlmProviderError.INVALID_RESPONSE);
        }
    }

    private LlmEmbeddingResponse embeddingResponse(LlmEmbeddingRequest request, JsonNode result) {
        JsonNode data = result == null ? null : result.path("data");
        if (data == null || !data.isArray() || data.size() != request.inputs().size()) {
            throw new LlmProviderException(LlmProviderError.INVALID_RESPONSE);
        }
        float[][] aligned = new float[data.size()][];
        int dimensions = request.dimensions() == null ? data.get(0).path("embedding").size() : request.dimensions();
        boolean indexed = data.get(0).has("index");
        for (int i = 0; i < aligned.length; i++) {
            JsonNode item = data.get(i);
            JsonNode index = item.path("index");
            int position = indexed ? index.asInt(-1) : i;
            JsonNode vector = item.path("embedding");
            boolean invalidIndex = indexed && (!index.isIntegralNumber() || !index.canConvertToInt());
            boolean invalidSlot = position < 0 || position >= aligned.length || aligned[position] != null;
            boolean invalidVector = !vector.isArray() || vector.size() != dimensions;
            boolean invalidSize = dimensions < 1 || dimensions > LlmEmbeddingRequest.MAX_DIMENSIONS;
            if (item.has("index") != indexed || invalidIndex || invalidSlot || invalidVector || invalidSize) {
                throw new LlmProviderException(LlmProviderError.INVALID_RESPONSE);
            }
            float[] values = new float[dimensions];
            for (int j = 0; j < dimensions; j++) {
                JsonNode value = vector.get(j);
                values[j] = value.floatValue();
                if (!value.isNumber() || !Float.isFinite(values[j])) {
                    throw new LlmProviderException(LlmProviderError.INVALID_RESPONSE);
                }
            }
            aligned[position] = values;
        }
        JsonNode usage = result.path("usage");
        LlmResponseMetadata metadata = new LlmResponseMetadata("deepseek", result.path("model").asText(model),
                null, nullableInt(usage.path("prompt_tokens")), 0, nullableInt(usage.path("total_tokens")),
                result.path("id").asText(null));
        return new LlmEmbeddingResponse(List.of(aligned), dimensions, metadata);
    }

    private Integer nullableInt(JsonNode value) {
        return value.isIntegralNumber() && value.canConvertToInt() ? value.intValue() : null;
    }

    private boolean hasConnectionTestContent(ChatCompletion.Choice choice) {
        if (choice == null || choice.message() == null) {
            return false;
        }
        return StringUtils.hasText(choice.message().content())
                || StringUtils.hasText(choice.message().reasoningContent());
    }

    private ChatCompletionRequest apiRequest(LlmRequest request, boolean isStream) {
        if (request.options().stopSequences().size() > MAX_STOP_SEQUENCES) {
            throw new LlmProviderException(LlmProviderError.REQUEST_REJECTED);
        }
        List<ChatCompletionMessage> messages = new ArrayList<>();
        for (LlmMessage message : request.messages()) {
            messages.add(new ChatCompletionMessage(message.content(), role(message.role())));
        }
        LlmOptions options = request.options();
        return new ChatCompletionRequest(
                messages,
                model,
                null,
                options.maxOutputTokens(),
                null,
                responseFormat(options.responseFormat()),
                options.stopSequences().isEmpty() ? null : options.stopSequences(),
                isStream,
                options.temperature(),
                null,
                null,
                null,
                null,
                null);
    }

    private ObjectNode apiRequestBody(LlmRequest request, boolean isStream) {
        ObjectNode body = OBJECT_MAPPER.valueToTree(apiRequest(request, isStream));
        Boolean thinking = request.options().thinkingEnabled();
        if (thinking == null) {
            thinking = defaultThinking;
        }
        boolean toolMessages = request.messages().stream()
                .anyMatch(message -> message.role() == LlmRole.TOOL || !message.toolCalls().isEmpty());
        if (toolMessages || !request.tools().isEmpty()) {
            // 补查使用独立的非思考会话，不留存或伪造供应商要求回传的隐藏推理。
            if (embedding || Boolean.TRUE.equals(thinking)) {
                throw new LlmProviderException(LlmProviderError.UNSUPPORTED_CAPABILITY);
            }
            DeepSeekToolProtocol.write(body, request);
        }
        if (Boolean.TRUE.equals(thinking) && StringUtils.hasText(reasoningEffort)) {
            body.put("reasoning_effort", reasoningEffort);
        }
        if (isStream) {
            body.putObject("stream_options").put("include_usage", true);
        }
        body.putObject("thinking").put("type",
                Boolean.TRUE.equals(thinking) ? "enabled" : "disabled");
        return body;
    }

    private Flux<StreamChunk> streamChunks(LlmRequest request) {
        Flux<StreamChunk> chunks = webClient.post()
                .uri(CHAT_COMPLETIONS_PATH)
                .bodyValue(apiRequestBody(request, true))
                .retrieve()
                .bodyToFlux(String.class)
                .takeUntil(SSE_DONE::equals)
                .filter(content -> !SSE_DONE.equals(content))
                .map(this::parseStreamChunk);
        if (request.streamTimeout() == null) {
            return chunks;
        }
        // 限制整轮耗时，持续到达的碎片也不能延长查询时限。
        return chunks.takeUntilOther(Mono.delay(request.streamTimeout())
                .flatMap(ignored -> Mono.error(new LlmProviderException(LlmProviderError.TIMEOUT))));
    }

    private StreamChunk parseStreamChunk(String content) {
        try {
            JsonNode raw = OBJECT_MAPPER.readTree(content);
            JsonNode calls = raw.path("choices").path(0).path("delta").path("tool_calls");
            return new StreamChunk(OBJECT_MAPPER.treeToValue(raw, ChatCompletionChunk.class),
                    reasoningTokens(raw), calls);
        } catch (JsonProcessingException exception) {
            throw new LlmProviderException(LlmProviderError.INVALID_RESPONSE);
        }
    }

    private record StreamChunk(ChatCompletionChunk content, Integer reasoningTokens, JsonNode calls) { }

    private static Integer reasoningTokens(JsonNode raw) {
        JsonNode tokens = raw.path("usage").path("completion_tokens_details").path("reasoning_tokens");
        return tokens.isIntegralNumber() && tokens.canConvertToInt() ? tokens.intValue() : null;
    }

    private Role role(LlmRole role) {
        return Role.valueOf(role.name());
    }

    private ResponseFormat responseFormat(LlmResponseFormat responseFormat) {
        ResponseFormat.Type type = responseFormat == LlmResponseFormat.JSON_OBJECT
                ? ResponseFormat.Type.JSON_OBJECT
                : ResponseFormat.Type.TEXT;
        return ResponseFormat.builder().type(type).build();
    }

    private JsonNode structuredContent(LlmRequest request, String content) {
        if (request.options().responseFormat() != LlmResponseFormat.JSON_OBJECT) {
            return null;
        }
        try {
            JsonNode parsed = OBJECT_MAPPER.readTree(content);
            if (parsed == null || !parsed.isObject()) {
                logInvalidStructuredResponse("not_json_object", content);
                throw new LlmProviderException(LlmProviderError.INVALID_RESPONSE);
            }
            return parsed;
        } catch (JsonProcessingException exception) {
            logInvalidStructuredResponse(
                    "json_parse_error:" + exception.getClass().getSimpleName(), content);
            throw new LlmProviderException(LlmProviderError.INVALID_RESPONSE);
        }
    }

    private static void logInvalidStructuredResponse(String reason, String content) {
        LOGGER.warn("DeepSeek structured response invalid: reason={}, {}", reason,
                summarizeInvalidJsonContent(content));
    }

    static String summarizeInvalidJsonContent(String content) {
        if (!StringUtils.hasText(content)) {
            return "content=empty";
        }
        String normalized = content.replaceAll("\\s+", " ").trim();
        if (normalized.length()
                <= INVALID_RESPONSE_PREVIEW_LENGTH * INVALID_RESPONSE_PREVIEW_PART_COUNT) {
            return "length=" + content.length() + ", preview=" + normalized;
        }
        return "length=" + content.length()
                + ", head=" + normalized.substring(0, INVALID_RESPONSE_PREVIEW_LENGTH)
                + ", tail=" + normalized.substring(normalized.length() - INVALID_RESPONSE_PREVIEW_LENGTH);
    }

    private LlmResponseMetadata metadata(
            String requestId,
            String responseModel,
            ChatCompletionFinishReason finishReason,
            Usage usage, Integer reasoningTokens) {
        return new LlmResponseMetadata(
                "deepseek",
                StringUtils.hasText(responseModel) ? responseModel : model,
                finishReason == null ? null : finishReason.name().toLowerCase(Locale.ROOT),
                usage == null ? null : usage.promptTokens(),
                usage == null ? null : usage.completionTokens(),
                usage == null ? null : usage.totalTokens(),
                requestId, null, reasoningTokens);
    }

    private LlmProviderException mapException(Throwable exception) {
        if (exception instanceof LlmProviderException providerException) {
            return providerException;
        }
        if (hasCause(exception, HttpTimeoutException.class)
                || hasCause(exception, java.util.concurrent.TimeoutException.class)) {
            return new LlmProviderException(LlmProviderError.TIMEOUT);
        }
        if (exception instanceof ResourceAccessException) {
            return new LlmProviderException(LlmProviderError.NETWORK);
        }
        if (exception instanceof WebClientResponseException responseException) {
            return statusError(responseException.getStatusCode().value());
        }
        if (exception instanceof HttpMessageConversionException
                || hasCause(exception, JsonProcessingException.class)) {
            return new LlmProviderException(LlmProviderError.INVALID_RESPONSE);
        }
        if (exception instanceof RestClientException) {
            return new LlmProviderException(LlmProviderError.INVALID_RESPONSE);
        }
        return new LlmProviderException(LlmProviderError.NETWORK);
    }

    private LlmProviderException statusError(int status) {
        if (status == HttpStatus.UNAUTHORIZED.value() || status == HttpStatus.FORBIDDEN.value()) {
            return new LlmProviderException(LlmProviderError.AUTHENTICATION);
        }
        if (status == HttpStatus.TOO_MANY_REQUESTS.value()) {
            return new LlmProviderException(LlmProviderError.RATE_LIMITED);
        }
        if (status >= HttpStatus.INTERNAL_SERVER_ERROR.value()) {
            return new LlmProviderException(LlmProviderError.SERVICE_UNAVAILABLE);
        }
        return new LlmProviderException(LlmProviderError.REQUEST_REJECTED);
    }

    private boolean hasCause(Throwable throwable, Class<? extends Throwable> causeType) {
        Throwable current = throwable;
        while (current != null) {
            if (causeType.isInstance(current)) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    private final class DeepSeekStreamCall implements LlmStreamCall {

        private final Consumer<LlmStreamEvent> consumer;
        private final CountDownLatch completion = new CountDownLatch(1);
        private final AtomicReference<Disposable> disposable = new AtomicReference<>();
        private final AtomicReference<LlmStreamStatus> status =
                new AtomicReference<>(LlmStreamStatus.RUNNING);
        private final AtomicReference<LlmResponseMetadata> finalMetadata = new AtomicReference<>();
        private final AtomicReference<LlmProviderError> error = new AtomicReference<>();
        private final AtomicBoolean hasText = new AtomicBoolean(false);
        private final DeepSeekToolProtocol protocol = new DeepSeekToolProtocol();
        private final boolean toolsEnabled;
        private final StringBuilder pendingText = new StringBuilder();

        private String requestId;
        private String responseModel;
        private ChatCompletionFinishReason finishReason;
        private Usage usage;
        private Integer reasoningTokens;

        private DeepSeekStreamCall(Consumer<LlmStreamEvent> consumer, boolean toolsEnabled) {
            this.consumer = consumer;
            this.toolsEnabled = toolsEnabled;
        }

        private void bind(Disposable subscription) {
            disposable.set(subscription);
            if (status.get() == LlmStreamStatus.CANCELED) {
                subscription.dispose();
            }
        }

        private void onChunk(StreamChunk event) {
            ChatCompletionChunk chunk = event.content();
            if (status.get() != LlmStreamStatus.RUNNING || chunk == null) {
                return;
            }
            requestId = chunk.id();
            protocol.accept(event.calls(), true);
            responseModel = chunk.model();
            if (chunk.usage() != null) {
                usage = chunk.usage();
                reasoningTokens = event.reasoningTokens();
            }
            if (chunk.choices() != null && !chunk.choices().isEmpty()) {
                ChatCompletionChunk.ChunkChoice choice = chunk.choices().get(0);
                if (choice != null) {
                    if (choice.finishReason() != null) {
                        finishReason = choice.finishReason();
                    }
                    if (choice.delta() != null && StringUtils.hasText(choice.delta().content())) {
                        hasText.set(true);
                        // 只有工具回合需要等 finish_reason，避免把发起查询前的过渡语展示成正式答复。
                        if (toolsEnabled) {
                            pendingText.append(choice.delta().content());
                        } else {
                            consumer.accept(new LlmStreamEvent.TextDelta(choice.delta().content()));
                        }
                    }
                }
            }
            if (usage != null || finishReason != null) {
                LlmResponseMetadata current = currentMetadata();
                finalMetadata.set(current);
                consumer.accept(new LlmStreamEvent.Metadata(current));
            }
        }

        private void onError(Throwable throwable) {
            if (!status.compareAndSet(LlmStreamStatus.RUNNING, LlmStreamStatus.FAILED)) {
                return;
            }
            error.set(mapException(throwable).getError());
            completion.countDown();
        }

        private void onComplete() {
            List<LlmToolCall> calls;
            try {
                calls = protocol.finish(toolsEnabled, currentMetadata().finishReason());
            } catch (LlmProviderException exception) {
                onError(exception);
                return;
            }
            if (!hasText.get() && calls.isEmpty()) {
                onError(new LlmProviderException(LlmProviderError.INVALID_RESPONSE));
                return;
            }
            if (!status.compareAndSet(LlmStreamStatus.RUNNING, LlmStreamStatus.COMPLETED)) {
                return;
            }
            LlmResponseMetadata current = currentMetadata();
            finalMetadata.set(current);
            try {
                if (!calls.isEmpty()) {
                    consumer.accept(new LlmStreamEvent.ToolCalls(calls));
                } else if (!pendingText.isEmpty()) {
                    consumer.accept(new LlmStreamEvent.TextDelta(pendingText.toString()));
                }
                consumer.accept(new LlmStreamEvent.Completed(current));
            } finally {
                completion.countDown();
            }
        }

        private LlmResponseMetadata currentMetadata() {
            return metadata(requestId, responseModel, finishReason, usage, reasoningTokens);
        }

        @Override
        public boolean cancel() {
            if (!status.compareAndSet(LlmStreamStatus.RUNNING, LlmStreamStatus.CANCELED)) {
                return false;
            }
            Disposable subscription = disposable.get();
            if (subscription != null) {
                subscription.dispose();
            }
            completion.countDown();
            return true;
        }

        @Override
        public LlmStreamResult await() {
            try {
                completion.await();
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                cancel();
            }
            return new LlmStreamResult(status.get(), finalMetadata.get(), error.get());
        }

        @Override
        public boolean isDone() {
            return status.get() != LlmStreamStatus.RUNNING;
        }
    }
}
