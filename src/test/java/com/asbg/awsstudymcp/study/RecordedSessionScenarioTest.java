package com.asbg.awsstudymcp.study;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

import com.asbg.awsstudymcp.common.ApiException;
import com.asbg.awsstudymcp.common.Keys;
import com.asbg.awsstudymcp.common.Ulid;
import com.asbg.awsstudymcp.message.DynamoDbMessageRepository;
import com.asbg.awsstudymcp.message.MessageItem;
import com.asbg.awsstudymcp.message.MessageService;
import com.asbg.awsstudymcp.qa.DynamoDbQaRepository;
import com.asbg.awsstudymcp.qa.DynamoDbRecordedStudyPersistence;
import com.asbg.awsstudymcp.qa.QaItem;
import com.asbg.awsstudymcp.qa.QaService;
import com.asbg.awsstudymcp.qa.dto.res.QaSummary;
import com.asbg.awsstudymcp.qa.enums.Domain;
import com.asbg.awsstudymcp.qa.enums.Rating;
import com.asbg.awsstudymcp.search.IndexingPublisher;
import com.asbg.awsstudymcp.session.DynamoDbSessionRepository;
import com.asbg.awsstudymcp.session.SessionItem;
import com.asbg.awsstudymcp.session.SessionService;
import com.asbg.awsstudymcp.session.exception.SessionErrorCode;
import com.asbg.awsstudymcp.support.LocalDynamoDb;

import software.amazon.awssdk.enhanced.dynamodb.DynamoDbEnhancedClient;
import software.amazon.awssdk.enhanced.dynamodb.DynamoDbTable;
import software.amazon.awssdk.enhanced.dynamodb.TableSchema;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;

// 세션 → 대화 → 기록 저장 → 세션 삭제까지 실제 서비스와 DynamoDB Local을 이어서 확인하는 시나리오 테스트.
// 요약(AI)만 가짜로 두고 저장·체크포인트·삭제는 모두 실제 구현을 쓴다.
class RecordedSessionScenarioTest {

	private static final String TABLE = "record-scenario-test";

	private static DynamoDbClient dynamoDb;
	private static DynamoDbTable<QaItem> qaTable;
	private static DynamoDbSessionRepository sessionRepository;
	private static DynamoDbMessageRepository messageRepository;
	private static DynamoDbQaRepository qaRepository;

	private final String user = Ulid.next();
	private final GenerationProvider generation = mock(GenerationProvider.class);
	private final IndexingPublisher publisher = mock(IndexingPublisher.class);

	private final SessionService sessions = new SessionService(sessionRepository, messageRepository);
	private final MessageService messages = new MessageService(sessionRepository, messageRepository);
	private final QaService qaService = new QaService(qaRepository, publisher);
	private final RecordStudyService records = recordStudyService();

	@BeforeAll
	static void startDynamoDb() {
		dynamoDb = LocalDynamoDb.client();
		var enhanced = DynamoDbEnhancedClient.builder().dynamoDbClient(dynamoDb).build();
		qaTable = enhanced.table(TABLE, TableSchema.fromBean(QaItem.class));
		LocalDynamoDb.createTable(qaTable);
		sessionRepository = new DynamoDbSessionRepository(dynamoDb,
				enhanced.table(TABLE, TableSchema.fromBean(SessionItem.class)));
		messageRepository = new DynamoDbMessageRepository(dynamoDb,
				enhanced.table(TABLE, TableSchema.fromBean(MessageItem.class)));
		qaRepository = new DynamoDbQaRepository(enhanced, dynamoDb, qaTable);
	}

	// ===== 추가 대화 이후 기록 저장 시 신규 MESSAGE만 처리되는지 =====

	@Test
	void secondRecordSummarizesOnlyMessagesAddedAfterTheFirst() {
		String sessionId = sessions.create(user).sessionId();
		summaryReturns(1);
		var first = List.of(message(sessionId, "질문1"), message(sessionId, "질문2"));

		List<String> firstIds = records.save(user, sessionId, "scenario-key-1");

		assertThat(firstIds).hasSize(1);
		assertThat(messages.findUnrecorded(user, sessionId).lastRecordedMessageId())
			.isEqualTo(first.getLast().getMessageId());
		assertThat(messages.findUnrecorded(user, sessionId).messages()).isEmpty();

		var second = List.of(message(sessionId, "질문3"), message(sessionId, "질문4"));
		assertThat(messages.findUnrecorded(user, sessionId).messages()).extracting(MessageItem::getMessageId)
			.containsExactlyElementsOf(second.stream().map(MessageItem::getMessageId).toList());

		List<String> secondIds = records.save(user, sessionId, "scenario-key-2");

		assertThat(secondIds).hasSize(1).doesNotContainAnyElementsOf(firstIds);
		List<String> prompts = prompts(2);
		assertThat(prompts.get(0)).contains("질문1", "질문2").doesNotContain("질문3", "질문4");
		assertThat(prompts.get(1)).contains("질문3", "질문4").doesNotContain("질문1", "질문2");
		assertThat(messages.findUnrecorded(user, sessionId).lastRecordedMessageId())
			.isEqualTo(second.getLast().getMessageId());
		assertThat(qaRepository.findPage(user, null, null, 10).items()).hasSize(2);
	}

	@Test
	void savingAgainWithoutNewMessagesIsRejectedBeforeSummarizing() {
		String sessionId = sessions.create(user).sessionId();
		summaryReturns(1);
		message(sessionId, "질문1");
		records.save(user, sessionId, "scenario-key-1");

		assertThatThrownBy(() -> records.save(user, sessionId, "scenario-key-2"))
			.isInstanceOfSatisfying(ApiException.class,
					e -> assertThat(e.code().code()).isEqualTo("NO_NEW_MESSAGES"));

		verify(generation, times(1)).generate(anyString(), anyString());
		assertThat(qaRepository.findPage(user, null, null, 10).items()).hasSize(1);
	}

	@Test
	void retryWithSameKeyReturnsFirstResultAndLeavesNewMessagesForNextRecord() {
		String sessionId = sessions.create(user).sessionId();
		summaryReturns(1);
		var recorded = message(sessionId, "질문1");
		List<String> firstIds = records.save(user, sessionId, "scenario-key-1");
		var added = message(sessionId, "질문2");

		List<String> retryIds = records.save(user, sessionId, "scenario-key-1");

		assertThat(retryIds).isEqualTo(firstIds);
		verify(generation, times(1)).generate(anyString(), anyString());
		var unrecorded = messages.findUnrecorded(user, sessionId);
		assertThat(unrecorded.lastRecordedMessageId()).isEqualTo(recorded.getMessageId());
		assertThat(unrecorded.messages()).extracting(MessageItem::getMessageId).containsExactly(added.getMessageId());

		assertThat(records.save(user, sessionId, "scenario-key-2")).hasSize(1);
		assertThat(prompts(2).get(1)).contains("질문2").doesNotContain("질문1");
	}

	// ===== 세션 삭제 이후 기존 QA 조회·검색·분석 유지 =====

	@Test
	void sessionDeletionKeepsQaReadableSearchableAndRatable() {
		String sessionId = sessions.create(user).sessionId();
		summaryReturns(2);
		message(sessionId, "질문1");
		message(sessionId, "질문2");
		List<String> qaIds = records.save(user, sessionId, "scenario-key-1");
		assertThat(qaIds).hasSize(2);

		sessions.delete(user, sessionId);

		// 세션과 대화는 사라진다.
		assertSessionNotFound(() -> sessions.get(user, sessionId, null, null));
		assertSessionNotFound(() -> messages.findUnrecorded(user, sessionId));
		assertThat(items("MSG#" + sessionId + "#")).isEmpty();

		// 기록은 그대로이고 출처 sessionId 값도 남는다.
		for (String qaId : qaIds) {
			assertThat(qaRepository.find(user, qaId)).hasValueSatisfying(qa -> assertThat(qa.getSessionId())
				.isEqualTo(sessionId));
			assertThat(qaService.get(user, qaId).qaId()).isEqualTo(qaId);
		}
		// 목록 조회, 도메인별 조회
		assertThat(qaService.list(user, null, 10, null).items()).extracting(QaSummary::qaId)
			.containsExactlyInAnyOrderElementsOf(qaIds);
		assertThat(qaService.list(user, Domain.TECH, 10, null).items()).hasSize(1);
		assertThat(qaService.list(user, Domain.SECURITY, 10, null).items()).hasSize(1);
		// 검색 결과 원문 재조회 경로
		assertThat(qaRepository.findAll(user, qaIds)).extracting(QaItem::getQaId)
			.containsExactlyInAnyOrderElementsOf(qaIds);
		// 평가도 계속 된다.
		assertThat(qaService.rate(user, qaIds.getFirst(), Rating.UNDERSTOOD).latestFeedback())
			.isEqualTo(Rating.UNDERSTOOD);
	}

	@Test
	void sameKeyAfterSessionDeletionReturnsStoredQaWithoutSummarizing() {
		String sessionId = sessions.create(user).sessionId();
		summaryReturns(1);
		message(sessionId, "질문1");
		List<String> qaIds = records.save(user, sessionId, "scenario-key-1");
		sessions.delete(user, sessionId);

		List<String> retryIds = records.save(user, sessionId, "scenario-key-1");

		assertThat(retryIds).isEqualTo(qaIds);
		verify(generation, times(1)).generate(anyString(), anyString());
		assertThat(qaRepository.findPage(user, null, null, 10).items()).hasSize(1);
	}

	@Test
	void deletingOneSessionDoesNotAffectAnotherSessionsMessagesOrQa() {
		String deleted = sessions.create(user).sessionId();
		String kept = sessions.create(user).sessionId();
		summaryReturns(1);
		message(deleted, "삭제될 질문");
		message(kept, "남을 질문");
		List<String> keptQa = records.save(user, kept, "scenario-key-kept");
		records.save(user, deleted, "scenario-key-deleted");

		sessions.delete(user, deleted);

		assertThat(messages.findUnrecorded(user, kept).messages()).isEmpty();
		assertThat(messages.findRecent(user, kept)).extracting(MessageItem::getQuestion).containsExactly("남을 질문");
		assertThat(qaRepository.find(user, keptQa.getFirst())).isPresent();
		assertThat(qaRepository.findPage(user, null, null, 10).items()).hasSize(2);
	}

	// ===== 도우미 =====

	private MessageItem message(String sessionId, String question) {
		return messages.save(user, sessionId, question, question + "의 답변", List.of());
	}

	// 요약 결과로 서로 다른 도메인의 기록 count개(최대 2개)를 돌려준다.
	private void summaryReturns(int count) {
		String first = """
			{"question":"S3란?","answer":"객체 스토리지","domain":"TECH","tags":["s3"],"primaryTag":"s3"}""";
		String second = """
			{"question":"IAM이란?","answer":"권한 관리","domain":"SECURITY","tags":["iam"],"primaryTag":"iam"}""";
		String body = count == 1 ? first : first + "," + second;
		when(generation.generate(anyString(), anyString())).thenReturn("{\"records\":[" + body + "]}");
	}

	private List<String> prompts(int expectedCalls) {
		var captor = ArgumentCaptor.forClass(String.class);
		verify(generation, times(expectedCalls)).generate(anyString(), captor.capture());
		return captor.getAllValues();
	}

	private RecordStudyService recordStudyService() {
		var persistence = new DynamoDbRecordedStudyPersistence(dynamoDb, qaTable, qaRepository, sessionRepository,
				new StaticListableBeanFactory().getBeanProvider(IndexingPublisher.class));
		var beans = new StaticListableBeanFactory(Map.of("persistence", persistence));
		ObjectProvider<RecordedStudyPersistence> provider = beans.getBeanProvider(RecordedStudyPersistence.class);
		return new RecordStudyService(messages, generation, provider);
	}

	private List<Map<String, AttributeValue>> items(String skPrefix) {
		return dynamoDb.query(r -> r.tableName(TABLE)
			.keyConditionExpression("PK = :pk AND begins_with(SK, :sk)")
			.expressionAttributeValues(Map.of(":pk", AttributeValue.fromS(Keys.userPk(user)), ":sk",
					AttributeValue.fromS(skPrefix)))
			.consistentRead(true))
			.items();
	}

	private static void assertSessionNotFound(org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
		assertThatThrownBy(call).isInstanceOfSatisfying(ApiException.class,
				e -> assertThat(e.code()).isEqualTo(SessionErrorCode.SESSION_NOT_FOUND));
	}

}
