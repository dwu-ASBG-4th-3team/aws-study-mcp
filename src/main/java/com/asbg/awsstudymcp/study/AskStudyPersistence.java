package com.asbg.awsstudymcp.study;

import java.util.List;
import java.util.function.Supplier;

import com.asbg.awsstudymcp.qa.enums.Domain;
import com.asbg.awsstudymcp.qa.enums.Source;
import com.asbg.awsstudymcp.qa.enums.Verification;

/**
 * ③의 저장 서비스가 구현하는 ask_study 저장 계약.
 */
public interface AskStudyPersistence {

	/**
	 * 키가 있으면 사용자와 키를 기준으로 정규화된 질문을 비교하고, 생성 전에 키를 선점한다.
	 * 24시간 이내 완료된 동일 요청은 모델을 다시 호출하지 않고 기존 응답을 반환한다.
	 * 동일 키의 다른 요청 또는 진행 중인 요청은 충돌로 처리하고, 삭제된 결과는 다시 생성하지 않는다.
	 * 신규 요청에서만 generate를 호출한다. 생성 실패 시 QA를 저장하지 않으며 해당 작업의 선점을 해제한다.
	 * 저장 성공 시 QA와 재시도에 필요한 결과(sources 포함)를 원자적으로 확정하고 저장된 응답을 반환한다.
	 * 키가 없으면 독립 저장으로 처리한다. 실패는 ApiException으로 전달한다.
	 */
	AskStudyService.Response save(String authenticatedUserId, String question, String idempotencyKey,
			Supplier<GeneratedQa> generate);

	record GeneratedQa(String answer, Domain domain, List<String> tags, String primaryTag, Source source,
			Verification verification, List<String> sources, int referenceCount) {
	}
}
