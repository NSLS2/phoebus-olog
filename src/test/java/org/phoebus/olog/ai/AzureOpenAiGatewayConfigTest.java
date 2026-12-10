package org.phoebus.olog.ai;

import com.azure.ai.openai.OpenAIAsyncClient;
import com.azure.ai.openai.OpenAIClient;
import com.azure.ai.openai.OpenAIClientBuilder;
import com.azure.ai.openai.models.ChatCompletionsOptions;
import com.azure.ai.openai.models.ChatRequestUserMessage;
import com.azure.core.credential.AzureKeyCredential;
import com.azure.core.http.HttpClient;
import com.azure.core.http.HttpHeaderName;
import com.azure.core.http.HttpHeaders;
import com.azure.core.http.HttpRequest;
import com.azure.core.http.HttpResponse;
import com.azure.core.http.policy.FixedDelayOptions;
import com.azure.core.http.policy.RetryOptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Runs the gateway policy through a real SDK pipeline so it is exercised after the SDK's own
 * api-key credential policy, exactly as in production.
 */
class AzureOpenAiGatewayConfigTest {

    private static final HttpHeaderName API_KEY = HttpHeaderName.fromString("api-key");
    private static final HttpHeaderName X_API_KEY = HttpHeaderName.fromString("x-api-key");

    @TempDir
    Path dir;

    @Test
    void rewritesPathAndKeyHeaderForGateway() {
        HttpRequest sent = sendChatRequest("/openai", "x-api-key");

        assertEquals("/deployments/gpt-5.4/chat/completions", sent.getUrl().getPath());
        assertEquals("gw.example.org", sent.getUrl().getHost());
        assertTrue(sent.getUrl().getQuery().startsWith("api-version="));
        assertEquals("secret", sent.getHeaders().getValue(X_API_KEY));
        assertNull(sent.getHeaders().getValue(API_KEY));
    }

    @Test
    void normalisesPrefixWithoutLeadingSlashOrWithTrailingSlash() {
        HttpRequest sent = sendChatRequest("openai/", "");

        assertEquals("/deployments/gpt-5.4/chat/completions", sent.getUrl().getPath());
        assertEquals("secret", sent.getHeaders().getValue(API_KEY));
    }

    @Test
    void leavesRequestUntouchedWhenNotConfigured() {
        HttpRequest sent = sendChatRequest("", "");

        assertEquals("/openai/deployments/gpt-5.4/chat/completions", sent.getUrl().getPath());
        assertEquals("secret", sent.getHeaders().getValue(API_KEY));
        assertNull(sent.getHeaders().getValue(X_API_KEY));
        assertNull(sent.getHeaders().getValue(HttpHeaderName.AUTHORIZATION));
    }

    @Test
    void sendsBearerTokenFromFileWithTheKey() throws IOException {
        Path tokenFile = writeToken("token-one");

        HttpRequest sent = sendChatRequest("/openai", "x-api-key", tokenFile.toString());

        assertEquals("Bearer token-one", sent.getHeaders().getValue(HttpHeaderName.AUTHORIZATION));
        assertEquals("secret", sent.getHeaders().getValue(X_API_KEY));
        assertEquals("/deployments/gpt-5.4/chat/completions", sent.getUrl().getPath());
    }

    @Test
    void bearerTokenAloneEnablesThePolicy() throws IOException {
        Path tokenFile = writeToken("token-one");

        HttpRequest sent = sendChatRequest("", "", tokenFile.toString());

        assertEquals("Bearer token-one", sent.getHeaders().getValue(HttpHeaderName.AUTHORIZATION));
        assertEquals("/openai/deployments/gpt-5.4/chat/completions", sent.getUrl().getPath());
    }

    @Test
    void sendsNothingWhenTheTokenFileIsEmpty() throws IOException {
        Path tokenFile = writeToken("\n");
        List<HttpRequest> sent = new ArrayList<>();
        OpenAIClient client = buildClient(tokenFile, quickPolicy(tokenFile), request -> {
            sent.add(request);
            return Mono.just(new FakeResponse(request, 200));
        }).buildClient();

        assertThrows(RuntimeException.class, () -> client.getChatCompletions("gpt-5.4", chatOptions()));
        assertTrue(sent.isEmpty(), "no request may be sent without a token");
    }

    @Test
    void sendsNothingWhenTheTokenFileIsMissing() {
        Path tokenFile = dir.resolve("missing");
        List<HttpRequest> sent = new ArrayList<>();
        OpenAIClient client = buildClient(tokenFile, quickPolicy(tokenFile), request -> {
            sent.add(request);
            return Mono.just(new FakeResponse(request, 200));
        }).buildClient();

        assertThrows(RuntimeException.class, () -> client.getChatCompletions("gpt-5.4", chatOptions()));
        assertTrue(sent.isEmpty(), "no request may be sent without a token");
    }

    @Test
    void retriesOnceWithTheTokenReadAgainAfter401() throws IOException {
        Path tokenFile = writeToken("token-old");
        List<String> tokensSent = new ArrayList<>();
        OpenAIClient client = buildClient(tokenFile, null, request -> {
            tokensSent.add(request.getHeaders().getValue(HttpHeaderName.AUTHORIZATION));
            if (tokensSent.size() == 1) {
                writeTokenUnchecked(tokenFile, "token-new");
                return Mono.just(new FakeResponse(request, 401));
            }
            return Mono.just(new FakeResponse(request, 200));
        }).buildClient();

        callIgnoringResult(() -> client.getChatCompletions("gpt-5.4", chatOptions()));

        assertEquals(List.of("Bearer token-old", "Bearer token-new"), tokensSent);
    }

    @Test
    void retriesOnceWithTheTokenReadAgainAfter401Async() throws IOException {
        Path tokenFile = writeToken("token-old");
        List<String> tokensSent = new ArrayList<>();
        OpenAIAsyncClient client = buildClient(tokenFile, null, request -> {
            tokensSent.add(request.getHeaders().getValue(HttpHeaderName.AUTHORIZATION));
            if (tokensSent.size() == 1) {
                writeTokenUnchecked(tokenFile, "token-new");
                return Mono.just(new FakeResponse(request, 401));
            }
            return Mono.just(new FakeResponse(request, 200));
        }).buildAsyncClient();

        callIgnoringResult(() -> client.getChatCompletions("gpt-5.4", chatOptions()).block());

        assertEquals(List.of("Bearer token-old", "Bearer token-new"), tokensSent);
    }

    @Test
    void retriesOnlyOnceWhenTheGatewayKeepsRefusing() throws IOException {
        Path tokenFile = writeToken("token-one");
        List<HttpRequest> sent = new ArrayList<>();
        OpenAIClient client = buildClient(tokenFile, null, request -> {
            sent.add(request);
            return Mono.just(new FakeResponse(request, 401));
        }).buildClient();

        assertThrows(RuntimeException.class, () -> client.getChatCompletions("gpt-5.4", chatOptions()));
        assertEquals(2, sent.size());
    }

    @Test
    void doesNotRetryOtherErrors() throws IOException {
        Path tokenFile = writeToken("token-one");
        List<HttpRequest> sent = new ArrayList<>();
        OpenAIClient client = buildClient(tokenFile, null, request -> {
            sent.add(request);
            return Mono.just(new FakeResponse(request, 403));
        }).buildClient();

        assertThrows(RuntimeException.class, () -> client.getChatCompletions("gpt-5.4", chatOptions()));
        assertEquals(1, sent.size());
    }

    private Path writeToken(String token) throws IOException {
        Path tokenFile = dir.resolve("token");
        Files.writeString(tokenFile, token, StandardCharsets.US_ASCII);
        return tokenFile;
    }

    private static void writeTokenUnchecked(Path tokenFile, String token) {
        try {
            Files.writeString(tokenFile, token, StandardCharsets.US_ASCII);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /** A policy whose token file gives up on an empty read at once, so the test does not wait. */
    private static AzureOpenAiGatewayConfig.GatewayCompatibilityPolicy quickPolicy(Path tokenFile) {
        return new AzureOpenAiGatewayConfig.GatewayCompatibilityPolicy("/openai", "x-api-key",
                new BearerTokenFile(tokenFile, java.time.Clock.systemUTC(), BearerTokenFile.DEFAULT_MAX_AGE,
                        2, Duration.ZERO));
    }

    /**
     * A client builder with the gateway policy, the given HTTP client and no SDK retries. With
     * {@code policy} null the policy comes from the customizer, as in production.
     */
    private static OpenAIClientBuilder buildClient(Path tokenFile,
                                                   AzureOpenAiGatewayConfig.GatewayCompatibilityPolicy policy,
                                                   Function<HttpRequest, Mono<HttpResponse>> server) {
        OpenAIClientBuilder builder = new OpenAIClientBuilder()
                .endpoint("https://gw.example.org")
                .credential(new AzureKeyCredential("secret"))
                .retryOptions(new RetryOptions(new FixedDelayOptions(0, Duration.ZERO)))
                .httpClient(server::apply);
        if (policy == null) {
            new AzureOpenAiGatewayConfig()
                    .azureOpenAiGatewayCustomizer("/openai", "x-api-key", tokenFile.toString())
                    .customize(builder);
        } else {
            builder.addPolicy(policy);
        }
        return builder;
    }

    private static ChatCompletionsOptions chatOptions() {
        return new ChatCompletionsOptions(List.of(new ChatRequestUserMessage("hi")));
    }

    /** Runs a call whose answer is not a valid completion; only the requests matter. */
    private static void callIgnoringResult(Runnable call) {
        try {
            call.run();
        } catch (RuntimeException e) {
            // the fake answer is not a chat completion
        }
    }

    /** A minimal HTTP response with a status, no headers and an empty JSON body. */
    private static final class FakeResponse extends HttpResponse {

        private static final byte[] BODY = "{}".getBytes(StandardCharsets.UTF_8);
        private final int status;

        FakeResponse(HttpRequest request, int status) {
            super(request);
            this.status = status;
        }

        @Override
        public int getStatusCode() {
            return status;
        }

        @Override
        @Deprecated
        public String getHeaderValue(String name) {
            return null;
        }

        @Override
        public HttpHeaders getHeaders() {
            return new HttpHeaders();
        }

        @Override
        public Flux<ByteBuffer> getBody() {
            return Flux.just(ByteBuffer.wrap(BODY));
        }

        @Override
        public Mono<byte[]> getBodyAsByteArray() {
            return Mono.just(BODY);
        }

        @Override
        public Mono<String> getBodyAsString() {
            return Mono.just(new String(BODY, StandardCharsets.UTF_8));
        }

        @Override
        public Mono<String> getBodyAsString(Charset charset) {
            return Mono.just(new String(BODY, charset));
        }
    }

    private static HttpRequest sendChatRequest(String stripPathPrefix, String apiKeyHeader) {
        return sendChatRequest(stripPathPrefix, apiKeyHeader, "");
    }

    private static HttpRequest sendChatRequest(String stripPathPrefix, String apiKeyHeader, String bearerTokenFile) {
        AtomicReference<HttpRequest> captured = new AtomicReference<>();
        HttpClient capturingClient = request -> {
            captured.set(request);
            return Mono.error(new IllegalStateException("captured"));
        };

        OpenAIClientBuilder builder = new OpenAIClientBuilder()
                .endpoint("https://gw.example.org")
                .credential(new AzureKeyCredential("secret"))
                .retryOptions(new RetryOptions(new FixedDelayOptions(0, Duration.ZERO)))
                .httpClient(capturingClient);
        new AzureOpenAiGatewayConfig()
                .azureOpenAiGatewayCustomizer(stripPathPrefix, apiKeyHeader, bearerTokenFile)
                .customize(builder);
        OpenAIClient client = builder.buildClient();

        assertThrows(RuntimeException.class, () -> client.getChatCompletions("gpt-5.4",
                new ChatCompletionsOptions(List.of(new ChatRequestUserMessage("hi")))));
        return captured.get();
    }
}
