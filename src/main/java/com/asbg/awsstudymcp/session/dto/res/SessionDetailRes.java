package com.asbg.awsstudymcp.session.dto.res;

import java.util.List;

// messages는 오래된 순. nextCursor는 더 오래된 메시지가 있을 때만 값이 있다.
public record SessionDetailRes(String sessionId, String title, String createdAt, String updatedAt,
		boolean hasUnrecordedMessages, List<MessageRes> messages, String nextCursor) {
}
