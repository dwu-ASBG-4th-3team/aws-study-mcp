package com.asbg.awsstudymcp.search;

import java.util.List;

import com.asbg.awsstudymcp.qa.enums.Domain;
import com.asbg.awsstudymcp.qa.enums.Rating;

/**
 * 벡터 인덱스에서 가까운 QA를 찾는다. 결과는 벡터 key(qaId)와 유사도뿐이고,
 * 원문은 호출하는 쪽이 DynamoDB에서 다시 읽는다.
 */
public interface VectorSearchClient {

	/**
	 * @return 유사도 높은 순
	 * @throws VectorSearchException 벡터 저장소 호출 실패
	 */
	List<VectorMatch> query(List<Float> vector, int topK, VectorFilter filter);

	/** @param similarity 1 - cosine 거리. 1에 가까울수록 비슷하다. */
	record VectorMatch(String qaId, double similarity) {
	}

	/**
	 * 벡터 메타데이터 필터. userId는 항상 건다.
	 * @param domain null이면 전체
	 * @param feedback null이면 전체
	 */
	record VectorFilter(String userId, Domain domain, Rating feedback) {

		public VectorFilter {
			if (userId == null || userId.isBlank()) {
				throw new IllegalArgumentException("userId is required");
			}
		}

	}

	/** retryable이 true면 잠시 뒤 다시 시도할 수 있는 오류(호출 한도, 서버 오류, 네트워크)다. */
	class VectorSearchException extends RuntimeException {

		private final boolean retryable;

		public VectorSearchException(String message, boolean retryable, Throwable cause) {
			super(message, cause);
			this.retryable = retryable;
		}

		public boolean isRetryable() {
			return retryable;
		}

	}

}
