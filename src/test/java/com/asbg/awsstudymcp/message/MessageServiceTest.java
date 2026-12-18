package com.asbg.awsstudymcp.message;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.asbg.awsstudymcp.common.ApiException;
import com.asbg.awsstudymcp.common.CommonErrorCode;
import com.asbg.awsstudymcp.common.ErrorCode;
import com.asbg.awsstudymcp.common.Ulid;
import com.asbg.awsstudymcp.qa.QaItem;
import com.asbg.awsstudymcp.session.DynamoDbSessionRepository;
import com.asbg.awsstudymcp.session.SessionItem;
import com.asbg.awsstudymcp.session.SessionRepository;
import com.asbg.awsstudymcp.session.exception.SessionErrorCode;
import com.asbg.awsstudymcp.support.LocalDynamoDb;

import software.amazon.awssdk.enhanced.dynamodb.DynamoDbEnhancedClient;
import software.amazon.awssdk.enhanced.dynamodb.DynamoDbTable;
import software.amazon.awssdk.enhanced.dynamodb.TableSchema;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.CancellationReason;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItemsRequest;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItemsResponse;
import software.amazon.awssdk.services.dynamodb.model.TransactionCanceledException;

class MessageServiceTest {

	private static final Instant NOW = Instant.parse("2026-12-01T00:00:00Z");
	private static final String TABLE = "message-service-test";

	private static DynamoDbClient dynamoDb;
	private static DynamoDbTable<SessionItem> sessionTable;
	private static DynamoDbTable<MessageItem> messageTable;
	private static SessionRepository sessions;
	private static MessageRepository messages;
	private static MessageService service;

	@BeforeAll
	static void startDynamoDb() {
		dynamoDb = LocalDynamoDb.client();
		var client = DynamoDbEnhancedClient.builder().dynamoDbClient(dynamoDb).build();
		LocalDynamoDb.createTable(client.table(TABLE, TableSchema.fromBean(QaItem.class)));
		sessionTable = client.table(TABLE, TableSchema.fromBean(SessionItem.class));
		messageTable = client.table(TABLE, TableSchema.fromBean(MessageItem.class));
		sessions = new DynamoDbSessionRepository(dynamoDb, sessionTable);
		messages = new DynamoDbMessageRepository(dynamoDb, messageTable);
		service = serviceAt(NOW, messages);
	}

	@ParameterizedTest
	@ValueSource(ints = { 0, 3, 7 })
	void findsRecentFiveOldestFirst(int count) {
		String user = Ulid.next();
		String sessionId = newSession(user);
		List<String> saved = save(user, sessionId, count);

		assertThat(service.findRecent(user, sessionId)).extracting(MessageItem::getMessageId)
			.containsExactlyElementsOf(saved.subList(Math.max(0, count - 5), count));
	}

	@Test
	void findsUnrecordedAfterLastRecordedId() {
		String user = Ulid.next();
		String sessionId = newSession(user);
		List<String> saved = save(user, sessionId, 4);
		save(user, newSession(user), 2);

		MessageService.Unrecorded all = service.findUnrecorded(user, sessionId);
		assertThat(all.lastRecordedMessageId()).isNull();
		assertThat(all.messages()).extracting(MessageItem::getMessageId).containsExactlyElementsOf(saved);

		record(user, sessionId, saved.get(1));
		MessageService.Unrecorded rest = service.findUnrecorded(user, sessionId);
		assertThat(rest.lastRecordedMessageId()).isEqualTo(saved.get(1));
		assertThat(rest.messages()).extracting(MessageItem::getMessageId)
			.containsExactlyElementsOf(saved.subList(2, 4));

		record(user, sessionId, saved.get(3));
		assertThat(service.findUnrecorded(user, sessionId).messages()).isEmpty();
	}

	// 한 번의 Query(1MB)로 다 읽지 못하는 경우
	@Test
	void findsAllUnrecordedAcrossQueryPages() {
		String user = Ulid.next();
		String sessionId = newSession(user);
		for (int i = 0; i < 20; i++) {
			service.save(user, sessionId, "q", "가".repeat(MessageService.MAX_ANSWER_LENGTH), null);
		}

		assertThat(service.findUnrecorded(user, sessionId).messages()).hasSize(20);
	}

	@Test
	void savesMessageAndTouchesSession() {
		String user = Ulid.next();
		String sessionId = newSession(user);

		MessageItem saved = serviceAt(NOW.plusSeconds(10), messages).save(user, sessionId, "  질문 ", " 답변 ",
				List.of("b", "a", "b"));

		MessageItem stored = service.findRecent(user, sessionId).getFirst();
		assertThat(stored.getMessageId()).isEqualTo(saved.getMessageId());
		assertThat(stored.getQuestion()).isEqualTo("질문");
		assertThat(stored.getAnswer()).isEqualTo("답변");
		assertThat(stored.getReferenceQaIds()).containsExactly("b", "a");
		assertThat(stored.getReferenceCount()).isEqualTo(2);
		assertThat(stored.getCreatedAt()).isEqualTo(NOW.plusSeconds(10));
		assertThat(session(user, sessionId).getUpdatedAt()).isEqualTo(NOW.plusSeconds(10));
	}

	@Test
	void savesEmptyReferences() {
		String user = Ulid.next();
		String sessionId = newSession(user);

		service.save(user, sessionId, "q", "a", null);

		MessageItem stored = service.findRecent(user, sessionId).getFirst();
		assertThat(stored.getReferenceQaIds()).isEmpty();
		assertThat(stored.getReferenceCount()).isZero();
	}

	@Test
	void validatesText() {
		String user = Ulid.next();
		String sessionId = newSession(user);

		service.save(user, sessionId, "q".repeat(2_000), "a".repeat(20_000), null);

		for (String blank : new String[] { null, "  " }) {
			assertCode(() -> service.save(user, sessionId, blank, "a", null), CommonErrorCode.VALIDATION_FAILED);
			assertCode(() -> service.save(user, sessionId, "q", blank, null), CommonErrorCode.VALIDATION_FAILED);
		}
		assertCode(() -> service.save(user, sessionId, "q".repeat(2_001), "a", null),
				CommonErrorCode.VALIDATION_FAILED);
		assertCode(() -> service.save(user, sessionId, "q", "a".repeat(20_001), null),
				CommonErrorCode.VALIDATION_FAILED);
		assertThat(service.findRecent(user, sessionId)).hasSize(1);
	}

	@Test
	void titlesSessionFromFirstQuestionOnly() {
		String user = Ulid.next();
		String sessionId = newSession(user);

		service.save(user, sessionId, "  S3란?\r\n설명해줘 ", "a", null);
		assertThat(session(user, sessionId).getTitle()).isEqualTo("S3란? 설명해줘");

		service.save(user, sessionId, "다른 질문", "a", null);
		assertThat(session(user, sessionId).getTitle()).isEqualTo("S3란? 설명해줘");
	}

	@Test
	void autoTitleCountsCodePoints() {
		String user = Ulid.next();

		assertThat(titleAfter(user, "가".repeat(30))).isEqualTo("가".repeat(30));
		assertThat(titleAfter(user, "가".repeat(31))).isEqualTo("가".repeat(30));
		assertThat(titleAfter(user, "가".repeat(29) + "😀😀")).isEqualTo("가".repeat(29) + "😀");
		assertThat(titleAfter(user, "가".repeat(29) + " 나")).isEqualTo("가".repeat(29));
	}

	@Test
	void keepsDefaultTitleWhenQuestionNormalizesToEmpty() {
		String user = Ulid.next();
		String sessionId = newSession(user);

		// U+0085는 공백이 아니라 requireText를 통과하지만 줄바꿈으로 치환되면 빈 문자열이 된다.
		MessageItem saved = service.save(user, sessionId, "\u0085", "a", null);

		assertThat(saved.getQuestion()).isEqualTo("\u0085");
		assertThat(session(user, sessionId).getTitle()).isEqualTo(SessionItem.DEFAULT_TITLE);
	}

	@Test
	void keepsManualTitle() {
		String user = Ulid.next();
		String sessionId = newSession(user);
		sessions.rename(user, sessionId, "내 제목", NOW);

		service.save(user, sessionId, "질문", "a", null);

		assertThat(session(user, sessionId).getTitle()).isEqualTo("내 제목");
	}

	@Test
	void doesNotSaveToMissingOrOtherUsersSession() {
		String owner = Ulid.next();
		String sessionId = newSession(owner);
		String stranger = Ulid.next();

		assertNotFound(() -> service.save(stranger, sessionId, "q", "a", null));
		assertNotFound(() -> service.findRecent(stranger, sessionId));
		assertNotFound(() -> service.findUnrecorded(stranger, sessionId));
		assertNotFound(() -> service.save(owner, "a#b", "q", "a", null));
		sessions.delete(owner, sessionId);
		assertNotFound(() -> service.save(owner, sessionId, "q", "a", null));
		assertThat(messages.findAllAfter(owner, sessionId, null)).isEmpty();
		assertThat(messages.findAllAfter(stranger, sessionId, null)).isEmpty();
	}

	@Test
	void savesNothingWhenSessionIsDeletedDuringSave() {
		String user = Ulid.next();
		String sessionId = newSession(user);
		MessageRepository deleting = beforeSave(() -> sessions.delete(user, sessionId));

		assertNotFound(() -> serviceAt(NOW, deleting).save(user, sessionId, "q", "a", null));

		assertThat(messages.findAllAfter(user, sessionId, null)).isEmpty();
		assertThat(sessions.find(user, sessionId)).isEmpty();
	}

	@Test
	void retriesAfterAnotherSaveSlipsIn() {
		String user = Ulid.next();
		String sessionId = newSession(user);
		// 다른 서버(시계가 앞섬)가 읽기와 쓰기 사이에 저장한다.
		MessageRepository interleaved = beforeSave(
				() -> serviceAt(NOW.plusSeconds(3600), messages).save(user, sessionId, "먼저", "a", null));

		serviceAt(NOW, interleaved).save(user, sessionId, "나중", "a", null);

		assertThat(service.findRecent(user, sessionId)).extracting(MessageItem::getQuestion)
			.containsExactly("먼저", "나중");
		assertThat(session(user, sessionId).getTitle()).isEqualTo("먼저");
	}

	@Test
	void keepsOrderWithLaggingClock() {
		String user = Ulid.next();
		String sessionId = newSession(user);
		MessageService ahead = serviceAt(NOW.plusSeconds(3600), messages);
		MessageService behind = serviceAt(NOW.minusSeconds(3600), messages);

		List<MessageItem> saved = List.of(ahead.save(user, sessionId, "1", "a", null),
				behind.save(user, sessionId, "2", "a", null), behind.save(user, sessionId, "3", "a", null));

		assertThat(service.findRecent(user, sessionId)).extracting(MessageItem::getQuestion)
			.containsExactly("1", "2", "3");
		assertThat(saved).extracting(MessageItem::getMessageId).isSorted().doesNotHaveDuplicates();
		assertThat(saved).extracting(MessageItem::getCreatedAt).isSorted().doesNotHaveDuplicates();
		assertThat(session(user, sessionId).getUpdatedAt()).isEqualTo(saved.getLast().getCreatedAt());
	}

	@Test
	void concurrentSavesAreAllStoredInCommitOrder() throws Exception {
		String user = Ulid.next();
		String sessionId = newSession(user);
		int count = 8;
		var start = new CountDownLatch(1);
		try (var executor = Executors.newFixedThreadPool(count)) {
			List<Future<MessageItem>> results = new ArrayList<>();
			for (int i = 0; i < count; i++) {
				MessageService instance = serviceAt(NOW.plusSeconds((i % 3 - 1) * 60), messages);
				String question = "q" + i;
				results.add(executor.submit(() -> {
					start.await();
					return instance.save(user, sessionId, question, "a", null);
				}));
			}
			start.countDown();
			for (Future<MessageItem> result : results) {
				result.get();
			}
		}

		List<MessageItem> stored = messages.findAllAfter(user, sessionId, null);
		assertThat(stored).hasSize(count);
		// createdAt은 커밋 순서대로 커지므로 messageId 순서와 같아야 한다.
		assertThat(stored).extracting(MessageItem::getCreatedAt).isSorted().doesNotHaveDuplicates();
		assertThat(session(user, sessionId).getUpdatedAt()).isEqualTo(stored.getLast().getCreatedAt());
		assertThat(session(user, sessionId).getTitle()).isEqualTo(stored.getFirst().getQuestion());
	}

	@ParameterizedTest
	@ValueSource(strings = { "ConditionalCheckFailed", "TransactionConflict" })
	void givesUpWithConflictAfterLimitedRetries(String reason) {
		String user = Ulid.next();
		String sessionId = newSession(user);
		int[] attempts = { 0 };
		MessageRepository failing = new DynamoDbMessageRepository(cancelling(attempts, reason), messageTable) {
			@Override
			public List<MessageItem> findNewest(String userId, String id, String before, int limit) {
				return messages.findNewest(userId, id, before, limit);
			}
		};

		assertCode(() -> serviceAt(NOW, failing).save(user, sessionId, "q", "a", null), CommonErrorCode.CONFLICT);

		assertThat(attempts[0]).isEqualTo(MessageService.MAX_SAVE_ATTEMPTS);
	}

	@Test
	void doesNotSwallowOtherTransactionErrors() {
		String user = Ulid.next();
		String sessionId = newSession(user);
		int[] attempts = { 0 };
		MessageRepository failing = new DynamoDbMessageRepository(cancelling(attempts, "ThrottlingError"),
				messageTable) {
			@Override
			public List<MessageItem> findNewest(String userId, String id, String before, int limit) {
				return messages.findNewest(userId, id, before, limit);
			}
		};

		assertThatThrownBy(() -> serviceAt(NOW, failing).save(user, sessionId, "q", "a", null))
			.isInstanceOf(TransactionCanceledException.class);

		assertThat(attempts[0]).isOne();
	}

	private static DynamoDbClient cancelling(int[] attempts, String reason) {
		return new DynamoDbClient() {

			@Override
			public TransactWriteItemsResponse transactWriteItems(TransactWriteItemsRequest request) {
				attempts[0]++;
				throw TransactionCanceledException.builder()
					.cancellationReasons(CancellationReason.builder().code(reason).build(),
							CancellationReason.builder().code("None").build())
					.build();
			}

			@Override
			public String serviceName() {
				return dynamoDb.serviceName();
			}

			@Override
			public void close() {
			}

		};
	}

	// 첫 저장 직전에 한 번 action을 실행한다.
	private static MessageRepository beforeSave(Runnable action) {
		return new DynamoDbMessageRepository(dynamoDb, messageTable) {

			private boolean done;

			@Override
			public boolean save(MessageItem message, SessionItem readSession, Instant updatedAt, String title) {
				if (!done) {
					done = true;
					action.run();
				}
				return super.save(message, readSession, updatedAt, title);
			}

		};
	}

	private static MessageService serviceAt(Instant now, MessageRepository repository) {
		return new MessageService(sessions, repository, Clock.fixed(now, ZoneOffset.UTC));
	}

	private static String newSession(String userId) {
		SessionItem item = SessionItem.create(userId, Ulid.next(), NOW);
		sessionTable.putItem(item);
		return item.getSessionId();
	}

	private static List<String> save(String userId, String sessionId, int count) {
		List<String> result = new ArrayList<>();
		for (int i = 0; i < count; i++) {
			result.add(service.save(userId, sessionId, "q" + i, "a", null).getMessageId());
		}
		return result;
	}

	private static SessionItem session(String userId, String sessionId) {
		return sessions.find(userId, sessionId).orElseThrow();
	}

	private static void record(String userId, String sessionId, String messageId) {
		SessionItem item = session(userId, sessionId);
		item.setLastRecordedMessageId(messageId);
		sessionTable.putItem(item);
	}

	private static String titleAfter(String userId, String question) {
		String sessionId = newSession(userId);
		service.save(userId, sessionId, question, "a", null);
		return session(userId, sessionId).getTitle();
	}

	private static void assertNotFound(ThrowingCallable call) {
		assertCode(call, SessionErrorCode.SESSION_NOT_FOUND);
	}

	private static void assertCode(ThrowingCallable call, ErrorCode code) {
		assertThatThrownBy(call).isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo(code));
	}

}
