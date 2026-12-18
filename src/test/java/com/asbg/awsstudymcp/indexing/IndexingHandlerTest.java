package com.asbg.awsstudymcp.indexing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import com.amazonaws.services.lambda.runtime.events.SQSBatchResponse;
import com.amazonaws.services.lambda.runtime.events.SQSEvent;
import com.asbg.awsstudymcp.search.IndexingEvent;

import tools.jackson.databind.json.JsonMapper;

class IndexingHandlerTest {

	private final IndexingProcessor processor = mock(IndexingProcessor.class);
	private final IndexingHandler handler = new IndexingHandler(processor, JsonMapper.builder().build());

	@Test
	void 발행_형식을_읽고_실패한_메시지만_돌려준다() {
		doThrow(new IndexingException("retry")).when(processor).process(argThat(e -> e.qaId().equals("bad")), anyInt());

		SQSBatchResponse response = handler.handleRequest(event(
				message("1", body("UPSERT", "qa1", 1), "2"),
				message("2", body("DELETE", "bad", 1), null),
				message("3", body("UNKNOWN", "qa3", 1), null),
				message("4", body("UPSERT", "qa4", 2), null),
				message("5", "not json", null)), null);

		assertThat(response.getBatchItemFailures()).extracting(SQSBatchResponse.BatchItemFailure::getItemIdentifier)
			.containsExactly("2", "3", "4", "5");
		ArgumentCaptor<IndexingEvent> captor = ArgumentCaptor.forClass(IndexingEvent.class);
		verify(processor).process(captor.capture(), eq(2));
		IndexingEvent parsed = captor.getValue();
		assertThat(parsed.op()).isEqualTo(IndexingEvent.Op.UPSERT);
		assertThat(parsed.userId()).isEqualTo("user1");
		assertThat(parsed.requestedAt()).isEqualTo(Instant.parse("2026-12-18T03:00:00.123Z"));
		verify(processor, times(2)).process(any(), anyInt());
	}

	@Test
	void 빈_이벤트는_실패_없음() {
		assertThat(handler.handleRequest(new SQSEvent(), null).getBatchItemFailures()).isEmpty();
	}

	private static String body(String op, String qaId, int schemaVersion) {
		return """
				{"schemaVersion":%d,"eventId":"e","op":"%s","userId":"user1","qaId":"%s",
				"requestedAt":"2026-12-18T03:00:00.123Z"}
				""".formatted(schemaVersion, op, qaId);
	}

	private static SQSEvent.SQSMessage message(String id, String body, String receiveCount) {
		SQSEvent.SQSMessage message = new SQSEvent.SQSMessage();
		message.setMessageId(id);
		message.setBody(body);
		if (receiveCount != null) {
			message.setAttributes(Map.of("ApproximateReceiveCount", receiveCount));
		}
		return message;
	}

	private static SQSEvent event(SQSEvent.SQSMessage... messages) {
		SQSEvent event = new SQSEvent();
		event.setRecords(List.of(messages));
		return event;
	}

}
