package com.asbg.awsstudymcp.indexing;

import com.asbg.awsstudymcp.search.IndexingEvent;

/** 재처리 Lambda가 인덱싱 이벤트를 다시 발행하는 큐. 형식은 서버의 SqsIndexingPublisher와 같다. */
interface IndexingQueue {

	/** 실패하면 예외를 던진다. */
	void send(IndexingEvent event);

}
