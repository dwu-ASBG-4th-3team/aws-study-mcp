package com.asbg.awsstudymcp.study;

import org.springframework.stereotype.Service;

import com.asbg.awsstudymcp.common.ApiException;
import com.asbg.awsstudymcp.common.CommonErrorCode;
import com.asbg.awsstudymcp.message.MessageService;
import com.asbg.awsstudymcp.session.dto.res.MessageRes;

@Service
public class WebStudyService {

	private final MessageService messages;
	private final RagAnswerService rag;

	public WebStudyService(MessageService messages, RagAnswerService rag) {
		this.messages = messages;
		this.rag = rag;
	}

	public MessageRes answer(String authenticatedUserId, String sessionId, String question) {
		return answer(authenticatedUserId, sessionId, question, null);
	}

	public MessageRes answer(String authenticatedUserId, String sessionId, String question, String requestId) {
		String normalizedQuestion = new AskStudyService.Request(question).question();
		// findRecent은 세션 소유권을 확인하고 최대 5개를 오래된 순서로 반환한다.
		var recent = messages.findRecent(authenticatedUserId, sessionId).stream()
			.map(message -> new RagAnswerService.ConversationTurn(message.getQuestion(), message.getAnswer()))
			.toList();
		if (requestId != null) {
			messages.requirePendingAnswer(authenticatedUserId, sessionId, requestId);
		}
		var answer = rag.generate(authenticatedUserId, normalizedQuestion, recent);
		if (Thread.currentThread().isInterrupted()) {
			throw new ApiException(CommonErrorCode.CONFLICT, "답변 요청이 중단되었습니다.");
		}
		return MessageRes.from(requestId == null
				? messages.save(authenticatedUserId, sessionId, normalizedQuestion, answer.answer(), answer.referenceQaIds())
				: messages.save(authenticatedUserId, sessionId, normalizedQuestion, answer.answer(), answer.referenceQaIds(), requestId));
	}

	public void cancel(String userId, String sessionId, String requestId) {
		messages.cancelAnswer(userId, sessionId, requestId);
	}
}
