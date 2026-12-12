package com.asbg.awsstudymcp.session.dto.res;

import com.asbg.awsstudymcp.common.Timestamps;
import com.asbg.awsstudymcp.message.MessageItem;

// referenceQaIds는 내부 데이터라 내보내지 않는다.
public record MessageRes(String messageId, String question, String answer, int referenceCount, String createdAt) {

	public static MessageRes from(MessageItem item) {
		return new MessageRes(item.getMessageId(), item.getQuestion(), item.getAnswer(), item.getReferenceCount(),
				Timestamps.format(item.getCreatedAt()));
	}

}
