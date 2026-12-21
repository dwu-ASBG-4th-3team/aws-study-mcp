package com.asbg.awsstudymcp.message;

import java.time.Instant;
import java.util.List;

import com.asbg.awsstudymcp.session.SessionItem;

// 조회는 모두 강한 일관성이며 한 세션의 MESSAGE만 읽는다.
public interface MessageRepository {

	// 최신순으로 limit개까지. beforeMessageId가 있으면 그보다 오래된 것만 읽는다.
	List<MessageItem> findNewest(String userId, String sessionId, String beforeMessageId, int limit);

	// afterMessageId 이후(해당 ID 제외)를 오래된 순으로 전부. null이면 처음부터
	List<MessageItem> findAllAfter(String userId, String sessionId, String afterMessageId);

	// MESSAGE 저장과 SESSION 갱신을 한 트랜잭션으로 처리한다. newTitle이 null이면 제목을 유지한다.
	// 세션의 updatedAt이 읽은 값과 다르거나 다른 트랜잭션과 충돌하면 아무것도 저장하지 않고 false
	boolean save(MessageItem message, SessionItem readSession, Instant newUpdatedAt, String newTitle);

	boolean save(MessageItem message, SessionItem session, Instant updatedAt, String title, String requestId);

	boolean hasAnswerOutcome(String userId, String sessionId, String requestId);

	boolean cancelAnswer(String userId, String sessionId, String requestId);

	// 세션의 MESSAGE를 모두 삭제하고 삭제한 개수를 돌려준다. 하나라도 남으면 예외
	int deleteAll(String userId, String sessionId);

}
