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
	void consolidatesS3VersioningFollowUpAndKeepsIamSeparate() {
		var benefits = message("first", List.of("s3-ref"));
		benefits.setQuestion("S3 버전 관리의 장점은?");
		benefits.setAnswer("이전 객체 버전을 보관합니다.");
		var recovery = message("second", List.of("s3-ref"));
		recovery.setQuestion("그럼 파일을 덮어썼다면 어떻게 되돌리나요?");
		recovery.setAnswer("S3 버전 관리를 켜면 이전 객체 버전을 복원할 수 있습니다.");
		var credentials = message("third", List.of("iam-ref"));
		credentials.setQuestion("IAM 역할은 어떤 자격 증명을 받나요?");
		credentials.setAnswer("임시 자격 증명을 받습니다.");
		when(messages.findUnrecorded("user", "session")).thenReturn(
				new MessageService.Unrecorded(null, List.of(benefits, recovery, credentials)));
		when(generation.generate(contains("학습 목표당 하나"), anyString())).thenReturn("""
			{"records":[
			  {"question":"S3 버전 관리의 장점은?","answer":"이전 객체 버전을 보관합니다.",
			   "domain":"CONCEPTS","tags":["s3","버전관리"],"primaryTag":"s3"},
			  {"question":"그럼 파일을 덮어썼다면 어떻게 되돌리나요?",
			   "answer":"S3 버전 관리를 켜면 이전 객체 버전을 복원할 수 있습니다.",
			   "domain":"CONCEPTS","tags":["s3","복구"],"primaryTag":"복구"},
			  {"question":"IAM 역할은 어떤 자격 증명을 받나요?","answer":"임시 자격 증명을 받습니다.",
			   "domain":"SECURITY","tags":["iam","자격증명"],"primaryTag":"iam"}
			]}
			""");
		var study = service((user, session, key, prepare) -> {
			var batch = prepare.get();
			assertEquals("third", batch.lastMessageId());
			assertEquals(2, batch.records().size());
			var s3 = batch.records().getFirst();
			assertTrue(s3.question().contains("S3 버전 관리"));
			assertTrue(s3.answer().contains(benefits.getAnswer()));
			assertTrue(s3.answer().contains(recovery.getAnswer()));
			assertEquals(Domain.TECH, s3.classification().domain());
			assertEquals(List.of("s3", "버전관리", "복구"), s3.classification().tags());
			assertEquals("버전관리", s3.classification().primaryTag());
			assertEquals(2, s3.referenceCount());
			var iam = batch.records().getLast();
			assertEquals(Domain.SECURITY, iam.classification().domain());
			assertEquals("iam", iam.classification().primaryTag());
			return List.of("saved-s3", "saved-iam");
		});

		assertEquals(List.of("saved-s3", "saved-iam"), study.save("user", "session", "key"));
	}

	@org.junit.jupiter.params.ParameterizedTest
	@org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
	void preservesSeparateRecoveryAndOverlongVersioningAnswers(boolean overlong) {
		when(messages.findUnrecorded("user", "session")).thenReturn(
				new MessageService.Unrecorded(null, List.of(message("first", List.of()))));
		String question = overlong ? "S3 버전 관리로 어떻게 복구하나요?" : "EBS 스냅샷에서 어떻게 복구하나요?";
		String answer = overlong ? "가".repeat(20_000) : "EBS 스냅샷에서 새 볼륨을 만듭니다. S3 버전 관리와는 다릅니다.";
		when(generation.generate(anyString(), anyString())).thenReturn("""
			{"records":[
			  {"question":"S3 버전 관리의 장점은?","answer":"이전 객체 버전 보존",
			   "domain":"CONCEPTS","tags":["s3"],"primaryTag":"s3"},
			  {"question":"%s","answer":"%s","domain":"TECH","tags":["storage"],"primaryTag":"storage"}
			]}
			""".formatted(question, answer));
		var study = service((user, session, key, prepare) -> {
			var records = prepare.get().records();
			assertEquals(2, records.size());
			assertEquals(Domain.TECH, records.getFirst().classification().domain());
			assertEquals(question, records.getLast().question());
			assertEquals(answer, records.getLast().answer());
			return List.of("first", "second");
		});

		assertEquals(List.of("first", "second"), study.save("user", "session", "key"));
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
	void leavesMessagesBeyondTheLimitForTheNextSave() {
		int limit = RecordStudyService.DEFAULT_MAX_INPUT_LENGTH;
		when(messages.findUnrecorded("user", "session")).thenReturn(summaryInput(limit + 1));
		when(generation.generate(anyString(), anyString())).thenReturn("""
			{"records":[{"question":"질문","answer":"답변"}]}
			""");
		var study = service((user, session, key, prepare) -> {
			var batch = prepare.get();
			assertEquals("previous", batch.previousMessageId());
			assertEquals("first", batch.lastMessageId());
			return List.of("saved");
		});

		assertEquals(List.of("saved"), study.save("user", "session", "key"));
	}

	@Test
	void processesAnOversizedFirstMessageByItself() {
		int limit = RecordStudyService.DEFAULT_MAX_INPUT_LENGTH;
		var first = message("first", List.of("first-ref"));
		first.setAnswer("가".repeat(limit + 1));
		var last = message("last", List.of("last-ref"));
		when(messages.findUnrecorded("user", "session"))
			.thenReturn(new MessageService.Unrecorded("previous", List.of(first, last)));
		when(generation.generate(anyString(), anyString())).thenAnswer(call -> {
			String prompt = call.getArgument(1);
			var turns = tools.jackson.databind.json.JsonMapper.builder().build().readTree(prompt).path("messages");
			assertEquals(1, turns.size());
			var turn = turns.get(0);
			assertEquals(first.getQuestion(), turn.path("question").asText());
			assertEquals(limit - first.getQuestion().length(), turn.path("answer").asText().length());
			return """
				{"records":[{"question":"질문","answer":"답변"}]}
				""";
		});
		var study = service((user, session, key, prepare) -> {
			var batch = prepare.get();
			assertEquals("first", batch.lastMessageId());
			assertEquals(1, batch.records().getFirst().referenceCount());
			return List.of("saved");
		});

		assertEquals(List.of("saved"), study.save("user", "session", "key"));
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

	@org.junit.jupiter.params.ParameterizedTest
	@org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
	void retriesTokenOverflowWithOnlyTheOldestMessage(boolean exceedsRetryLimit) {
		var first = message("first", List.of("first-ref"));
		if (exceedsRetryLimit) {
			first.setAnswer("가".repeat(3_000));
		} else {
			first.setQuestion("가".repeat(1_500));
		}
		var second = message("second", List.of("second-ref"));
		when(messages.findUnrecorded("user", "session"))
			.thenReturn(new MessageService.Unrecorded("previous", List.of(first, second)));
		when(generation.generate(anyString(), anyString()))
			.thenThrow(new GenerationException(GenerationException.Code.AI_INPUT_TOO_LARGE, "test"))
			.thenAnswer(call -> {
				String prompt = call.getArgument(1);
				var turns = tools.jackson.databind.json.JsonMapper.builder().build().readTree(prompt).path("messages");
				assertEquals(1, turns.size());
				assertEquals(first.getQuestion(), turns.get(0).path("question").asText());
				int expectedAnswerLength = exceedsRetryLimit
						? 2_000 - first.getQuestion().length() : first.getAnswer().length();
				assertEquals(first.getAnswer().substring(0, expectedAnswerLength), turns.get(0).path("answer").asText());
				return """
					{"records":[{"question":"질문","answer":"답변"}]}
					""";
			});
		var study = service((user, session, key, prepare) -> {
			var batch = prepare.get();
			assertEquals("previous", batch.previousMessageId());
			assertEquals("first", batch.lastMessageId());
			assertEquals(1, batch.records().getFirst().referenceCount());
			return List.of("saved");
		});

		assertEquals(List.of("saved"), study.save("user", "session", "key"));
		verify(generation, times(2)).generate(anyString(), anyString());
	}

	@Test
	void doesNotPrepareBatchWhenReducedSummaryStillExceedsTokenLimit() {
		var first = message("first", List.of());
		first.setAnswer("가".repeat(3_000));
		when(messages.findUnrecorded("user", "session"))
			.thenReturn(new MessageService.Unrecorded("previous", List.of(first)));
		when(generation.generate(anyString(), anyString()))
			.thenThrow(new GenerationException(GenerationException.Code.AI_INPUT_TOO_LARGE, "test"));
		var study = service((user, session, key, prepare) -> {
			prepare.get();
			throw new AssertionError("토큰 한도를 넘으면 저장용 QA 묶음을 반환하면 안 됩니다.");
		});

		var error = assertThrows(ApiException.class, () -> study.save("user", "session", "key"));

		assertEquals("COMMON_500", error.code().code());
		verify(generation, times(2)).generate(anyString(), anyString());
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
