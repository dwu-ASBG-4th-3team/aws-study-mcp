package com.asbg.awsstudymcp.search;

import java.time.Clock;
import java.time.Instant;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.asbg.awsstudymcp.common.Timestamps;

import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.SendMessageRequest;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** 인덱싱 이벤트를 SQS 표준 큐에 보낸다. 실패는 경고 로그만 남기고 던지지 않는다. */
class SqsIndexingPublisher implements IndexingPublisher, AutoCloseable {

	private static final Logger log = LoggerFactory.getLogger(SqsIndexingPublisher.class);

	private final SqsClient client;
	private final String queueUrl;
	private final JsonMapper mapper;
	private final Clock clock;

	SqsIndexingPublisher(SqsClient client, String queueUrl, JsonMapper mapper, Clock clock) {
		this.client = client;
		this.queueUrl = queueUrl;
		this.mapper = mapper;
		this.clock = clock;
	}

	@Override
	public void upsert(String userId, String qaId) {
		publish(IndexingEvent.Op.UPSERT, userId, qaId);
	}

	@Override
	public void updateMeta(String userId, String qaId) {
		publish(IndexingEvent.Op.UPDATE_META, userId, qaId);
	}

	@Override
	public void delete(String userId, String qaId) {
		publish(IndexingEvent.Op.DELETE, userId, qaId);
	}

	@Override
	public void close() {
		client.close();
	}

	private void publish(IndexingEvent.Op op, String userId, String qaId) {
		String eventId = null;
		try {
			IndexingEvent event = IndexingEvent.of(op, userId, qaId, Instant.now(clock));
			eventId = event.eventId();
			SendMessageRequest request = SendMessageRequest.builder()
				.queueUrl(queueUrl)
				.messageBody(toJson(event))
				.build();
			client.sendMessage(request);
		}
		catch (RuntimeException e) {
			log.atWarn()
				.addKeyValue("op", op)
				.addKeyValue("qaId", qaId)
				.addKeyValue("eventId", eventId)
				.setCause(e)
				.log("인덱싱 이벤트 발행 실패");
		}
	}

	// Instant 기본 직렬화는 밀리초 자릿수가 일정하지 않아 requestedAt만 3자리로 고정한다.
	private String toJson(IndexingEvent event) {
		ObjectNode json = mapper.valueToTree(event);
		json.put("requestedAt", Timestamps.format(event.requestedAt()));
		return mapper.writeValueAsString(json);
	}

}
