package com.asbg.awsstudymcp.search;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** 큐 URL이 없을 때 쓴다. 아무것도 보내지 않고 로그만 남긴다. */
class LoggingIndexingPublisher implements IndexingPublisher {

	private static final Logger log = LoggerFactory.getLogger(LoggingIndexingPublisher.class);

	@Override
	public void upsert(String userId, String qaId) {
		skip(IndexingEvent.Op.UPSERT, qaId);
	}

	@Override
	public void updateMeta(String userId, String qaId) {
		skip(IndexingEvent.Op.UPDATE_META, qaId);
	}

	@Override
	public void delete(String userId, String qaId) {
		skip(IndexingEvent.Op.DELETE, qaId);
	}

	private void skip(IndexingEvent.Op op, String qaId) {
		log.atInfo().addKeyValue("op", op).addKeyValue("qaId", qaId).log("인덱싱 이벤트 발행 생략");
	}

}
