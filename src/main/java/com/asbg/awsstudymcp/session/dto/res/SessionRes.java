package com.asbg.awsstudymcp.session.dto.res;

import com.asbg.awsstudymcp.common.Timestamps;
import com.asbg.awsstudymcp.session.SessionItem;

public record SessionRes(String sessionId, String title, String createdAt, String updatedAt) {

	public static SessionRes from(SessionItem item) {
		return new SessionRes(item.getSessionId(), item.getTitle(), Timestamps.format(item.getCreatedAt()),
				Timestamps.format(item.getUpdatedAt()));
	}

}
