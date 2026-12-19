package com.asbg.awsstudymcp.search;

import java.util.Arrays;

import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.asbg.awsstudymcp.auth.CurrentUserProvider;
import com.asbg.awsstudymcp.common.ApiException;
import com.asbg.awsstudymcp.common.BaseResponse;
import com.asbg.awsstudymcp.common.CommonErrorCode;
import com.asbg.awsstudymcp.qa.enums.Domain;
import com.asbg.awsstudymcp.qa.enums.Rating;
import com.asbg.awsstudymcp.search.dto.SearchReq;

// REST-005 의미 검색. 질문 원문이 접근 로그·브라우저 기록에 남지 않도록 GET 쿼리 대신 POST 본문으로 받는다.
// userId는 요청에서 받지 않고 토큰의 sub만 쓴다.
@RestController
@RequestMapping("/api/search")
public class SearchController implements SearchControllerDoc {

	private final SearchService searchService;
	private final CurrentUserProvider currentUser;

	public SearchController(SearchService searchService, CurrentUserProvider currentUser) {
		this.searchService = searchService;
		this.currentUser = currentUser;
	}

	@Override
	@PostMapping
	public BaseResponse<SearchResult> search(@RequestBody SearchReq request) {
		var query = SearchQuery.of(request.query(), request.topK(), parse(Domain.class, "domain", request.domain()),
				parse(Rating.class, "feedback", request.feedback()));
		return BaseResponse.success(searchService.search(currentUser.currentUserId(), query));
	}

	private static <E extends Enum<E>> E parse(Class<E> type, String field, String value) {
		if (value == null) {
			return null;
		}
		return Arrays.stream(type.getEnumConstants())
			.filter(constant -> constant.name().equals(value))
			.findFirst()
			.orElseThrow(() -> new ApiException(CommonErrorCode.VALIDATION_FAILED, field + " 값이 올바르지 않습니다."));
	}

}
