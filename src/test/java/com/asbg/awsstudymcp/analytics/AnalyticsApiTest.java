package com.asbg.awsstudymcp.analytics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.stream.IntStream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import com.asbg.awsstudymcp.auth.CurrentUserProvider;
import com.asbg.awsstudymcp.common.ApiException;
import com.asbg.awsstudymcp.common.GlobalExceptionHandler;

import software.amazon.awssdk.core.ResponseBytes;
import software.amazon.awssdk.core.exception.ApiCallTimeoutException;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.*;
import tools.jackson.databind.json.JsonMapper;

class AnalyticsApiTest {
	private static final String SUMMARY = "/api/analytics/summary";
	private static final String REPEATED = "/api/analytics/repeated-questions";
	private static final String STAT = """
			{"domain":"SECURITY","questionCount":4,"questionRatio":66.67,"ratedCount":2,
			"understoodCount":0,"confusedCount":2,"wrongCount":0,"understoodRate":0,"confusionRate":50,
			"wrongRate":0,"feedbackRate":50,"taggedQuestionCount":4,"repeatCount":1,"repeatRate":25,
			"recentQuestionCount":0,"recentQuestionRatio":null,"reviewScore":null,"reviewPriority":"INSUFFICIENT_DATA"}
			""";
	private static final String TOPIC = """
			{"domain":"SECURITY","primaryTag":"IAM","questionCount":2,"repeatCount":1,
			"lastQuestionAt":"2026-12-01T00:00:00Z"}
			""";
	private static final String JSON = """
			{"userId":"alice","snapshotAt":"2026-12-02T00:00:00Z","analyzedAt":"2026-12-03T00:00:00Z",
			"totalQuestions":6,"recentQuestions":0,"domainStats":[%s,%s],
			"weakTopics":[{"domain":"SECURITY","primaryTag":"IAM","questionCount":2,"confusedCount":1,
			"confusionRate":50,"repeatCount":1}],
			"nextReviewItems":[{"qaId":"a","question":"q","domain":"SECURITY","primaryTag":null,"reason":"CONFUSED"}],
			"repeatedTopics":[%s]}
			""".formatted(STAT, STAT.replace("SECURITY", "UNCLASSIFIED").replace("\"INSUFFICIENT_DATA\"", "null")
				.replace("Count\":4", "Count\":2").replace("\"repeatCount\":1", "\"repeatCount\":0"), TOPIC);

	private final S3Client s3 = mock(S3Client.class);
	private final CurrentUserProvider user = mock(CurrentUserProvider.class);
	private final AnalyticsParser parser = new AnalyticsParser(JsonMapper.builder().build());
	private final AnalyticsService service = new AnalyticsService(user, s3, parser, "bucket");
	private MockMvc mvc;

	@BeforeEach
	void setup() {
		when(user.currentUserId()).thenReturn("alice");
		mvc = MockMvcBuilders.standaloneSetup(new AnalyticsController(service))
				.setControllerAdvice(new GlobalExceptionHandler()).build();
	}

	private ResponseBytes<GetObjectResponse> bytes(String json) {
		return ResponseBytes.fromByteArray(GetObjectResponse.builder().build(), json.getBytes(StandardCharsets.UTF_8));
	}

	private void result(String json) {
		when(s3.getObjectAsBytes(any(GetObjectRequest.class))).thenReturn(bytes(json));
	}

	@Test
	void summaryAndIsolation() throws Exception {
		result(JSON);
		mvc.perform(get(SUMMARY).param("userId", "bob")).andExpect(status().isOk())
			.andExpect(jsonPath("$.code").value("COMMON_200")).andExpect(jsonPath("$.result.analysisAvailable").value(true))
			.andExpect(jsonPath("$.result.domainStats[0].reviewPriority").value("INSUFFICIENT_DATA"))
			.andExpect(jsonPath("$.result.domainStats[1].domain").value("UNCLASSIFIED"))
			.andExpect(jsonPath("$.result.userId").doesNotHaveJsonPath())
			.andExpect(jsonPath("$.result.snapshotAt").doesNotHaveJsonPath())
			.andExpect(jsonPath("$.result.repeatedTopics").doesNotHaveJsonPath());
		when(user.currentUserId()).thenReturn("bob");
		mvc.perform(get(SUMMARY)).andExpect(status().isInternalServerError())
			.andExpect(jsonPath("$.code").value("ANALYTICS_002"));
		var captor = ArgumentCaptor.forClass(GetObjectRequest.class);
		verify(s3, times(2)).getObjectAsBytes(captor.capture());
		assertThat(captor.getAllValues()).extracting(GetObjectRequest::key)
			.containsExactly("results/users/alice/latest.json", "results/users/bob/latest.json");
	}

	@Test
	void missing() throws Exception {
		when(s3.getObjectAsBytes(any(GetObjectRequest.class))).thenThrow(NoSuchKeyException.builder().statusCode(404).build());
		mvc.perform(get(SUMMARY)).andExpect(status().isOk()).andExpect(jsonPath("$.code").value("COMMON_200"))
			.andExpect(jsonPath("$.message").value("아직 생성된 학습 분석 결과가 없습니다."))
			.andExpect(jsonPath("$.result.analysisAvailable").value(false))
			.andExpect(jsonPath("$.result.totalQuestions").isEmpty()).andExpect(jsonPath("$.result.domainStats").isEmpty());
		mvc.perform(get(REPEATED).param("domain", "TECH")).andExpect(status().isOk())
			.andExpect(jsonPath("$.result.domain").value("TECH")).andExpect(jsonPath("$.result.totalRepeatCount").isEmpty())
			.andExpect(jsonPath("$.result.repeatedTopics").isEmpty());
	}

	@Test
	void empty() throws Exception {
		result("""
				{"userId":"alice","snapshotAt":"2026-01-01T00:00:00Z","analyzedAt":"2026-01-01T00:00:00Z",
				"totalQuestions":0,"recentQuestions":0,"domainStats":[],"weakTopics":[],"nextReviewItems":[],"repeatedTopics":[]}
				""");
		mvc.perform(get(SUMMARY)).andExpect(status().isOk()).andExpect(jsonPath("$.result.analysisAvailable").value(true))
			.andExpect(jsonPath("$.result.domainStats.length()").value(4))
			.andExpect(jsonPath("$.result.domainStats[0].confusionRate").value(0))
			.andExpect(jsonPath("$.result.domainStats[0].reviewScore").isEmpty())
			.andExpect(jsonPath("$.result.domainStats[0].reviewPriority").value("INSUFFICIENT_DATA"));
	}

	@Test
	void aggregateAndFilter() throws Exception {
		result(JSON);
		mvc.perform(get(REPEATED)).andExpect(status().isOk()).andExpect(jsonPath("$.result.repeatRate").value(16.67))
			.andExpect(jsonPath("$.result.domain").isEmpty()).andExpect(jsonPath("$.result.userId").doesNotHaveJsonPath())
			.andExpect(jsonPath("$.result.snapshotAt").doesNotHaveJsonPath());
		mvc.perform(get(REPEATED).param("domain", "SECURITY")).andExpect(jsonPath("$.result.repeatRate").value(25))
			.andExpect(jsonPath("$.result.repeatedTopics[0].primaryTag").value("IAM"));
		mvc.perform(get(REPEATED).param("domain", "UNCLASSIFIED")).andExpect(jsonPath("$.result.taggedQuestionCount").value(2))
			.andExpect(jsonPath("$.result.repeatedTopics").isEmpty());
		mvc.perform(get(REPEATED).param("domain", "BILLING")).andExpect(jsonPath("$.result.totalRepeatCount").value(0))
			.andExpect(jsonPath("$.result.repeatRate").isEmpty()).andExpect(jsonPath("$.result.analysisAvailable").value(true));
	}

	@Test
	void onlySummaryLimitsAndOrdering() throws Exception {
		var mapper = JsonMapper.builder().build();
		var data = mapper.readTree(JSON);
		for (String field : new String[]{"weakTopics", "nextReviewItems", "repeatedTopics"}) {
			var entries = (tools.jackson.databind.node.ArrayNode) data.get(field);
			IntStream.rangeClosed(1, 5).forEach(i -> {
				var item = (tools.jackson.databind.node.ObjectNode) entries.get(0).deepCopy();
				item.put("primaryTag", "TAG" + i);
				entries.add(item);
			});
		}
		result(mapper.writeValueAsString(data));
		mvc.perform(get(SUMMARY)).andExpect(jsonPath("$.result.weakTopics.length()").value(5))
			.andExpect(jsonPath("$.result.nextReviewItems.length()").value(5));
		mvc.perform(get(REPEATED).param("domain", "SECURITY"))
			.andExpect(jsonPath("$.result.repeatedTopics.length()").value(6))
			.andExpect(jsonPath("$.result.repeatedTopics[0].primaryTag").value("IAM"))
			.andExpect(jsonPath("$.result.repeatedTopics[5].primaryTag").value("TAG5"));
	}

	@ParameterizedTest
	@ValueSource(strings = {"", " ", "security", "INVALID"})
	void invalidDomain(String filter) throws Exception {
		mvc.perform(get(REPEATED).param("domain", filter)).andExpect(status().isBadRequest())
			.andExpect(jsonPath("$.code").value("COMMON_400"));
		verifyNoInteractions(s3);
	}

	@ParameterizedTest
	@ValueSource(strings = {"{", "null", "Questions\":6|Questions\":6.5", "Questions\":6|Questions\":\"6\"", "Questions\":6|Questions\":null", "\"questionRatio\":66.67,|",
			"\"reviewScore\":null,|", "\"confusionRate\":50|\"confusionRate\":null", "SECURITY|INVALID",
			"\"SECURITY\"|1", "CONFUSED|OTHER", "INSUFFICIENT_DATA|OTHER", "2026-12-02|2026-12-04",
			"2026-12-01|2026-02-30", "00Z|00+09:00", "\"IAM\"|123", "null,\"reason|false,\"reason",
			"\"repeatRate\":25|\"repeatRate\":\"25\"", "\"recentQuestions\":0,|"})
	void invalidJson(String change) {
		String[] pair = change.split("\\|", -1);
		String json = pair.length == 1 ? change : JSON.replace(pair[0], pair[1]);
		assertThatThrownBy(() -> parser.parse(json.getBytes(StandardCharsets.UTF_8), "alice"))
			.isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo(AnalyticsErrorCode.INVALID));
	}

	@ParameterizedTest
	@ValueSource(ints = {403, 404, 429, 503})
	void errors(int statusCode) throws Exception {
		when(s3.getObjectAsBytes(any(GetObjectRequest.class))).thenThrow(S3Exception.builder().statusCode(statusCode).build());
		boolean transientError = statusCode == 429 || statusCode == 503;
		mvc.perform(get(SUMMARY)).andExpect(status().is(transientError ? 503 : 500))
			.andExpect(jsonPath("$.code").value(transientError ? "ANALYTICS_003" : "ANALYTICS_001"));
		verify(s3, times(transientError ? 3 : 1)).getObjectAsBytes(any(GetObjectRequest.class));
	}

	@Test
	void recoveryWithinBudget() {
		when(s3.getObjectAsBytes(any(GetObjectRequest.class))).thenThrow(S3Exception.builder().statusCode(503).build())
			.thenReturn(bytes(JSON));
		assertThat(service.latest().analysisAvailable()).isTrue();
		var requests = ArgumentCaptor.forClass(GetObjectRequest.class);
		verify(s3, times(2)).getObjectAsBytes(requests.capture());
		var budgets = requests.getAllValues().stream().map(r -> r.overrideConfiguration().orElseThrow()
				.apiCallTimeout().orElseThrow()).toList();
		assertThat(budgets.getFirst()).isLessThanOrEqualTo(Duration.ofSeconds(5));
		assertThat(budgets.getLast()).isLessThan(budgets.getFirst());
	}

	@Test
	void timeout() throws Exception {
		when(s3.getObjectAsBytes(any(GetObjectRequest.class))).thenThrow(ApiCallTimeoutException.create(5000));
		mvc.perform(get(SUMMARY)).andExpect(status().isGatewayTimeout()).andExpect(jsonPath("$.code").value("ANALYTICS_004"));
		verify(s3).getObjectAsBytes(any(GetObjectRequest.class));
	}
}
