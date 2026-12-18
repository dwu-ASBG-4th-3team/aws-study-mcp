package com.asbg.awsstudymcp.session;

import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.asbg.awsstudymcp.auth.CurrentUserProvider;
import com.asbg.awsstudymcp.common.BaseResponse;
import com.asbg.awsstudymcp.common.pagination.CursorPageRes;
import com.asbg.awsstudymcp.session.dto.req.SessionTitleReq;
import com.asbg.awsstudymcp.session.dto.res.SessionDeleteRes;
import com.asbg.awsstudymcp.session.dto.res.SessionDetailRes;
import com.asbg.awsstudymcp.session.dto.res.SessionRes;
import com.asbg.awsstudymcp.session.dto.res.SessionTitleRes;

// 웹 대화 세션 API. userId는 요청에서 받지 않는다.
@RestController
@RequestMapping("/api/sessions")
public class SessionController implements SessionControllerDoc {

	private final SessionService sessionService;
	private final CurrentUserProvider currentUser;

	public SessionController(SessionService sessionService, CurrentUserProvider currentUser) {
		this.sessionService = sessionService;
		this.currentUser = currentUser;
	}

	@Override
	@GetMapping
	public BaseResponse<CursorPageRes<SessionRes>> list(@RequestParam(required = false) Integer limit,
			@RequestParam(required = false) String cursor) {
		return BaseResponse.success(sessionService.list(currentUser.currentUserId(), limit, cursor));
	}

	@Override
	@PostMapping
	public BaseResponse<SessionRes> create() {
		return BaseResponse.success(sessionService.create(currentUser.currentUserId()));
	}

	@Override
	@GetMapping("/{sessionId}")
	public BaseResponse<SessionDetailRes> get(@PathVariable String sessionId,
			@RequestParam(required = false) Integer limit, @RequestParam(required = false) String cursor) {
		return BaseResponse.success(sessionService.get(currentUser.currentUserId(), sessionId, limit, cursor));
	}

	@Override
	@PatchMapping("/{sessionId}")
	public BaseResponse<SessionTitleRes> rename(@PathVariable String sessionId, @RequestBody SessionTitleReq request) {
		return BaseResponse.success(sessionService.rename(currentUser.currentUserId(), sessionId, request.title()));
	}

	@Override
	@DeleteMapping("/{sessionId}")
	public BaseResponse<SessionDeleteRes> delete(@PathVariable String sessionId) {
		return BaseResponse.success(sessionService.delete(currentUser.currentUserId(), sessionId));
	}

}
