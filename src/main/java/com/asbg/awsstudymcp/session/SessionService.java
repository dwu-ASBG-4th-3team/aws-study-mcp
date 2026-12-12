package com.asbg.awsstudymcp.session;

import java.time.Clock;
import java.util.Comparator;
import java.util.List;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import com.asbg.awsstudymcp.common.ApiException;
import com.asbg.awsstudymcp.common.CommonErrorCode;
import com.asbg.awsstudymcp.common.Timestamps;
import com.asbg.awsstudymcp.common.Ulid;
import com.asbg.awsstudymcp.common.pagination.CursorCodec;
import com.asbg.awsstudymcp.common.pagination.CursorPageRes;
import com.asbg.awsstudymcp.common.pagination.PageLimit;
import com.asbg.awsstudymcp.message.MessageItem;
import com.asbg.awsstudymcp.message.MessageRepository;
import com.asbg.awsstudymcp.session.dto.res.MessageRes;
import com.asbg.awsstudymcp.session.dto.res.SessionDeleteRes;
import com.asbg.awsstudymcp.session.dto.res.SessionDetailRes;
import com.asbg.awsstudymcp.session.dto.res.SessionRes;
import com.asbg.awsstudymcp.session.dto.res.SessionTitleRes;

@Service
public class SessionService {

	static final int MAX_TITLE_LENGTH = 50;
	private static final String LIST_SCOPE = "session";
	private static final String MESSAGE_SCOPE_PREFIX = "session-messages:";

	// updatedAt 내림차순, 같으면 sessionId 내림차순
	private static final Comparator<Position> NEWEST_FIRST = Comparator.comparing(Position::updatedAt)
		.thenComparing(Position::sessionId)
		.reversed();

	private final SessionRepository sessions;
	private final MessageRepository messages;
	private final Clock clock;

	@Autowired
	public SessionService(SessionRepository sessions, MessageRepository messages) {
		this(sessions, messages, Clock.systemUTC());
	}

	SessionService(SessionRepository sessions, MessageRepository messages, Clock clock) {
		this.sessions = sessions;
		this.messages = messages;
		this.clock = clock;
	}

	// GSI 없이 전부 읽어 정렬한 뒤 커서 다음 위치부터 자른다. 커서의 세션이 없어져도 위치 비교는 가능하다.
	public CursorPageRes<SessionRes> list(String userId, Integer limit, String cursor) {
		int size = PageLimit.resolve(limit);
		Position after = cursor == null ? null : decodePosition(userId, cursor);
		List<SessionItem> found = sessions.findAll(userId)
			.stream()
			.filter(item -> after == null || NEWEST_FIRST.compare(Position.of(item), after) > 0)
			.sorted(Comparator.comparing(Position::of, NEWEST_FIRST))
			.limit(size + 1L)
			.toList();
		List<SessionItem> page = found.subList(0, Math.min(size, found.size()));
		String nextCursor = null;
		if (found.size() > size) {
			Position last = Position.of(page.getLast());
			nextCursor = CursorCodec.encode(userId, LIST_SCOPE, List.of(last.updatedAt(), last.sessionId()));
		}
		return new CursorPageRes<>(page.stream().map(SessionRes::from).toList(), nextCursor);
	}

	public SessionRes create(String userId) {
		SessionItem session = SessionItem.create(userId, Ulid.next(), clock.instant());
		sessions.create(session);
		return SessionRes.from(session);
	}

	// 커서가 없으면 최신 메시지부터, 있으면 그보다 오래된 메시지를 읽는다. 페이지 안에서는 오래된 순이다.
	public SessionDetailRes get(String userId, String sessionId, Integer limit, String cursor) {
		SessionIds.require(sessionId);
		SessionItem session = sessions.find(userId, sessionId).orElseThrow(SessionIds::notFound);
		int size = PageLimit.resolve(limit);
		String scope = MESSAGE_SCOPE_PREFIX + sessionId;
		String before = cursor == null ? null : CursorCodec.decode(userId, scope, cursor, 1).getFirst();

		// 다음 페이지가 있는지 알 수 있도록 하나 더 읽는다.
		List<MessageItem> found = messages.findNewest(userId, sessionId, before, size + 1);
		List<MessageItem> page = found.subList(0, Math.min(size, found.size()));
		String nextCursor = found.size() > size
				? CursorCodec.encode(userId, scope, List.of(page.getLast().getMessageId()))
				: null;

		// 이전 페이지를 보고 있어도 판단 기준은 세션의 최신 메시지다.
		List<MessageItem> latest = before == null ? page : messages.findNewest(userId, sessionId, null, 1);
		String recorded = session.getLastRecordedMessageId();
		boolean unrecorded = !latest.isEmpty()
				&& (recorded == null || latest.getFirst().getMessageId().compareTo(recorded) > 0);

		return new SessionDetailRes(session.getSessionId(), session.getTitle(),
				Timestamps.format(session.getCreatedAt()), Timestamps.format(session.getUpdatedAt()), unrecorded,
				page.reversed().stream().map(MessageRes::from).toList(), nextCursor);
	}

	public SessionTitleRes rename(String userId, String sessionId, String title) {
		SessionIds.require(sessionId);
		String stripped = title == null ? "" : title.strip();
		int length = stripped.codePointCount(0, stripped.length());
		if (length < 1 || length > MAX_TITLE_LENGTH) {
			throw new ApiException(CommonErrorCode.VALIDATION_FAILED, "title은 1~" + MAX_TITLE_LENGTH + "자여야 합니다.");
		}
		SessionItem session = sessions.rename(userId, sessionId, stripped, clock.instant())
			.orElseThrow(SessionIds::notFound);
		return new SessionTitleRes(sessionId, session.getTitle(), Timestamps.format(session.getUpdatedAt()));
	}

	// SESSION을 먼저 지워 새 MESSAGE 저장을 막은 뒤 MESSAGE를 지운다.
	// 중간에 실패하면 같은 요청을 다시 보내 남은 MESSAGE를 지울 수 있다. QA 등 다른 항목은 건드리지 않는다.
	public SessionDeleteRes delete(String userId, String sessionId) {
		SessionIds.require(sessionId);
		boolean sessionDeleted = sessions.delete(userId, sessionId);
		int messageCount = messages.deleteAll(userId, sessionId);
		if (!sessionDeleted && messageCount == 0) {
			throw SessionIds.notFound();
		}
		return new SessionDeleteRes(sessionId, true);
	}

	private static Position decodePosition(String userId, String cursor) {
		List<String> values = CursorCodec.decode(userId, LIST_SCOPE, cursor, 2);
		return new Position(values.get(0), values.get(1));
	}

	// 목록 정렬 위치. updatedAt은 자릿수가 고정된 문자열이라 문자열 비교가 시간순이다.
	private record Position(String updatedAt, String sessionId) {

		static Position of(SessionItem item) {
			return new Position(Timestamps.format(item.getUpdatedAt()), item.getSessionId());
		}

	}

}
