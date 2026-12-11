package com.asbg.awsstudymcp.study;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class GeminiGenerationProviderTest {

    @Test
    void mapsHttp429ToAiRateLimited() {
        verifyErrorMapping(
                HttpStatus.TOO_MANY_REQUESTS,
                GenerationException.Code.AI_RATE_LIMITED);
    }

    @Test
    void mapsHttp403ToAiGenerationFailed() {
        verifyErrorMapping(
                HttpStatus.FORBIDDEN,
                GenerationException.Code.AI_GENERATION_FAILED);
    }

    @Test
    void rejectsInputOverTokenLimitWithoutCallingGeneration() {
        var builder = RestClient.builder().baseUrl("https://generativelanguage.googleapis.com");
        var server = MockRestServiceServer.bindTo(builder).build();
        var provider = new GeminiGenerationProvider(builder.build(), "test-key", "gemini-3.5-flash-lite");
        server.expect(requestTo("https://generativelanguage.googleapis.com/v1beta/models/gemini-3.5-flash-lite:countTokens"))
                .andExpect(jsonPath("$.generateContentRequest.systemInstruction.parts[0].text").value("system"))
                .andRespond(withSuccess("{\"totalTokens\": 24577}", MediaType.APPLICATION_JSON));

        assertThrows(GenerationException.class, () -> provider.generate("system", "question"));
        server.verify();
    }

    @Test
    void retriesTransientGenerationErrorOnceAndAppliesOutputLimit() {
        var builder = RestClient.builder().baseUrl("https://generativelanguage.googleapis.com");
        var server = MockRestServiceServer.bindTo(builder).build();
        var provider = new GeminiGenerationProvider(builder.build(), "test-key", "gemini-3.5-flash-lite");
        String modelUrl = "https://generativelanguage.googleapis.com/v1beta/models/gemini-3.5-flash-lite";
        server.expect(requestTo(modelUrl + ":countTokens"))
                .andRespond(withSuccess("{\"totalTokens\": 24576}", MediaType.APPLICATION_JSON));
        server.expect(requestTo(modelUrl + ":generateContent"))
                .andExpect(jsonPath("$.generationConfig.maxOutputTokens").value(8192))
                .andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE));
        server.expect(requestTo(modelUrl + ":generateContent"))
                .andRespond(withSuccess("""
                        {"candidates":[{"finishReason":"STOP","content":{"parts":[{"text":"{}"}]}}]}
                        """, MediaType.APPLICATION_JSON));

        assertEquals("{}", provider.generate("system", "question"));
        server.verify();
    }

    @Test
    void mapsReadTimeoutWithoutRetryingGeneration() {
        var builder = RestClient.builder().baseUrl("https://generativelanguage.googleapis.com");
        var server = MockRestServiceServer.bindTo(builder).build();
        var provider = new GeminiGenerationProvider(builder.build(), "test-key", "gemini-3.5-flash-lite");
        String modelUrl = "https://generativelanguage.googleapis.com/v1beta/models/gemini-3.5-flash-lite";
        server.expect(requestTo(modelUrl + ":countTokens"))
                .andRespond(withSuccess("{\"totalTokens\": 20}", MediaType.APPLICATION_JSON));
        server.expect(requestTo(modelUrl + ":generateContent"))
                .andRespond(request -> { throw new java.net.SocketTimeoutException("test timeout"); });

        var error = assertThrows(GenerationException.class, () -> provider.generate("system", "question"));

        assertEquals(GenerationException.Code.AI_GENERATION_FAILED, error.getCode());
        server.verify();
    }

    private void verifyErrorMapping(
            HttpStatus status, GenerationException.Code expectedCode) {
        var builder = RestClient.builder()
                .baseUrl("https://generativelanguage.googleapis.com");
        var server = MockRestServiceServer.bindTo(builder).build();
        var provider = new GeminiGenerationProvider(
                builder.build(), "test-key", "gemini-3.5-flash-lite");

        server.expect(requestTo(
                "https://generativelanguage.googleapis.com/v1beta/models/gemini-3.5-flash-lite:countTokens"))
                .andRespond(withSuccess("{\"totalTokens\": 20}", MediaType.APPLICATION_JSON));

        server.expect(requestTo(
                "https://generativelanguage.googleapis.com/v1beta/models/"
                        + "gemini-3.5-flash-lite:generateContent"))
                .andRespond(withStatus(status));

        var error = assertThrows(GenerationException.class,
                () -> provider.generate("테스트 지시", "테스트 질문"));

        assertEquals(expectedCode, error.getCode());
        server.verify();
    }
}