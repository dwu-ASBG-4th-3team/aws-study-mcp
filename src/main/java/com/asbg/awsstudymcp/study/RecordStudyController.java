package com.asbg.awsstudymcp.study;

import java.util.List;

import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import com.asbg.awsstudymcp.auth.CurrentUserProvider;
import com.asbg.awsstudymcp.common.BaseResponse;

import io.swagger.v3.oas.annotations.Operation;

@RestController
public class RecordStudyController {

	private final CurrentUserProvider currentUser;
	private final RecordStudyService study;

	public RecordStudyController(CurrentUserProvider currentUser, RecordStudyService study) {
		this.currentUser = currentUser;
		this.study = study;
	}

	@Operation(summary = "대화를 요약해 학습 기록으로 저장")
	@PostMapping("/api/sessions/{sessionId}/records")
	public BaseResponse<SaveResponse> save(@PathVariable String sessionId, @RequestBody SaveRequest request) {
		return BaseResponse.success(new SaveResponse(study.save(
				currentUser.currentUserId(), sessionId, request.idempotencyKey())));
	}

	public record SaveRequest(String idempotencyKey) {
	}

	public record SaveResponse(List<String> qaIds) {
	}
}
