package com.asbg.awsstudymcp.mcp;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.mcp.annotation.McpTool;
import org.springframework.ai.mcp.annotation.McpToolParam;
import org.springframework.stereotype.Component;

import com.asbg.awsstudymcp.auth.CurrentUserProvider;
import com.asbg.awsstudymcp.common.ApiException;
import com.asbg.awsstudymcp.common.CommonErrorCode;
import com.asbg.awsstudymcp.common.Timestamps;
import com.asbg.awsstudymcp.qa.enums.Domain;
import com.asbg.awsstudymcp.qa.enums.Rating;
import com.asbg.awsstudymcp.qa.enums.Verification;
import com.asbg.awsstudymcp.search.SearchHit;
import com.asbg.awsstudymcp.search.SearchQuery;
import com.asbg.awsstudymcp.search.SearchService;

import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import software.amazon.awssdk.core.exception.SdkException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

@Component
public class SearchTools {

	private static final Logger log = LoggerFactory.getLogger(SearchTools.class);
	private static final String TOOL = "search_past_qa";
	private static final TypeReference<LinkedHashMap<String, Object>> STRUCTURED_TYPE = new TypeReference<>() {
	};

	private final SearchService searchService;
	private final CurrentUserProvider currentUser;
	private final JsonMapper jsonMapper;

	public SearchTools(SearchService searchService, CurrentUserProvider currentUser, JsonMapper jsonMapper) {
		this.searchService = searchService;
		this.currentUser = currentUser;
		this.jsonMapper = jsonMapper;
	}

	@McpTool(name = TOOL, annotations = @McpTool.McpAnnotations(readOnlyHint = true), description = """
			사용자가 예전에 저장한 AWS 학습 Q&A 중 지금 질문과 의미가 비슷한 기록을 찾는다.
			같은 개념을 다시 물을 때, 예전에 헷갈려 한 내용을 떠올릴 때 호출한다.
			결과는 비슷한 순서로 정렬되며 answerPreview는 답변 앞부분만 담는다.""")
	public CallToolResult searchPastQa(
			@McpToolParam(description = "찾고 싶은 질문이나 개념 (1~1000자)") String query,
			@McpToolParam(description = "돌려받을 최대 개수 (1~10). 생략하면 5개", required = false) Integer topK,
			@McpToolParam(description = """
					CLF 시험 도메인으로 범위를 좁힌다. CONCEPTS, SECURITY, TECH, BILLING, UNCLASSIFIED 중 하나. \
					생략하면 전체에서 찾는다.""", required = false) Domain domain,
			@McpToolParam(description = """
					최근 이해도로 범위를 좁힌다. UNDERSTOOD, CONFUSED, WRONG 중 하나. \
					생략하면 이해도와 관계없이 찾는다.""", required = false) Rating feedback) {
		CallToolResult result;
		try {
			var found = searchService.search(currentUser.currentUserId(), SearchQuery.of(query, topK, domain, feedback));
			var response = new SearchPastQaResult(found.results().stream().map(Hit::from).toList());
			Map<String, Object> structured = jsonMapper.convertValue(response, STRUCTURED_TYPE);
			result = CallToolResult.builder()
				.addTextContent(jsonMapper.writeValueAsString(structured))
				.structuredContent(structured)
				.build();
		}
		catch (ApiException e) {
			result = error(e);
		}
		// AWS 오류 원문에는 계정 ID, 테이블 이름 등이 들어가므로 로그에만 남긴다.
		catch (SdkException e) {
			log.error("AWS 호출 실패", e);
			result = error(new ApiException(CommonErrorCode.INTERNAL_ERROR));
		}
		logCall(result);
		return result;
	}

	private static CallToolResult error(ApiException e) {
		Map<String, Object> structured = new LinkedHashMap<>();
		structured.put("code", e.code().code());
		structured.put("message", e.getMessage());
		return CallToolResult.builder()
			.isError(true)
			.addTextContent(e.toToolMessage())
			.structuredContent(structured)
			.build();
	}

	// 검색어 원문은 남기지 않고 도구 이름과 결과 코드만 남긴다. requestId는 MDC로 함께 기록된다.
	private static void logCall(CallToolResult result) {
		boolean failed = Boolean.TRUE.equals(result.isError());
		var event = failed ? log.atWarn() : log.atInfo();
		event = event.addKeyValue("tool", TOOL).addKeyValue("isError", failed);
		if (failed && result.structuredContent() instanceof Map<?, ?> error) {
			event = event.addKeyValue("errorCode", error.get("code"));
		}
		event.log("MCP 도구 호출");
	}

	record SearchPastQaResult(List<Hit> results) {
	}

	record Hit(String qaId, String question, String answerPreview, Domain domain, List<String> tags,
			Rating latestFeedback, Verification verification, String createdAt) {

		static Hit from(SearchHit hit) {
			return new Hit(hit.qaId(), hit.question(), hit.answerPreview(), hit.domain(), hit.tags(),
					hit.latestFeedback(), hit.verification(),
					hit.createdAt() == null ? null : Timestamps.format(hit.createdAt()));
		}
	}

}
