package com.asbg.awsstudymcp.analytics;

import com.asbg.awsstudymcp.common.ErrorCode;

enum AnalyticsErrorCode implements ErrorCode {
	CONFIG(500, "ANALYTICS_001", "분석 결과 저장소 설정 또는 접근 권한을 확인해주세요."),
	INVALID(500, "ANALYTICS_002", "분석 결과 데이터가 올바르지 않습니다."),
	UNAVAILABLE(503, "ANALYTICS_003", "분석 결과 저장소를 일시적으로 사용할 수 없습니다."),
	TIMEOUT(504, "ANALYTICS_004", "분석 결과 조회 시간이 초과되었습니다.");

	private final int status;
	private final String code;
	private final String message;

	AnalyticsErrorCode(int status, String code, String message) {
		this.status = status;
		this.code = code;
		this.message = message;
	}

	public int httpStatus() { return status; }
	public String code() { return code; }
	public String message() { return message; }
}
