package com.asbg.awsstudymcp.search;

import com.asbg.awsstudymcp.common.BaseResponse;
import com.asbg.awsstudymcp.search.dto.SearchReq;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;

// SearchController의 API 문서. 매핑과 구현은 Controller에 둔다. 명세: docs/search-api.md
@Tag(name = "Search", description = "의미 검색 API")
public interface SearchControllerDoc {

	@Operation(summary = "REST-005 의미 검색",
			description = "본인 QA 중 의미가 비슷한 기록을 유사도 높은 순으로 반환한다. 유사도 수치는 넣지 않으며, 결과가 없으면 빈 배열")
	@ApiResponse(responseCode = "200", description = "정상 (결과 없음 포함)", useReturnTypeSchema = true)
	@ApiResponse(responseCode = "400", description = "COMMON_400 입력 규칙 위반")
	@ApiResponse(responseCode = "401", description = "COMMON_401 인증 필요")
	@ApiResponse(responseCode = "429", description = "COMMON_429 임베딩 호출 한도 초과. 잠시 후 재시도")
	@ApiResponse(responseCode = "500", description = "COMMON_500 설정 오류")
	@ApiResponse(responseCode = "503", description = "SEARCH_UNAVAILABLE 임베딩·벡터 검색 일시 오류. 잠시 후 재시도")
	BaseResponse<SearchResult> search(SearchReq request);

}
