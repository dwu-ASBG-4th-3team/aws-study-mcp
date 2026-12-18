package com.asbg.awsstudymcp.mcp;

import java.util.LinkedHashMap;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.mcp.annotation.McpTool;
import org.springframework.ai.mcp.annotation.McpToolParam;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import com.asbg.awsstudymcp.auth.CurrentUserProvider;
import com.asbg.awsstudymcp.common.ApiException;
import com.asbg.awsstudymcp.common.CommonErrorCode;
import com.asbg.awsstudymcp.study.AskStudyService;

import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import software.amazon.awssdk.core.exception.SdkException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

@Component
@ConditionalOnProperty(name = "app.study.mcp.enabled", havingValue = "true")
public class StudyTools {

	private static final Logger log = LoggerFactory.getLogger(StudyTools.class);
	private static final TypeReference<LinkedHashMap<String, Object>> STRUCTURED_TYPE = new TypeReference<>() {
	};

	private final AskStudyService study;
	private final CurrentUserProvider currentUser;
	private final JsonMapper json;

	public StudyTools(AskStudyService study, CurrentUserProvider currentUser, JsonMapper json) {
		this.study = study;
		this.currentUser = currentUser;
		this.json = json;
	}

	@McpTool(name = "ask_study", description = "AWS CLF 학습 질문에 답하고 질문과 답변을 학습 기록에 자동 저장한다.")
	public CallToolResult askStudy(
			@McpToolParam(description = "비어 있지 않은 학습 질문 (최대 2,000자)") String question,
			@McpToolParam(description = "요청마다 새 키를 사용한다. 동일 요청을 재시도할 때만 같은 키를 사용한다.",
					required = false) String idempotencyKey) {
		try {
			var response = study.askStudy(currentUser.currentUserId(), new AskStudyService.Request(question, idempotencyKey));
			Map<String, Object> structured = json.convertValue(response, STRUCTURED_TYPE);
			log.atInfo().addKeyValue("tool", "ask_study").addKeyValue("isError", false).log("MCP 도구 호출");
			return CallToolResult.builder()
				.addTextContent(json.writeValueAsString(structured))
				.structuredContent(structured)
				.isError(false)
				.build();
		} catch (ApiException e) {
			return error(e);
		} catch (SdkException e) {
			log.error("AWS 호출 실패", e);
			return error(new ApiException(CommonErrorCode.INTERNAL_ERROR));
		}
	}

	private static CallToolResult error(ApiException e) {
		log.atWarn().addKeyValue("tool", "ask_study").addKeyValue("isError", true)
			.addKeyValue("errorCode", e.code().code()).log("MCP 도구 호출");
		return CallToolResult.builder()
			.isError(true)
			.addTextContent(e.toToolMessage())
			.structuredContent(Map.of("code", e.code().code(), "message", e.getMessage()))
			.build();
	}
}
