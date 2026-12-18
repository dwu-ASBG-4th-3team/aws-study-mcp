package com.asbg.awsstudymcp.indexing;

import com.asbg.awsstudymcp.common.Timestamps;
import com.asbg.awsstudymcp.search.IndexingEvent;

import software.amazon.awssdk.services.sqs.SqsClient;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

class SqsIndexingQueue implements IndexingQueue {

	private final SqsClient client;
	private final String queueUrl;
	private final JsonMapper mapper;

	SqsIndexingQueue(SqsClient client, String queueUrl, JsonMapper mapper) {
		this.client = client;
		this.queueUrl = queueUrl;
		this.mapper = mapper;
	}

	@Override
	public void send(IndexingEvent event) {
		client.sendMessage(r -> r.queueUrl(queueUrl).messageBody(toJson(mapper, event)));
	}

	// 서버 발행(SqsIndexingPublisher)과 같이 requestedAt만 밀리초 3자리로 고정한다.
	static String toJson(JsonMapper mapper, IndexingEvent event) {
		ObjectNode json = mapper.valueToTree(event);
		json.put("requestedAt", Timestamps.format(event.requestedAt()));
		return mapper.writeValueAsString(json);
	}

}
