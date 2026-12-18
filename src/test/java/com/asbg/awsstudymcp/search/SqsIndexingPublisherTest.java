package com.asbg.awsstudymcp.search;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;

import software.amazon.awssdk.core.exception.ApiCallTimeoutException;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.SendMessageRequest;
import software.amazon.awssdk.services.sqs.model.SqsException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class SqsIndexingPublisherTest {

	private static final String QUEUE_URL = "https://sqs.ap-northeast-2.amazonaws.com/000000000000/qa-indexing-test";

	private final SqsClient client = mock(SqsClient.class);
	private final JsonMapper mapper = JsonMapper.builder().build();

	@ParameterizedTest
	@EnumSource(IndexingEvent.Op.class)
	void sendsMessageAsSpecified(IndexingEvent.Op op) {
		publish(publisher("2026-11-27T07:12:30.123456Z"), op);

		SendMessageRequest request = sent();
		assertThat(request.queueUrl()).isEqualTo(QUEUE_URL);
		// 표준 큐
		assertThat(request.messageGroupId()).isNull();
		assertThat(request.messageDeduplicationId()).isNull();

		JsonNode json = mapper.readTree(request.messageBody());
		assertThat(json.propertyNames()).containsExactlyInAnyOrder("schemaVersion", "eventId", "op", "userId", "qaId",
				"requestedAt");
		assertThat(json.get("schemaVersion").isInt()).isTrue();
		assertThat(json.get("schemaVersion").asInt()).isEqualTo(1);
		assertThat(json.get("eventId").asString()).hasSize(26);
		assertThat(json.get("op").asString()).isEqualTo(op.name());
		assertThat(json.get("userId").asString()).isEqualTo("user-1");
		assertThat(json.get("qaId").asString()).isEqualTo("qa-1");
		assertThat(json.get("requestedAt").isString()).isTrue();
		assertThat(json.get("requestedAt").asString()).isEqualTo("2026-11-27T07:12:30.123Z");
	}

	@Test
	void keepsThreeDigitsWhenMillisAreZero() {
		publisher("2026-11-27T07:12:30Z").upsert("user-1", "qa-1");

		assertThat(mapper.readTree(sent().messageBody()).get("requestedAt").asString())
			.isEqualTo("2026-11-27T07:12:30.000Z");
	}

	@Test
	void doesNotThrowWhenSqsFails() {
		when(client.sendMessage(any(SendMessageRequest.class)))
			.thenThrow(SqsException.builder().message("denied").build())
			.thenThrow(ApiCallTimeoutException.create(2_000));
		IndexingPublisher publisher = publisher("2026-11-27T07:12:30Z");

		assertThatCode(() -> publisher.upsert("user-1", "qa-1")).doesNotThrowAnyException();
		assertThatCode(() -> publisher.delete("user-1", "qa-1")).doesNotThrowAnyException();
	}

	@Test
	void clientLimitsTotalCallTime() {
		try (SqsClient real = IndexingConfig.createClient("ap-northeast-2")) {
			assertThat(real.serviceClientConfiguration().overrideConfiguration().apiCallTimeout())
				.contains(Duration.ofSeconds(2));
		}
	}

	private IndexingPublisher publisher(String now) {
		return new SqsIndexingPublisher(client, QUEUE_URL, mapper,
				Clock.fixed(Instant.parse(now), ZoneOffset.UTC));
	}

	private static void publish(IndexingPublisher publisher, IndexingEvent.Op op) {
		switch (op) {
			case UPSERT -> publisher.upsert("user-1", "qa-1");
			case UPDATE_META -> publisher.updateMeta("user-1", "qa-1");
			case DELETE -> publisher.delete("user-1", "qa-1");
		}
	}

	private SendMessageRequest sent() {
		ArgumentCaptor<SendMessageRequest> request = ArgumentCaptor.forClass(SendMessageRequest.class);
		verify(client).sendMessage(request.capture());
		return request.getValue();
	}

}
