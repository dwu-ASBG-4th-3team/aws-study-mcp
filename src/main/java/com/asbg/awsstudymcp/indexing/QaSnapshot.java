package com.asbg.awsstudymcp.indexing;

import java.time.Instant;
import java.util.Map;

import com.asbg.awsstudymcp.qa.enums.Domain;
import com.asbg.awsstudymcp.qa.enums.EmbeddingStatus;
import com.asbg.awsstudymcp.qa.enums.Rating;
import com.asbg.awsstudymcp.qa.enums.Verification;

import software.amazon.awssdk.services.dynamodb.model.AttributeValue;

/**
 * 인덱싱 Lambda가 읽는 QA 값. QaItem 전체가 아니라 인덱싱에 필요한 속성만 저수준으로 읽는다.
 * @param indexedVersion 현재 벡터가 반영한 version. 아직 없으면 null
 * @param embeddingModel 마지막으로 인덱싱을 끝낸 모델. 아직 없으면 null
 * @param updatedAt 사용자 쓰기(저장·평가) 시각. 인덱싱 Lambda는 바꾸지 않는다
 * @param embeddingAttempts 재처리 발행 횟수. 없으면 0
 */
record QaSnapshot(String userId, String qaId, String question, Domain domain, Rating latestFeedback,
		Verification verification, Instant createdAt, long version, EmbeddingStatus embeddingStatus,
		Long indexedVersion, String embeddingModel, Instant updatedAt, int embeddingAttempts) {

	/** 같은 버전·같은 모델로 인덱싱이 끝났는지. 평가로 version이 오르거나 모델이 바뀌면 false다. */
	boolean isIndexed(String currentModel) {
		return embeddingStatus == EmbeddingStatus.COMPLETED && indexedVersion != null && indexedVersion == version
				&& currentModel.equals(embeddingModel);
	}

	static QaSnapshot from(Map<String, AttributeValue> item) {
		return new QaSnapshot(s(item, "userId"), s(item, "qaId"), s(item, "question"),
				e(Domain.class, s(item, "domain")), e(Rating.class, s(item, "latestFeedback")),
				e(Verification.class, s(item, "verification")), instant(s(item, "createdAt")),
				n(item, "version") == null ? 0 : n(item, "version"),
				e(EmbeddingStatus.class, s(item, "embeddingStatus")), n(item, "indexedVersion"),
				s(item, "embeddingModel"), instant(s(item, "updatedAt")),
				n(item, "embeddingAttempts") == null ? 0 : n(item, "embeddingAttempts").intValue());
	}

	private static String s(Map<String, AttributeValue> item, String name) {
		AttributeValue value = item.get(name);
		return value == null ? null : value.s();
	}

	private static Long n(Map<String, AttributeValue> item, String name) {
		AttributeValue value = item.get(name);
		return value == null || value.n() == null ? null : Long.valueOf(value.n());
	}

	private static Instant instant(String value) {
		return value == null ? null : Instant.parse(value);
	}

	private static <E extends Enum<E>> E e(Class<E> type, String value) {
		return value == null ? null : Enum.valueOf(type, value);
	}

}
