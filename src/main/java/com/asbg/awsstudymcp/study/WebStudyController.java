package com.asbg.awsstudymcp.study;

import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import com.asbg.awsstudymcp.auth.CurrentUserProvider;
import com.asbg.awsstudymcp.common.BaseResponse;
import com.asbg.awsstudymcp.session.dto.res.MessageRes;

import io.swagger.v3.oas.annotations.Operation;

@RestController
public class WebStudyController {

	private final CurrentUserProvider currentUser;
	private final WebStudyService study;

	public WebStudyController(CurrentUserProvider currentUser, WebStudyService study) {
		this.currentUser = currentUser;
		this.study = study;
	}

	@Operation(summary = "웹 AI에 질문하고 대화 메시지 저장")
	@PostMapping("/api/sessions/{sessionId}/messages")
	public BaseResponse<MessageRes> answer(@PathVariable String sessionId, @RequestBody QuestionRequest request) {
		return BaseResponse.success(study.answer(currentUser.currentUserId(), sessionId, request.question()));
	}

	public record QuestionRequest(String question) {
	}
}
