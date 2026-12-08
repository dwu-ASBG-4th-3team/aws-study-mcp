package com.asbg.awsstudymcp.session;

import com.asbg.awsstudymcp.common.ApiException;
import com.asbg.awsstudymcp.session.exception.SessionErrorCode;

// 요청으로 받은 sessionId를 DynamoDB 조회 전에 확인한다.
public final class SessionIds {

	// 서버가 만드는 sessionId는 26자다.
	private static final int MAX_LENGTH = 100;

	private SessionIds() {
	}

	// '#'은 SK 구분자라서 허용하면 다른 범위를 조회하게 된다.
	public static void require(String sessionId) {
		if (sessionId == null || sessionId.isBlank() || sessionId.length() > MAX_LENGTH || sessionId.contains("#")) {
			throw notFound();
		}
	}

	// 다른 사용자의 세션인지 드러나지 않도록 404로 통일
	public static ApiException notFound() {
		return new ApiException(SessionErrorCode.SESSION_NOT_FOUND);
	}

}
