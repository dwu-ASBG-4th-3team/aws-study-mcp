package com.asbg.awsstudymcp.search;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import com.asbg.awsstudymcp.auth.CurrentUserProvider;
import com.asbg.awsstudymcp.common.ApiException;
import com.asbg.awsstudymcp.common.CommonErrorCode;
import com.asbg.awsstudymcp.common.GlobalExceptionHandler;
import com.asbg.awsstudymcp.qa.enums.Domain;
import com.asbg.awsstudymcp.qa.enums.Rating;
import com.asbg.awsstudymcp.qa.enums.Verification;
import com.asbg.awsstudymcp.search.exception.SearchErrorCode;

class SearchApiTest {

	private final SearchService service = mock(SearchService.class);
	private final CurrentUserProvider user = mock(CurrentUserProvider.class);
	private MockMvc mvc;

	@BeforeEach
	void setup() {
		when(user.currentUserId()).thenReturn("alice");
		mvc = MockMvcBuilders.standaloneSetup(new SearchController(service, user))
			.setControllerAdvice(new GlobalExceptionHandler())
			.build();
	}

	private ResultActions search(String body) throws Exception {
		return mvc.perform(post("/api/search").contentType(MediaType.APPLICATION_JSON).content(body));
	}

	@Test
	void returnsHitsForTokenUserWithFilters() throws Exception {
		var hit = new SearchHit("qa1", "S3와 EBS 차이?", "S3는 객체 스토리지", Domain.TECH, List.of("s3"),
				Rating.CONFUSED, Verification.UNVERIFIED, Instant.parse("2026-11-27T07:12:30.123Z"));
		when(service.search(anyString(), any())).thenReturn(new SearchResult(List.of(hit)));

		search("""
				{"query":"  S3 EBS  ","topK":3,"domain":"TECH","feedback":"CONFUSED","userId":"bob"}
				""").andExpect(status().isOk())
			.andExpect(jsonPath("$.isSuccess").value(true))
			.andExpect(jsonPath("$.code").value("COMMON_200"))
			.andExpect(jsonPath("$.result.results[0].qaId").value("qa1"))
			.andExpect(jsonPath("$.result.results[0].answerPreview").value("S3는 객체 스토리지"))
			.andExpect(jsonPath("$.result.results[0].latestFeedback").value("CONFUSED"))
			.andExpect(jsonPath("$.result.results[0].createdAt").value("2026-11-27T07:12:30.123Z"))
			.andExpect(jsonPath("$.result.results[0].similarity").doesNotHaveJsonPath());

		var captor = ArgumentCaptor.forClass(SearchQuery.class);
		verify(service).search(eq("alice"), captor.capture());
		assertThat(captor.getValue()).isEqualTo(new SearchQuery("S3 EBS", 3, Domain.TECH, Rating.CONFUSED, false));
	}

	@Test
	void defaultsAndEmptyResult() throws Exception {
		when(service.search(anyString(), any())).thenReturn(SearchResult.empty());

		search("{\"query\":\"IAM\"}").andExpect(status().isOk())
			.andExpect(jsonPath("$.result.results").isEmpty());

		verify(service).search("alice", SearchQuery.of("IAM", null, null, null));
	}

	@ParameterizedTest
	@ValueSource(strings = { "{}", "{\"query\":\"   \"}", "{\"query\":\"a\",\"topK\":0}",
			"{\"query\":\"a\",\"topK\":11}", "{\"query\":\"a\",\"domain\":\"tech\"}",
			"{\"query\":\"a\",\"feedback\":\"0\"}", "{\"query\":\"a\",\"topK\":\"many\"}", "not json" })
	void rejectsInvalidInput(String body) throws Exception {
		search(body).andExpect(status().isBadRequest())
			.andExpect(jsonPath("$.isSuccess").value(false))
			.andExpect(jsonPath("$.code").value("COMMON_400"));
		verifyNoInteractions(service);
	}

	@Test
	void rejectsTooLongQuery() throws Exception {
		search("{\"query\":\"" + "a".repeat(SearchQuery.MAX_QUERY_LENGTH + 1) + "\"}")
			.andExpect(status().isBadRequest())
			.andExpect(jsonPath("$.message").value("query는 1000자 이하여야 합니다."));
	}

	@Test
	void namesInvalidField() throws Exception {
		search("{\"query\":\"a\",\"domain\":\"EC2\"}").andExpect(jsonPath("$.message").value("domain 값이 올바르지 않습니다."));
	}

	@Test
	void mapsServiceErrors() throws Exception {
		when(service.search(anyString(), any())).thenThrow(new ApiException(CommonErrorCode.RATE_LIMITED))
			.thenThrow(new ApiException(SearchErrorCode.SEARCH_UNAVAILABLE))
			.thenThrow(new ApiException(CommonErrorCode.INTERNAL_ERROR));

		search("{\"query\":\"a\"}").andExpect(status().isTooManyRequests())
			.andExpect(jsonPath("$.code").value("COMMON_429"));
		search("{\"query\":\"a\"}").andExpect(status().isServiceUnavailable())
			.andExpect(jsonPath("$.code").value("SEARCH_UNAVAILABLE"));
		search("{\"query\":\"a\"}").andExpect(status().isInternalServerError())
			.andExpect(jsonPath("$.code").value("COMMON_500"));
	}

	@Test
	void rejectsGet() throws Exception {
		mvc.perform(get("/api/search").param("query", "a")).andExpect(status().isMethodNotAllowed());
		verifyNoInteractions(service);
	}

}
