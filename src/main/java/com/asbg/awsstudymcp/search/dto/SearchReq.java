package com.asbg.awsstudymcp.search.dto;

import io.swagger.v3.oas.annotations.media.Schema;

// REST-005 요청 본문. domain·feedback은 문자열로 받아 직접 변환한다. enum으로 바로 받으면 숫자(순번)도 허용될 수 있다.
public record SearchReq(
		@Schema(description = "앞뒤 공백 제거 후 1~1000자", requiredMode = Schema.RequiredMode.REQUIRED,
				example = "S3와 EBS 차이") String query,
		@Schema(description = "1~10, 기본 5") Integer topK,
		@Schema(description = "없으면 전체", allowableValues = { "CONCEPTS", "SECURITY", "TECH", "BILLING",
				"UNCLASSIFIED" }) String domain,
		@Schema(description = "최근 이해도. 없으면 전체", allowableValues = { "UNDERSTOOD", "CONFUSED",
				"WRONG" }) String feedback) {
}
