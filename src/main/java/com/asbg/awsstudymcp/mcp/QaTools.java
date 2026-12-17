package com.asbg.awsstudymcp.mcp;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.mcp.annotation.McpTool;
import org.springframework.ai.mcp.annotation.McpToolParam;
import org.springframework.stereotype.Component;

import com.asbg.awsstudymcp.qa.enums.Domain;
import com.asbg.awsstudymcp.qa.enums.Rating;
import com.asbg.awsstudymcp.auth.CurrentUserProvider;
import com.asbg.awsstudymcp.common.ApiException;
import com.asbg.awsstudymcp.common.CommonErrorCode;
import com.asbg.awsstudymcp.qa.QaService;

import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import software.amazon.awssdk.core.exception.SdkException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

@Component
public class QaTools {

	private static final Logger log = LoggerFactory.getLogger(QaTools.class);
	private static final TypeReference<LinkedHashMap<String, Object>> STRUCTURED_TYPE = new TypeReference<>() {
	};

	private final QaService qaService;
	private final CurrentUserProvider currentUser;
	private final JsonMapper jsonMapper;

	public QaTools(QaService qaService, CurrentUserProvider currentUser, JsonMapper jsonMapper) {
		this.qaService = qaService;
		this.currentUser = currentUser;
		this.jsonMapper = jsonMapper;
	}

	@McpTool(name = "save_qa", description = """
			AWS 학습 중 나눈 질문과 답변을 사용자의 학습 노트에 저장한다.
			AWS 자격증(CLF) 관련 질문에 답한 직후, 사용자가 원하면 호출한다.
			ask_study로 받은 답변은 이미 저장되었으므로 다시 저장하지 않는다.
			저장 결과로 qaId를 돌려주며, 이후 rate_answer와 delete_qa에 이 qaId를 쓴다.
			domain은 가능하면 반드시 분류하고, 어느 영역인지 정말 판단하기 어려울 때만 생략한다.
			저장할 때마다 새 UUID를 idempotencyKey로 보낸다. 응답을 받지 못해 같은 저장을 다시 시도할 때만 \
			같은 키와 같은 내용을 그대로 보낸다.""")
	public CallToolResult saveQa(
			@McpToolParam(description = "사용자가 한 질문 원문") String question,
			@McpToolParam(description = "질문에 대한 답변 원문") String answer,
			@McpToolParam(description = """
					CLF 시험 도메인. CONCEPTS(클라우드 개념), SECURITY(보안·규정 준수), \
					TECH(클라우드 기술·서비스), BILLING(요금·결제·지원), UNCLASSIFIED(분류 불가). \
					생략하면 UNCLASSIFIED로 저장된다.""", required = false) Domain domain,
			@McpToolParam(description = "세부 주제 태그 (예: [\"iam\", \"vpc\"])", required = false) List<String> tags,
			@McpToolParam(description = """
					중복 저장을 막는 키. 저장 요청마다 새 UUID를 쓴다. 공백 없이 128자 이하, 24시간 동안 유효하다. \
					생략하면 중복 확인 없이 저장한다.""", required = false) String idempotencyKey) {
		return call("save_qa", () -> qaService.save(currentUser.currentUserId(), question, answer, domain, tags,
				idempotencyKey));
	}

	@McpTool(name = "rate_answer", description = """
			저장된 Q&A에 대한 사용자의 이해도를 기록한다.
			UNDERSTOOD(이해했어요), CONFUSED(아직 헷갈려요), WRONG(틀린 것 같아요) 중 하나를 고른다.""")
	public CallToolResult rateAnswer(
			@McpToolParam(description = "save_qa가 돌려준 qaId") String qaId,
			@McpToolParam(description = "UNDERSTOOD, CONFUSED, WRONG 중 하나") Rating rating) {
		return call("rate_answer", () -> {
			var rated = qaService.rate(currentUser.currentUserId(), qaId, rating);
			return new RateAnswerResult(rated.qaId(), rated.latestFeedback());
		});
	}

	@McpTool(name = "delete_qa", description = "사용자 본인의 Q&A 기록을 삭제한다. 삭제 전에 사용자에게 확인을 받는다.")
	public CallToolResult deleteQa(@McpToolParam(description = "삭제할 qaId") String qaId) {
		return call("delete_qa", () -> qaService.delete(currentUser.currentUserId(), qaId));
	}

	// 예외를 그대로 던지면 프레임워크가 오류 메시지를 두 번 붙여서 결과 객체를 직접 만든다.
	// structuredContent를 지원하지 않는 클라이언트도 있어 같은 결과를 text에도 JSON으로 넣는다.
	private CallToolResult call(String tool, Supplier<?> action) {
		CallToolResult result;
		try {
			Map<String, Object> structured = jsonMapper.convertValue(action.get(), STRUCTURED_TYPE);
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
		logCall(tool, result);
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

	// 질문·답변 원문은 남기지 않고 도구 이름과 결과 코드만 남긴다. requestId는 MDC로 함께 기록된다.
	private static void logCall(String tool, CallToolResult result) {
		boolean failed = Boolean.TRUE.equals(result.isError());
		var event = failed ? log.atWarn() : log.atInfo();
		event = event.addKeyValue("tool", tool).addKeyValue("isError", failed);
		if (failed && result.structuredContent() instanceof Map<?, ?> error) {
			event = event.addKeyValue("errorCode", error.get("code"));
		}
		event.log("MCP 도구 호출");
	}

	record RateAnswerResult(String qaId, Rating rating) {
	}

}
