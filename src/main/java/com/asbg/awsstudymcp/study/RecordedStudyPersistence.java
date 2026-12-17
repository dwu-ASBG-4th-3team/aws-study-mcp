package com.asbg.awsstudymcp.study;

import java.util.List;
import java.util.function.Supplier;

import com.asbg.awsstudymcp.qa.enums.EmbeddingStatus;
import com.asbg.awsstudymcp.qa.enums.Source;
import com.asbg.awsstudymcp.qa.enums.Verification;

/** ③의 복수 QA 트랜잭션과 멱등성 저장 연동 계약. */
public interface RecordedStudyPersistence {

	/**
	 * 같은 사용자·키·세션의 유효한 기존 결과를 먼저 확인하고, 신규 요청만 prepare를 호출한다.
	 * 키는 미리 선점하지 않는다. 같은 키의 동시 요청은 prepare를 각각 호출할 수 있지만 저장은 한 번만 되고,
	 * 늦은 요청은 먼저 저장한 결과를 받는다. 확정 시 세션 존재와 기존 저장 위치를 확인하고
	 * QA, 멱등성 결과, 마지막 메시지 ID를 한 트랜잭션으로 저장한다. 실패 시 부분 저장을 하지 않는다.
	 */
	List<String> save(String userId, String sessionId, String idempotencyKey, Supplier<Batch> prepare);

	record Batch(String previousMessageId, String lastMessageId, List<GeneratedQa> records) {
	}

	record GeneratedQa(String question, String answer, RagAnswerService.Classification classification,
			Source source, Verification verification, EmbeddingStatus embeddingStatus, int referenceCount) {
	}
}
