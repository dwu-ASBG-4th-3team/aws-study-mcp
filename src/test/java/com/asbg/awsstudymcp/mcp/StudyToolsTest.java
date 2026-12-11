package com.asbg.awsstudymcp.mcp;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.asbg.awsstudymcp.common.ApiException;
import com.asbg.awsstudymcp.common.CommonErrorCode;
import com.asbg.awsstudymcp.qa.enums.Domain;
import com.asbg.awsstudymcp.qa.enums.Verification;
import com.asbg.awsstudymcp.study.AskStudyService;

import tools.jackson.databind.json.JsonMapper;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class StudyToolsTest {

	private final AskStudyService study = mock(AskStudyService.class);
	private final StudyTools tools = new StudyTools(study, () -> "trusted-user", JsonMapper.builder().build());

	@Test
	void returnsStoredResultAndForwardsAuthenticatedUserAndKey() {
		var request = new AskStudyService.Request("질문", "retry-key");
		when(study.askStudy("trusted-user", request))
			.thenReturn(new AskStudyService.Response("saved-qa", "답변", Domain.TECH,
					List.of("ref"), Verification.UNVERIFIED, 1));

		var response = tools.askStudy(" 질문 ", "retry-key");

		assertEquals(Boolean.FALSE, response.isError());
		assertEquals(Map.of("qaId", "saved-qa", "answer", "답변", "domain", "TECH",
				"sources", List.of("ref"), "verification", "UNVERIFIED", "referenceCount", 1),
				response.structuredContent());
		verify(study).askStudy("trusted-user", request);
	}

	@Test
	void mapsValidationFailureToToolErrorBeforeCallingService() {
		var response = tools.askStudy(" ", null);

		assertEquals(Boolean.TRUE, response.isError());
		assertEquals("COMMON_400", ((Map<?, ?>) response.structuredContent()).get("code"));
		verifyNoInteractions(study);
	}

	@Test
	void propagatesRateLimitAsStructuredToolError() {
		when(study.askStudy("trusted-user", new AskStudyService.Request("질문")))
			.thenThrow(new ApiException(CommonErrorCode.RATE_LIMITED));

		var response = tools.askStudy("질문", null);

		assertEquals(Boolean.TRUE, response.isError());
		assertEquals(Map.of("code", "COMMON_429", "message", CommonErrorCode.RATE_LIMITED.message()),
				response.structuredContent());
	}
}
