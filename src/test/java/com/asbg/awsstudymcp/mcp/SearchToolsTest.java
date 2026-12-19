package com.asbg.awsstudymcp.mcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

import com.asbg.awsstudymcp.common.ApiException;
import com.asbg.awsstudymcp.common.CommonErrorCode;
import com.asbg.awsstudymcp.qa.enums.Domain;
import com.asbg.awsstudymcp.qa.enums.Rating;
import com.asbg.awsstudymcp.qa.enums.Verification;
import com.asbg.awsstudymcp.search.SearchHit;
import com.asbg.awsstudymcp.search.SearchQuery;
import com.asbg.awsstudymcp.search.SearchResult;
import com.asbg.awsstudymcp.search.SearchService;
import com.asbg.awsstudymcp.search.exception.SearchErrorCode;

import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpSchema.TextContent;
import software.amazon.awssdk.services.dynamodb.model.ResourceNotFoundException;
import tools.jackson.databind.json.JsonMapper;

class SearchToolsTest {

	private final SearchService searchService = mock(SearchService.class);
	private final JsonMapper jsonMapper = JsonMapper.builder().build();
	private final SearchTools tools = new SearchTools(searchService, () -> "user-a", jsonMapper);

	@Test
	void searchesWithAuthenticatedUserAndReturnsResultsAsStructuredContentAndText() {
		var hit = new SearchHit("qa-1", "S3와 EBS 차이", "S3는 객체 스토리지", Domain.TECH, List.of("s3"),
				Rating.CONFUSED, Verification.UNVERIFIED, Instant.parse("2026-11-27T07:12:30Z"));
		when(searchService.search("user-a", SearchQuery.of("스토리지 차이", 3, Domain.TECH, Rating.CONFUSED)))
			.thenReturn(new SearchResult(List.of(hit)));

		CallToolResult result = tools.searchPastQa("  스토리지 차이  ", 3, Domain.TECH, Rating.CONFUSED);

		assertThat(result.isError()).isNotEqualTo(Boolean.TRUE);
		Map<String, Object> expectedHit = new java.util.LinkedHashMap<>();
		expectedHit.put("qaId", "qa-1");
		expectedHit.put("question", "S3와 EBS 차이");
		expectedHit.put("answerPreview", "S3는 객체 스토리지");
		expectedHit.put("domain", "TECH");
		expectedHit.put("tags", List.of("s3"));
		expectedHit.put("latestFeedback", "CONFUSED");
		expectedHit.put("verification", "UNVERIFIED");
		expectedHit.put("createdAt", "2026-11-27T07:12:30.000Z");
		assertThat(result.structuredContent()).isEqualTo(Map.of("results", List.of(expectedHit)));
		assertThat(result.content()).singleElement()
			.isInstanceOfSatisfying(TextContent.class, content -> assertThat(jsonMapper.readValue(content.text(),
					Map.class)).isEqualTo(result.structuredContent()));
	}

	@Test
	void searchesOnlyWithTheCurrentlyAuthenticatedUser() {
		var loggedIn = new AtomicReference<>("user-a");
		var perUserTools = new SearchTools(searchService, loggedIn::get, jsonMapper);
		when(searchService.search(eq("user-a"), any())).thenReturn(new SearchResult(List.of(hitOf("qa-a"))));
		when(searchService.search(eq("user-b"), any())).thenReturn(new SearchResult(List.of(hitOf("qa-b"))));

		CallToolResult asA = perUserTools.searchPastQa("q", null, null, null);
		loggedIn.set("user-b");
		CallToolResult asB = perUserTools.searchPastQa("q", null, null, null);

		verify(searchService).search(eq("user-a"), any());
		verify(searchService).search(eq("user-b"), any());
		verifyNoMoreInteractions(searchService);
		assertThat(qaIdsOf(asA)).containsExactly("qa-a");
		assertThat(qaIdsOf(asB)).containsExactly("qa-b");
	}

	@Test
	void appliesDefaultTopKAndKeepsMissingFeedbackAsNull() {
		var hit = new SearchHit("qa-1", "q", "a", Domain.UNCLASSIFIED, null, null, Verification.UNVERIFIED,
				Instant.parse("2026-11-27T07:12:30.123Z"));
		when(searchService.search("user-a", SearchQuery.of("q", null, null, null)))
			.thenReturn(new SearchResult(List.of(hit)));

		CallToolResult result = tools.searchPastQa("q", null, null, null);

		verify(searchService).search("user-a", new SearchQuery("q", SearchQuery.DEFAULT_TOP_K, null, null, false));
		assertThat(result.structuredContent()).isInstanceOfSatisfying(Map.class, structured -> {
			var first = (Map<?, ?>) ((List<?>) structured.get("results")).getFirst();
			assertThat(first.containsKey("latestFeedback")).isTrue();
			assertThat(first.get("latestFeedback")).isNull();
			assertThat(first.get("tags")).isEqualTo(List.of());
		});
	}

	@Test
	void returnsEmptyListWhenNothingMatches() {
		when(searchService.search(anyString(), any())).thenReturn(SearchResult.empty());

		CallToolResult result = tools.searchPastQa("처음 묻는 질문", null, null, null);

		assertThat(result.isError()).isNotEqualTo(Boolean.TRUE);
		assertThat(result.structuredContent()).isEqualTo(Map.of("results", List.of()));
	}

	@Test
	void rejectsInvalidInputBeforeSearching() {
		CallToolResult blank = tools.searchPastQa("  ", null, null, null);
		CallToolResult tooMany = tools.searchPastQa("q", SearchQuery.MAX_TOP_K + 1, null, null);

		assertThat(blank.isError()).isTrue();
		assertThat(blank.structuredContent()).isInstanceOfSatisfying(Map.class,
				error -> assertThat(error.get("code")).isEqualTo(CommonErrorCode.VALIDATION_FAILED.code()));
		assertThat(tooMany.isError()).isTrue();
		verifyNoInteractions(searchService);
	}

	@Test
	void mapsSearchFailuresToToolErrors() {
		when(searchService.search(anyString(), any()))
			.thenThrow(new ApiException(SearchErrorCode.SEARCH_UNAVAILABLE))
			.thenThrow(new ApiException(CommonErrorCode.RATE_LIMITED));

		CallToolResult unavailable = tools.searchPastQa("q", null, null, null);
		CallToolResult limited = tools.searchPastQa("q", null, null, null);

		assertThat(unavailable.isError()).isTrue();
		assertThat(unavailable.content()).singleElement()
			.isInstanceOfSatisfying(TextContent.class, content -> assertThat(content.text())
				.isEqualTo("[SEARCH_UNAVAILABLE] " + SearchErrorCode.SEARCH_UNAVAILABLE.message()));
		assertThat(unavailable.structuredContent()).isEqualTo(Map.of("code", "SEARCH_UNAVAILABLE", "message",
				SearchErrorCode.SEARCH_UNAVAILABLE.message()));
		assertThat(limited.structuredContent()).isInstanceOfSatisfying(Map.class,
				error -> assertThat(error.get("code")).isEqualTo(CommonErrorCode.RATE_LIMITED.code()));
	}

	@Test
	void awsErrorDetailIsNotExposed() {
		when(searchService.search(anyString(), any()))
			.thenThrow(ResourceNotFoundException.builder().message("table secret-table not found").build());

		CallToolResult result = tools.searchPastQa("q", null, null, null);

		assertThat(result.isError()).isTrue();
		assertThat(result.structuredContent())
			.isEqualTo(Map.of("code", "COMMON_500", "message", "서버 오류가 발생했습니다."));
	}

	private static SearchHit hitOf(String qaId) {
		return new SearchHit(qaId, "q", "a", Domain.TECH, List.of(), null, Verification.UNVERIFIED,
				Instant.parse("2026-11-27T07:12:30Z"));
	}

	private static List<String> qaIdsOf(CallToolResult result) {
		var structured = (Map<?, ?>) result.structuredContent();
		return ((List<?>) structured.get("results")).stream()
			.map(hit -> (String) ((Map<?, ?>) hit).get("qaId"))
			.toList();
	}

}
