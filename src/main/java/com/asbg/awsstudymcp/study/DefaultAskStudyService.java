package com.asbg.awsstudymcp.study;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import com.asbg.awsstudymcp.common.ApiException;
import com.asbg.awsstudymcp.common.CommonErrorCode;
import com.asbg.awsstudymcp.qa.enums.Source;
import com.asbg.awsstudymcp.qa.enums.Verification;

@Service
public class DefaultAskStudyService implements AskStudyService {

	private final RagAnswerService rag;
	private final ObjectProvider<AskStudyPersistence> persistenceProvider;

	public DefaultAskStudyService(RagAnswerService rag, ObjectProvider<AskStudyPersistence> persistenceProvider) {
		this.rag = rag;
		this.persistenceProvider = persistenceProvider;
	}

	@Override
	public Response askStudy(String authenticatedUserId, Request request) {
		if (authenticatedUserId == null || authenticatedUserId.isBlank()) {
			throw new ApiException(CommonErrorCode.UNAUTHORIZED);
		}
		if (request == null) {
			throw new ApiException(CommonErrorCode.VALIDATION_FAILED);
		}
		AskStudyPersistence persistence = persistenceProvider.getIfAvailable();
		if (persistence == null) {
			throw new ApiException(CommonErrorCode.INTERNAL_ERROR, "AI 학습 기록 저장을 사용할 수 없습니다.");
		}
		return persistence.save(authenticatedUserId, request.question(), request.idempotencyKey(),
				() -> generateQa(authenticatedUserId, request.question()));
	}

	private AskStudyPersistence.GeneratedQa generateQa(String userId, String question) {
		var answer = rag.generate(userId, question);
		var classification = answer.classification();
		return new AskStudyPersistence.GeneratedQa(answer.answer(), classification.domain(), classification.tags(),
				classification.primaryTag(), Source.INTERNAL_AI, Verification.UNVERIFIED,
				answer.sources(), answer.referenceCount());
	}
}
