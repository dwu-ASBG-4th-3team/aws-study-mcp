package com.asbg.awsstudymcp.session.dto.req;

import io.swagger.v3.oas.annotations.media.Schema;

public record SessionTitleReq(
		@Schema(description = "앞뒤 공백 제거 후 1~50자", requiredMode = Schema.RequiredMode.REQUIRED)
		String title) {
}
