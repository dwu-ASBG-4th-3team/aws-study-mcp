package com.asbg.awsstudymcp.study;

import java.util.List;

import com.asbg.awsstudymcp.common.ApiException;
import com.asbg.awsstudymcp.common.CommonErrorCode;
import com.asbg.awsstudymcp.qa.enums.Domain;
import com.asbg.awsstudymcp.qa.enums.Verification;

public interface AskStudyService {

	int MAX_QUESTION_LENGTH = 2_000;
	int MAX_IDEMPOTENCY_KEY_LENGTH = 128;

	/**
	 * Generates an answer and returns the result after the learning record is saved.
	 * The MCP adapter provides the user ID from the authenticated request context.
	 * With an optional idempotency key, the service checks the user's previous
	 * request before calling the model. A completed request with the same key and
	 * normalized question returns the saved result within 24 hours. A different
	 * question or an in-progress request with the same key is a conflict.
	 * Concurrent requests must claim the key before generation to avoid duplicate
	 * model calls and saves. A deleted result must not be returned or recreated.
	 *
	 * @throws ApiException for invalid input, conflicts, or execution failures.
	 *         Use COMMON_400 for invalid input, COMMON_409 for conflicts,
	 *         QA_002 for deleted results, COMMON_429 for model rate limits,
	 *         and COMMON_500 for other generation or storage failures.
	 */
	Response askStudy(String authenticatedUserId, Request request) throws ApiException;

	record Request(String question, String idempotencyKey) {

		public Request(String question) {
			this(question, null);
		}

		public Request {
			if (question == null || question.isBlank() || question.length() > MAX_QUESTION_LENGTH) {
				throw new ApiException(CommonErrorCode.VALIDATION_FAILED,
						"question은 공백만으로 구성할 수 없으며 " + MAX_QUESTION_LENGTH + "자 이하여야 합니다.");
			}
			question = question.strip();

			if (idempotencyKey != null) {
				requireValidIdempotencyKey(idempotencyKey);
			}
		}

		static void requireValidIdempotencyKey(String idempotencyKey) {
			if (idempotencyKey.isEmpty() || idempotencyKey.length() > MAX_IDEMPOTENCY_KEY_LENGTH
					|| idempotencyKey.codePoints().anyMatch(c -> Character.isWhitespace(c) || Character.isSpaceChar(c))) {
				throw new ApiException(CommonErrorCode.VALIDATION_FAILED,
						"idempotencyKey는 공백 없이 1~" + MAX_IDEMPOTENCY_KEY_LENGTH + "자여야 합니다.");
			}
		}
	}

	/**
	 * Sources are QA IDs cited in the answer. Pass an empty list if no QA is cited.
	 * Reference count is the number of distinct QA records included in the model input.
	 */
	record Response(String qaId, String answer, Domain domain, List<String> sources,
			Verification verification, int referenceCount) {
		public Response {
			sources = sources == null ? List.of() : List.copyOf(sources);
		}
	}

}
