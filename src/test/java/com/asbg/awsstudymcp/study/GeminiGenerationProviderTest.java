package com.asbg.awsstudymcp.study;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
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

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
            "24577, AI_INPUT_TOO_LARGE",
            "18446744073709551616, AI_GENERATION_FAILED"
    })
    void rejectsOverLimitOrUnrepresentableInputCountWithoutCallingGeneration(
            String totalTokens, GenerationException.Code expectedCode) {
        var builder = RestClient.builder().baseUrl("https://generativelanguage.googleapis.com");
        var server = MockRestServiceServer.bindTo(builder).build();
        var provider = new GeminiGenerationProvider(builder.build(), "test-key", "gemini-3.5-flash-lite");
        server.expect(requestTo("https://generativelanguage.googleapis.com/v1beta/models/gemini-3.5-flash-lite:countTokens"))
                .andExpect(jsonPath("$.generateContentRequest.systemInstruction.parts[0].text").value("system"))
                .andRespond(withSuccess("{\"totalTokens\": " + totalTokens + "}", MediaType.APPLICATION_JSON));

        var error = assertThrows(GenerationException.class, () -> provider.generate("system", "question"));
        assertEquals(expectedCode, error.getCode());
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

    @Test
    void rejectsOverlappingGenerationAndReleasesSlotAfterFailure() {
        var builder = RestClient.builder().baseUrl("https://generativelanguage.googleapis.com");
        var server = MockRestServiceServer.bindTo(builder).build();
        var provider = new GeminiGenerationProvider(builder.build(), "test-key", "gemini-3.5-flash-lite",
                100, 100, 1);
        String modelUrl = "https://generativelanguage.googleapis.com/v1beta/models/gemini-3.5-flash-lite";
        var tokenResponse = withSuccess("{\"totalTokens\":20}", MediaType.APPLICATION_JSON);
        server.expect(requestTo(modelUrl + ":countTokens")).andRespond(tokenResponse);
        server.expect(requestTo(modelUrl + ":generateContent")).andRespond(request -> {
            var overlapping = assertThrows(GenerationException.class, () -> provider.generate("system", "overlap"));
            assertEquals(GenerationException.Code.AI_RATE_LIMITED, overlapping.getCode());
            return withStatus(HttpStatus.FORBIDDEN).createResponse(request);
        });
        server.expect(requestTo(modelUrl + ":countTokens")).andRespond(tokenResponse);
        server.expect(requestTo(modelUrl + ":generateContent")).andRespond(withSuccess("""
                {"candidates":[{"finishReason":"STOP","content":{"parts":[{"text":"{}"}]}}]}
                """, MediaType.APPLICATION_JSON));

        var failure = assertThrows(GenerationException.class, () -> provider.generate("system", "first"));
        assertEquals(GenerationException.Code.AI_GENERATION_FAILED, failure.getCode());
        assertEquals("{}", provider.generate("system", "next"));
        server.verify();
    }

    @Test
    void logsUsageWithoutLoggingPromptKeyOrGeneratedText() {
        var logger = (Logger) LoggerFactory.getLogger(GeminiGenerationProvider.class);
        var appender = new ListAppender<ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        try {
            var builder = RestClient.builder().baseUrl("https://generativelanguage.googleapis.com");
            var server = MockRestServiceServer.bindTo(builder).build();
            var provider = new GeminiGenerationProvider(builder.build(), "test-secret-key", "gemini-3.5-flash-lite");
            String modelUrl = "https://generativelanguage.googleapis.com/v1beta/models/gemini-3.5-flash-lite";
            server.expect(requestTo(modelUrl + ":countTokens"))
                    .andRespond(withSuccess("{\"totalTokens\":12}", MediaType.APPLICATION_JSON));
            server.expect(requestTo(modelUrl + ":generateContent"))
                    .andRespond(withSuccess("""
                            {"candidates":[{"finishReason":"STOP","content":{"parts":[{"text":"private-answer"}]}}],
                             "usageMetadata":{"promptTokenCount":12,"candidatesTokenCount":5,
                                              "thoughtsTokenCount":3,"totalTokenCount":20}}
                            """, MediaType.APPLICATION_JSON));

            provider.generate("private-instruction", "private-question");

            assertEquals(2, appender.list.size());
            var count = appender.list.getFirst();
            var countFields = new java.util.HashMap<String, Object>();
            count.getKeyValuePairs().forEach(pair -> countFields.put(pair.key, pair.value));
            assertEquals("countTokens", countFields.get("operation"));
            assertEquals(12L, countFields.get("countedInputTokens"));
            assertFalse(countFields.containsKey("inputTokens"));

            var generation = appender.list.getLast();
            var fields = new java.util.HashMap<String, Object>();
            generation.getKeyValuePairs().forEach(pair -> fields.put(pair.key, pair.value));
            assertEquals("generateContent", fields.get("operation"));
            assertEquals(200, fields.get("httpStatus"));
            assertEquals(12L, fields.get("inputTokens"));
            assertEquals(5L, fields.get("outputTokens"));
            assertEquals(3L, fields.get("thinkingTokens"));
            assertEquals(20L, fields.get("totalTokens"));
            assertTrue((Long) fields.get("durationMs") >= 0);
            String logged = count.getFormattedMessage() + countFields + generation.getFormattedMessage() + fields;
            for (String secret : java.util.List.of("test-secret-key", "private-instruction", "private-question", "private-answer")) {
                assertFalse(logged.contains(secret));
            }
            server.verify();
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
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
