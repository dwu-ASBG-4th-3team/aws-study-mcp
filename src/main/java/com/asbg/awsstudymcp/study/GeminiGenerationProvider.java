package com.asbg.awsstudymcp.study;

import java.util.List;
import java.util.Map;
import java.util.concurrent.Semaphore;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

import tools.jackson.databind.JsonNode;

@Component
public class GeminiGenerationProvider implements GenerationProvider {

    private static final int DEFAULT_MAX_INPUT_TOKENS = 24_576;
    private static final int DEFAULT_MAX_OUTPUT_TOKENS = 8_192;
    private static final int DEFAULT_CONCURRENT_CALLS = 4;
    private static final int DEFAULT_READ_TIMEOUT_MS = 30_000;

    private final RestClient client;
    private final String apiKey;
    private final String modelId;
    private final int maxInputTokens;
    private final int maxOutputTokens;
    private final Semaphore concurrentCalls;

    @Autowired
    public GeminiGenerationProvider(
            @Value("${GEMINI_API_KEY:}") String apiKey,
            @Value("${GEMINI_GENERATION_MODEL:gemini-3.5-flash-lite}") String modelId,
            @Value("${GEMINI_GENERATION_MAX_INPUT_TOKENS:24576}") int maxInputTokens,
            @Value("${GEMINI_GENERATION_MAX_OUTPUT_TOKENS:8192}") int maxOutputTokens,
            @Value("${GEMINI_GENERATION_MAX_CONCURRENT_CALLS:4}") int maxConcurrentCalls,
            @Value("${GEMINI_GENERATION_READ_TIMEOUT_MS:30000}") int readTimeoutMs) {
        this(createClient(readTimeoutMs), apiKey, modelId, maxInputTokens, maxOutputTokens, maxConcurrentCalls);
    }

    public GeminiGenerationProvider(String apiKey, String modelId) {
        this(createClient(DEFAULT_READ_TIMEOUT_MS), apiKey, modelId);
    }

    GeminiGenerationProvider(RestClient client, String apiKey, String modelId) {
        this(client, apiKey, modelId, DEFAULT_MAX_INPUT_TOKENS, DEFAULT_MAX_OUTPUT_TOKENS, DEFAULT_CONCURRENT_CALLS);
    }

    private GeminiGenerationProvider(RestClient client, String apiKey, String modelId,
            int maxInputTokens, int maxOutputTokens, int maxConcurrentCalls) {
        if (maxInputTokens < 1 || maxOutputTokens < 1 || maxConcurrentCalls < 1) {
            throw new IllegalArgumentException("Gemini 호출 한도 설정은 양수여야 합니다.");
        }
        this.client = client;
        this.apiKey = apiKey;
        this.modelId = modelId;
        this.maxInputTokens = maxInputTokens;
        this.maxOutputTokens = maxOutputTokens;
        this.concurrentCalls = new Semaphore(maxConcurrentCalls);
    }

    private static RestClient createClient(int readTimeoutMs) {
        if (readTimeoutMs < 1) {
            throw new IllegalArgumentException("Gemini 읽기 제한 시간은 양수여야 합니다.");
        }
        var requestFactory = new SimpleClientHttpRequestFactory();
        requestFactory.setConnectTimeout(5_000);
        requestFactory.setReadTimeout(readTimeoutMs);

        return RestClient.builder()
                .baseUrl("https://generativelanguage.googleapis.com")
                .requestFactory(requestFactory)
                .build();
    }

    @Override
    public String generate(String systemInstruction, String prompt) {
        if (apiKey.isBlank()) {
            throw failed("Gemini API 키가 설정되지 않았습니다.");
        }
        if (!concurrentCalls.tryAcquire()) {
            throw rateLimited();
        }

        try {
            var requestBody = Map.of(
                    "systemInstruction", Map.of("parts", List.of(Map.of("text", systemInstruction))),
                    "contents", List.of(Map.of("role", "user", "parts", List.of(Map.of("text", prompt)))),
                    "generationConfig", Map.of("responseMimeType", "application/json", "maxOutputTokens", maxOutputTokens));

            var countRequest = new java.util.HashMap<String, Object>(requestBody);
            countRequest.put("model", "models/" + modelId);
            JsonNode count = call("countTokens", Map.of("generateContentRequest", countRequest));
            JsonNode totalTokens = count == null ? null : count.path("totalTokens");
            if (totalTokens == null || !totalTokens.isIntegralNumber() || totalTokens.asLong() < 0) {
                throw failed("Gemini 입력 토큰 수를 확인할 수 없습니다.");
            }
            if (totalTokens.asLong() > maxInputTokens) {
                throw failed("Gemini 입력 토큰 한도를 초과했습니다.");
            }

            return extractAnswer(call("generateContent", requestBody));
        } finally {
            concurrentCalls.release();
        }
    }

    private JsonNode call(String operation, Map<String, ?> body) {
        for (int attempt = 0; ; attempt++) {
            try {
                return client.post()
                        .uri("/v1beta/models/{modelId}:{operation}", modelId, operation)
                        .header("x-goog-api-key", apiKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(body)
                        .retrieve()
                        .body(JsonNode.class);
            } catch (RestClientResponseException error) {
                int status = error.getStatusCode().value();
                if (status == 429) {
                    throw rateLimited();
                }
                if (attempt != 0 || (status != 502 && status != 503 && status != 504)) {
                    throw failed("현재 AI 답변을 생성할 수 없습니다.");
                }
                try {
                    Thread.sleep(250);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw failed("AI 요청이 중단되었습니다.");
                }
            } catch (RestClientException error) {
                throw failed("현재 AI 서비스 응답을 처리할 수 없습니다.");
            }
        }
    }

    private static String extractAnswer(JsonNode response) {
        if (response == null) {
            throw failed("Gemini 응답 본문이 비어 있습니다.");
        }
        JsonNode candidate = response.path("candidates").path(0);
        if (!"STOP".equals(candidate.path("finishReason").asText())) {
            throw failed("Gemini가 답변 생성을 정상적으로 완료하지 못했습니다.");
        }

        var result = new StringBuilder();
        for (JsonNode part : candidate.path("content").path("parts")) {
            if (!part.path("thought").asBoolean(false)) {
                result.append(part.path("text").asText(""));
            }
        }
        if (result.toString().isBlank()) {
            throw failed("Gemini가 생성한 텍스트가 없습니다.");
        }
        return result.toString();
    }

    private static GenerationException rateLimited() {
        return new GenerationException(GenerationException.Code.AI_RATE_LIMITED,
                "현재 AI 호출 한도에 도달했습니다. 잠시 후 다시 시도해 주세요.");
    }

    private static GenerationException failed(String message) {
        return new GenerationException(GenerationException.Code.AI_GENERATION_FAILED, message);
    }
}
