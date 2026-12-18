package com.asbg.awsstudymcp.study;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

import com.asbg.awsstudymcp.common.ApiException;
import com.asbg.awsstudymcp.message.MessageItem;
import com.asbg.awsstudymcp.message.MessageService;
import com.asbg.awsstudymcp.qa.enums.Domain;
import com.asbg.awsstudymcp.qa.enums.EmbeddingStatus;
import com.asbg.awsstudymcp.qa.enums.Source;
import com.asbg.awsstudymcp.qa.enums.Verification;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RecordStudyServiceTest {

	private final MessageService messages = mock(MessageService.class);
	private final GenerationProvider generation = mock(GenerationProvider.class);

	@Test
	void preparesBatchWithSnapshotBoundaryAndDistinctReferenceCount() {
		when(messages.findUnrecorded("user", "session")).thenReturn(new MessageService.Unrecorded("previous",
				List.of(message("first", List.of("qa1")), message("last", List.of("qa1", "qa2")))));
		when(generation.generate(anyString(), contains("messages"))).thenReturn("""
			{"records":[
			  {"question":"S3란?","answer":"객체 스토리지","domain":"TECH","tags":[" S3 "],"primaryTag":"S3"},
			  {"question":"역할이란?","answer":"임시 자격 증명","domain":"INVALID","tags":[]}
			]}
			""");
		var study = service((user, session, key, prepare) -> {
			assertEquals("user", user);
			assertEquals("session", session);
			assertEquals("retry-key", key);
			var batch = prepare.get();
			assertEquals("previous", batch.previousMessageId());
			assertEquals("last", batch.lastMessageId());
			assertEquals(2, batch.records().size());
			assertEquals(List.of(2, 2), batch.records().stream().map(RecordedStudyPersistence.GeneratedQa::referenceCount).toList());
			var first = batch.records().getFirst();
			assertEquals(Source.INTERNAL_AI, first.source());
			assertEquals(Verification.UNVERIFIED, first.verification());
			assertEquals(EmbeddingStatus.PENDING, first.embeddingStatus());
			assertEquals("s3", first.classification().primaryTag());
			assertEquals(Domain.UNCLASSIFIED, batch.records().getLast().classification().domain());
			return List.of("saved1", "saved2");
		});

		assertEquals(List.of("saved1", "saved2"), study.save("user", "session", "retry-key"));
	}

	@Test
	void skipsGenerationWhenNoMessagesAreAvailable() {
		when(messages.findUnrecorded("user", "session"))
				.thenReturn(new MessageService.Unrecorded("previous", List.of()));
		var study = service((user, session, key, prepare) -> {
			prepare.get();
			throw new AssertionError("Batch must not be created.");
		});

		var error = assertThrows(ApiException.class, () -> study.save("user", "session", "key"));
		assertEquals("NO_NEW_MESSAGES", error.code().code());
		verifyNoInteractions(generation);
	}

	@Test
	void replaysExistingResultWithoutReadingMessagesOrCallingGemini() {
		var study = service((user, session, key, prepare) -> List.of("existing"));

		assertEquals(List.of("existing"), study.save("user", "session", "key"));
		verifyNoInteractions(messages, generation);
	}

	@Test
	void acceptsSummaryInputAtTheLimitAcrossMessages() {
		int limit = RecordStudyService.DEFAULT_MAX_INPUT_LENGTH;
		when(messages.findUnrecorded("user", "session")).thenReturn(summaryInput(limit));
		when(generation.generate(anyString(), anyString())).thenReturn("""
			{"records":[{"question":"S3란?","answer":"객체 스토리지"}]}
			""");
		var study = service((user, session, key, prepare) -> {
			assertEquals("last", prepare.get().lastMessageId());
			return List.of("saved");
		});

		assertEquals(List.of("saved"), study.save("user", "session", "key"));
		verify(generation).generate(anyString(), anyString());
	}

	@Test
	void rejectsOverlongSummaryInputBeforeCallingGemini() {
		int limit = RecordStudyService.DEFAULT_MAX_INPUT_LENGTH;
		when(messages.findUnrecorded("user", "session")).thenReturn(summaryInput(limit + 1));
		var study = service((user, session, key, prepare) -> {
			prepare.get();
			throw new AssertionError("Batch must not be created.");
		});

		var error = assertThrows(ApiException.class, () -> study.save("user", "session", "key"));
		assertEquals("COMMON_400", error.code().code());
		verifyNoInteractions(generation);
	}

	@org.junit.jupiter.params.ParameterizedTest
	@org.junit.jupiter.params.provider.ValueSource(strings = {
		"not json",
		"{\"records\":[]}",
		"{\"records\":[{},{},{},{},{},{}]}",
		"{\"records\":[{\"question\":\"질문\",\"answer\":\" \"}]}"
	})
	void rejectsInvalidModelOutputBeforePassingBatchToStorage(String modelResponse) {
		when(messages.findUnrecorded("user", "session"))
			.thenReturn(new MessageService.Unrecorded("previous", List.of(message("last", List.of()))));
		when(generation.generate(anyString(), anyString())).thenReturn(modelResponse);
		var study = service((user, session, key, prepare) -> {
			prepare.get();
			throw new AssertionError("Invalid batch must not reach storage.");
		});

		var error = assertThrows(ApiException.class, () -> study.save("user", "session", "key"));
		assertEquals("COMMON_500", error.code().code());
	}

	@Test
	void rejectsEntireSummaryWhenOneAnswerExceedsTheLengthLimit() {
		when(messages.findUnrecorded("user", "session"))
			.thenReturn(new MessageService.Unrecorded("previous", List.of(message("last", List.of()))));
		when(generation.generate(anyString(), anyString())).thenReturn("""
			{"records":[
			  {"question":"유효한 질문","answer":"유효한 답변"},
			  {"question":"길이 제한 확인","answer":"%s"}
			]}
			""".formatted("가".repeat(20_001)));
		var study = service((user, session, key, prepare) -> {
			prepare.get();
			throw new AssertionError("하나라도 길이 제한을 초과하면 QA 묶음을 저장하면 안 됩니다.");
		});

		var error = assertThrows(ApiException.class, () -> study.save("user", "session", "key"));
		assertEquals("COMMON_500", error.code().code());
	}

	@Test
	void usesConfiguredRecordLimitForPromptAndValidation() {
		when(messages.findUnrecorded("user", "session"))
			.thenReturn(new MessageService.Unrecorded(null, List.of(message("last", List.of()))));
		when(generation.generate(contains("최대 1개"), anyString())).thenReturn("""
			{"records":[{"question":"질문 1","answer":"답변 1"},{"question":"질문 2","answer":"답변 2"}]}
			""");
		RecordedStudyPersistence persistence = (user, session, key, prepare) -> {
			prepare.get();
			throw new AssertionError("설정 한도를 초과하면 저장을 진행하지 않아야 합니다.");
		};
		var beans = new StaticListableBeanFactory(Map.of("persistence", persistence));
		var study = new RecordStudyService(messages, generation,
				beans.getBeanProvider(RecordedStudyPersistence.class), 100, 1);

		var error = assertThrows(ApiException.class, () -> study.save("user", "session", "key"));
		assertEquals("COMMON_500", error.code().code());
		verify(generation).generate(contains("최대 1개"), anyString());
	}

	// 98개를 넘으면 세션 갱신과 멱등성 저장을 더해 트랜잭션 한도(100개)를 넘는다.
	@Test
	void rejectsMaxRecordsAboveTransactionLimit() {
		assertDoesNotThrow(() -> new RecordStudyService(messages, generation, null, 100, 98));
		assertThrows(IllegalArgumentException.class, () -> new RecordStudyService(messages, generation, null, 100, 99));
	}

	private RecordStudyService service(RecordedStudyPersistence persistence) {
		var beans = new StaticListableBeanFactory(Map.of("persistence", persistence));
		return new RecordStudyService(messages, generation, beans.getBeanProvider(RecordedStudyPersistence.class));
	}

	private static MessageService.Unrecorded summaryInput(int totalLength) {
		var first = message("first", List.of());
		var last = message("last", List.of());
		int remaining = totalLength - first.getQuestion().length() - first.getAnswer().length()
				- last.getQuestion().length();
		last.setAnswer("가".repeat(remaining));
		return new MessageService.Unrecorded("previous", List.of(first, last));
	}

	private static MessageItem message(String id, List<String> referenceIds) {
		var message = MessageItem.create("user", "session", id, Instant.EPOCH);
		message.setQuestion("질문");
		message.setAnswer("답변");
		message.setReferenceQaIds(referenceIds);
		return message;
	}
}
