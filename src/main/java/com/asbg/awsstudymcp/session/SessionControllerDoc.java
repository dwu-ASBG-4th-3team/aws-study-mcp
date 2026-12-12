package com.asbg.awsstudymcp.session;

import com.asbg.awsstudymcp.common.BaseResponse;
import com.asbg.awsstudymcp.common.pagination.CursorPageRes;
import com.asbg.awsstudymcp.session.dto.req.SessionTitleReq;
import com.asbg.awsstudymcp.session.dto.res.SessionDeleteRes;
import com.asbg.awsstudymcp.session.dto.res.SessionDetailRes;
import com.asbg.awsstudymcp.session.dto.res.SessionRes;
import com.asbg.awsstudymcp.session.dto.res.SessionTitleRes;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;

// SessionController의 API 문서. 매핑과 구현은 Controller에 둔다.
@Tag(name = "Session", description = "대화 세션 API")
public interface SessionControllerDoc {

	@Operation(summary = "세션 목록 조회", description = "최근 수정순. nextCursor가 null이면 마지막 페이지")
	BaseResponse<CursorPageRes<SessionRes>> list(
			@Parameter(description = "1~50, 기본 20") Integer limit,
			@Parameter(description = "이전 응답의 nextCursor") String cursor);

	@Operation(summary = "세션 생성", description = "본문 없음")
	BaseResponse<SessionRes> create();

	@Operation(summary = "세션 상세 조회",
			description = "커서가 없으면 최신 메시지부터. 한 페이지의 messages는 오래된 순이며 nextCursor는 더 이전 메시지를 가리킨다.")
	BaseResponse<SessionDetailRes> get(String sessionId,
			@Parameter(description = "1~50, 기본 20") Integer limit,
			@Parameter(description = "이전 응답의 nextCursor. 같은 세션에서만 사용") String cursor);

	@Operation(summary = "세션 제목 수정")
	BaseResponse<SessionTitleRes> rename(String sessionId, SessionTitleReq request);

	@Operation(summary = "세션 삭제", description = "세션과 대화를 완전 삭제한다. 학습 기록은 유지된다.")
	BaseResponse<SessionDeleteRes> delete(String sessionId);

}
