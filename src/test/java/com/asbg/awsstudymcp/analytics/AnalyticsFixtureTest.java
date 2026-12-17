package com.asbg.awsstudymcp.analytics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import java.time.Instant;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import com.asbg.awsstudymcp.auth.*;
import com.asbg.awsstudymcp.common.GlobalExceptionHandler;

import software.amazon.awssdk.core.ResponseBytes;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import tools.jackson.databind.json.JsonMapper;

class AnalyticsFixtureTest {
	private static final String SUMMARY = "/api/analytics/summary";
	private static final String REPEATED = "/api/analytics/repeated-questions";
	private final S3Client s3 = mock(S3Client.class);
	private final JwtDecoder decoder = mock(JwtDecoder.class);
	private final JsonMapper mapper = JsonMapper.builder().build();
	private final AnalyticsParser parser = new AnalyticsParser(mapper);
	private final MockMvc mvc = MockMvcBuilders.standaloneSetup(new AnalyticsController(
			new AnalyticsService(new CognitoCurrentUserProvider(), s3, parser, "bucket")))
		.setControllerAdvice(new GlobalExceptionHandler())
		.addFilters(new BearerAuthFilter(new CognitoAccessTokenVerifier(decoder, "client"),
				new McpOAuthMetadata("https://example.com/mcp", new CognitoJwtProperties("https://example.com", "client")),
				mapper)).build();

	@Test
	void unauthenticatedCannotSelectUser() throws Exception {
		for (String endpoint : new String[]{SUMMARY, REPEATED}) {
			mvc.perform(get(endpoint).param("userId", "test-analytics-01")).andExpect(status().isUnauthorized());
		}
		verifyNoInteractions(s3);
	}

	@ParameterizedTest
	@CsvSource({"test-analytics-01,15,5,7,3", "test-analytics-02,3,4,0,0", "test-analytics-empty,0,4,0,0"})
	void export(String id, int questions, int domains, int tagged, int repeated) throws Exception {
		String key = "results/users/" + id + "/latest.json";
		byte[] bytes = new ClassPathResource("analytics/" + key).getContentAsByteArray();
		var data = parser.parse(bytes, id);
		assertThat(data.totalQuestions()).isEqualTo(questions);
		assertThat(data.domainStats()).hasSize(domains);
		if (questions <= 3) {
			assertThat(data.domainStats()).allMatch(s -> s.reviewPriority() == AnalyticsResult.Priority.INSUFFICIENT_DATA);
		}
		when(decoder.decode("fixture")).thenReturn(Jwt.withTokenValue("fixture").header("alg", "RS256")
			.subject(id).claim("token_use", "access").claim("client_id", "client")
			.expiresAt(Instant.now().plusSeconds(600)).build());
		when(s3.getObjectAsBytes(any(GetObjectRequest.class))).thenAnswer(call -> {
			assertThat(call.<GetObjectRequest>getArgument(0).key()).isEqualTo(key);
			return ResponseBytes.fromByteArray(GetObjectResponse.builder().build(), bytes);
		});
		var summary = mvc.perform(get(SUMMARY).param("userId", "other").header("Authorization", "Bearer fixture"))
			.andExpect(status().isOk()).andExpect(jsonPath("$.result.analysisAvailable").value(true))
			.andExpect(jsonPath("$.result.totalQuestions").value(questions))
			.andExpect(jsonPath("$.result.domainStats.length()").value(domains))
			.andExpect(jsonPath("$.result.repeatedTopics").doesNotHaveJsonPath())
			.andExpect(jsonPath("$.result.userId").doesNotHaveJsonPath())
			.andExpect(jsonPath("$.result.snapshotAt").doesNotHaveJsonPath()).andReturn();
		var result = mapper.readTree(summary.getResponse().getContentAsByteArray()).get("result");
		for (String field : new String[]{"weakTopics", "nextReviewItems", "analyzedAt", "recentQuestions"}) {
			assertThat(result.get(field)).isEqualTo(mapper.readTree(bytes).get(field));
		}
		var all = mvc.perform(get(REPEATED).param("userId", "other").header("Authorization", "Bearer fixture"))
			.andExpect(status().isOk()).andExpect(jsonPath("$.result.analysisAvailable").value(true))
			.andExpect(jsonPath("$.result.taggedQuestionCount").value(tagged))
			.andExpect(jsonPath("$.result.totalRepeatCount").value(repeated))
			.andExpect(jsonPath("$.result.userId").doesNotHaveJsonPath())
			.andExpect(jsonPath("$.result.snapshotAt").doesNotHaveJsonPath());
		if (tagged == 0) {
			all.andExpect(jsonPath("$.result.repeatRate").isEmpty()).andExpect(jsonPath("$.result.repeatedTopics").isEmpty());
			return;
		}
		all.andExpect(jsonPath("$.result.repeatRate").value(42.86))
			.andExpect(jsonPath("$.result.repeatedTopics[1].primaryTag").value("s3"));
		mvc.perform(get(REPEATED).param("domain", "SECURITY").header("Authorization", "Bearer fixture"))
			.andExpect(status().isOk()).andExpect(jsonPath("$.result.taggedQuestionCount").value(3))
			.andExpect(jsonPath("$.result.totalRepeatCount").value(2))
			.andExpect(jsonPath("$.result.repeatRate").value(66.67))
			.andExpect(jsonPath("$.result.repeatedTopics.length()").value(1))
			.andExpect(jsonPath("$.result.repeatedTopics[0].primaryTag").value("iam"));
	}
}
