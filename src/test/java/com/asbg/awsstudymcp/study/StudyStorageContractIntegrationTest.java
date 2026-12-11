package com.asbg.awsstudymcp.study;

import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.convention.TestBean;

import com.asbg.awsstudymcp.common.ApiException;
import com.asbg.awsstudymcp.common.Ulid;
import com.asbg.awsstudymcp.message.MessageService;
import com.asbg.awsstudymcp.qa.QaItem;
import com.asbg.awsstudymcp.qa.QaRepository;
import com.asbg.awsstudymcp.qa.enums.Domain;
import com.asbg.awsstudymcp.qa.enums.EmbeddingStatus;
import com.asbg.awsstudymcp.qa.enums.Source;
import com.asbg.awsstudymcp.qa.enums.Verification;
import com.asbg.awsstudymcp.session.SessionService;
import com.asbg.awsstudymcp.support.LocalDynamoDb;

import software.amazon.awssdk.enhanced.dynamodb.DynamoDbTable;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(properties = "app.dynamodb.table-name=study-storage-contract-test")
@ActiveProfiles("local")
@EnabledIfEnvironmentVariable(named = "RUN_STUDY_STORAGE_INTEGRATION", matches = "true")
class StudyStorageContractIntegrationTest {

	@TestBean DynamoDbClient dynamoDbClient;
	@Autowired DynamoDbTable<QaItem> table;
	@Autowired QaRepository qaRepository;
	@Autowired SessionService sessions;
	@Autowired MessageService messages;
	@Autowired ObjectProvider<AskStudyPersistence> askStorage;
	@Autowired ObjectProvider<RecordedStudyPersistence> recordStorage;

	private String userId;

	static DynamoDbClient dynamoDbClient() {
		return LocalDynamoDb.client();
	}

	@BeforeEach
	void setUp() {
		if (!dynamoDbClient.listTables().tableNames().contains(table.tableName())) {
			LocalDynamoDb.createTable(table);
		}
		userId = Ulid.next();
	}

	@Test
	void retriesMcpSaveWithoutCreatingAnotherQaOrRegenerating() {
		var storage = askStorage.getIfAvailable();
		assertNotNull(storage, "실제 AskStudyPersistence 구현을 등록해야 합니다.");
		var initial = storage.save(userId, "S3는 뭐야?", "ask-key", () ->
				new AskStudyPersistence.GeneratedQa("객체 스토리지예요.", Domain.TECH, List.of("s3"), "s3",
						Source.INTERNAL_AI, Verification.UNVERIFIED, List.of("reference"), 1));

		var retried = storage.save(userId, "S3는 뭐야?", "ask-key", () -> {
			throw new AssertionError("완료한 요청은 다시 생성하지 않아야 합니다.");
		});

		assertEquals(initial, retried);
		assertEquals(1, qaRepository.findPage(userId, null, null, 10).items().size());
		var saved = qaRepository.find(userId, initial.qaId()).orElseThrow();
		assertEquals(Source.INTERNAL_AI, saved.getSource());
		assertEquals(Verification.UNVERIFIED, saved.getVerification());
	}

	@Test
	void savesBatchAndAdvancesCheckpointOnlyOnce() {
		var storage = recordStorage.getIfAvailable();
		assertNotNull(storage, "실제 RecordedStudyPersistence 구현을 등록해야 합니다.");
		String sessionId = sessions.create(userId).sessionId();
		var turn = messages.save(userId, sessionId, "S3는 뭐야?", "객체 스토리지예요.", List.of());
		var initial = storage.save(userId, sessionId, "record-key", () -> new RecordedStudyPersistence.Batch(
				null, turn.getMessageId(), List.of(record("S3"), record("IAM"))));

		var retried = storage.save(userId, sessionId, "record-key", () -> {
			throw new AssertionError("완료한 요청은 다시 요약하지 않아야 합니다.");
		});

		assertEquals(initial, retried);
		assertEquals(2, initial.size());
		assertEquals(2, qaRepository.findPage(userId, null, null, 10).items().size());
		assertEquals(turn.getMessageId(), messages.findUnrecorded(userId, sessionId).lastRecordedMessageId());
		assertTrue(messages.findUnrecorded(userId, sessionId).messages().isEmpty());
	}

	@Test
	void staleCheckpointDoesNotStoreQaOrChangeSession() {
		var storage = recordStorage.getIfAvailable();
		assertNotNull(storage, "실제 RecordedStudyPersistence 구현을 등록해야 합니다.");
		String sessionId = sessions.create(userId).sessionId();
		var turn = messages.save(userId, sessionId, "S3는 뭐야?", "객체 스토리지예요.", List.of());
		var batch = new RecordedStudyPersistence.Batch(Ulid.next(), turn.getMessageId(), List.of(record("S3")));

		assertThrows(ApiException.class, () -> storage.save(userId, sessionId, "stale-key", () -> batch));

		assertTrue(qaRepository.findPage(userId, null, null, 10).items().isEmpty());
		var unrecorded = messages.findUnrecorded(userId, sessionId);
		assertNull(unrecorded.lastRecordedMessageId());
		assertEquals(1, unrecorded.messages().size());
	}

	private static RecordedStudyPersistence.GeneratedQa record(String topic) {
		return new RecordedStudyPersistence.GeneratedQa(topic + "란?", topic + " 복습 답변",
				new RagAnswerService.Classification(Domain.TECH, List.of("aws"), "aws"),
				Source.INTERNAL_AI, Verification.UNVERIFIED, EmbeddingStatus.PENDING, 0);
	}
}
