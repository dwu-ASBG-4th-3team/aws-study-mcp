package com.asbg.awsstudymcp.session;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

public interface SessionRepository {

	// 같은 키의 항목이 이미 있으면 덮어쓰지 않고 실패한다.
	void create(SessionItem session);

	// 강한 일관성 조회
	Optional<SessionItem> find(String userId, String sessionId);

	// 사용자의 모든 세션. 정렬하지 않는다.
	List<SessionItem> findAll(String userId);

	// title과 updatedAt만 바꾼다. 세션이 없으면 빈 값. updatedAt은 항상 이전보다 커진다.
	Optional<SessionItem> rename(String userId, String sessionId, String title, Instant now);

	// 대상이 없으면 false
	boolean delete(String userId, String sessionId);

}
