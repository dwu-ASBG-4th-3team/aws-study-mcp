package com.asbg.awsstudymcp.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.asbg.awsstudymcp.common.ApiException;
import com.asbg.awsstudymcp.common.CommonErrorCode;
import com.asbg.awsstudymcp.common.ErrorCode;
import com.asbg.awsstudymcp.common.Ulid;
import com.asbg.awsstudymcp.common.pagination.CursorPageRes;
import com.asbg.awsstudymcp.message.DynamoDbMessageRepository;
import com.asbg.awsstudymcp.message.MessageItem;
import com.asbg.awsstudymcp.message.MessageRepository;
import com.asbg.awsstudymcp.qa.QaItem;
import com.asbg.awsstudymcp.qa.enums.Domain;
import com.asbg.awsstudymcp.session.dto.res.MessageRes;
import com.asbg.awsstudymcp.session.dto.res.SessionDetailRes;
import com.asbg.awsstudymcp.session.dto.res.SessionRes;
import com.asbg.awsstudymcp.session.exception.SessionErrorCode;
import com.asbg.awsstudymcp.support.LocalDynamoDb;

import software.amazon.awssdk.enhanced.dynamodb.DynamoDbEnhancedClient;
import software.amazon.awssdk.enhanced.dynamodb.DynamoDbTable;
import software.amazon.awssdk.enhanced.dynamodb.Key;
import software.amazon.awssdk.enhanced.dynamodb.TableSchema;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.BatchWriteItemRequest;
import software.amazon.awssdk.services.dynamodb.model.BatchWriteItemResponse;
import software.amazon.awssdk.services.dynamodb.model.QueryRequest;
import software.amazon.awssdk.services.dynamodb.model.QueryResponse;
import software.amazon.awssdk.services.dynamodb.model.WriteRequest;

class SessionServiceTest {

	private static final Instant BASE = Instant.parse("2026-12-01T00:00:00Z");
	private static final String TABLE = "session-service-test";

	private static DynamoDbClient dynamoDb;
	private static DynamoDbTable<SessionItem> sessionTable;
	private static DynamoDbTable<MessageItem> messageTable;
	private static DynamoDbTable<QaItem> qaTable;
	private static SessionRepository sessions;
	private static MessageRepository messages;
	private static SessionService service;

	@BeforeAll
	static void startDynamoDb() {
		dynamoDb = LocalDynamoDb.client();
		var client = DynamoDbEnhancedClient.builder().dynamoDbClient(dynamoDb).build();
		qaTable = client.table(TABLE, TableSchema.fromBean(QaItem.class));
		LocalDynamoDb.createTable(qaTable);
		sessionTable = client.table(TABLE, TableSchema.fromBean(SessionItem.class));
		messageTable = client.table(TABLE, TableSchema.fromBean(MessageItem.class));
		sessions = new DynamoDbSessionRepository(dynamoDb, sessionTable);
		messages = new DynamoDbMessageRepository(dynamoDb, messageTable);
		service = serviceAt(BASE);
	}

	@Test
	void createsDefaultSession() {
		String user = Ulid.next();

		SessionRes created = serviceAt(BASE.plusNanos(1_234_567)).create(user);

		assertThat(created.title()).isEqualTo("새로운 대화");
		assertThat(created.createdAt()).isEqualTo("2026-12-01T00:00:00.001Z").isEqualTo(created.updatedAt());
		assertThat(sessions.find(user, created.sessionId()).orElseThrow().getLastRecordedMessageId()).isNull();
	}

	@Test
	void doesNotOverwriteExistingSession() {
		String user = Ulid.next();
		SessionItem item = putSession(user, 0);

		assertThatThrownBy(() -> sessions.create(item)).hasMessageContaining("conditional request failed");
	}

	@Test
	void listsByUpdatedAtThenSessionIdDescending() {
		String user = Ulid.next();
		String oldest = putSession(user, 0).getSessionId();
		String tieSmall = putSession(user, 5).getSessionId();
		String tieBig = putSession(user, 5).getSessionId();
		String newest = putSession(user, 9).getSessionId();
		putSession(Ulid.next(), 20);
		putMessages(user, newest, 2);

		assertThat(service.list(user, null, null).items()).extracting(SessionRes::sessionId)
			.containsExactly(newest, tieBig, tieSmall, oldest);
		for (int limit : new int[] { 1, 2, 3, 4 }) {
			assertThat(readSessions(user, limit)).containsExactly(newest, tieBig, tieSmall, oldest);
		}
	}

	@Test
	void emptySessionList() {
		CursorPageRes<SessionRes> page = service.list(Ulid.next(), null, null);

		assertThat(page.items()).isEmpty();
		assertThat(page.nextCursor()).isNull();
	}

	@Test
	void listCursorSurvivesDeletedOrUpdatedSession() {
		String user = Ulid.next();
		String third = putSession(user, 1).getSessionId();
		String second = putSession(user, 2).getSessionId();
		String first = putSession(user, 3).getSessionId();
		String cursor = service.list(user, 1, null).nextCursor();

		serviceAt(BASE.plusSeconds(60)).rename(user, first, "갱신");
		assertThat(service.list(user, 5, cursor).items()).extracting(SessionRes::sessionId)
			.containsExactly(second, third);

		service.delete(user, first);
		assertThat(service.list(user, 5, cursor).items()).extracting(SessionRes::sessionId)
			.containsExactly(second, third);
	}

	@ParameterizedTest
	@ValueSource(ints = { 0, 51 })
	void rejectsLimitOutOfRange(int limit) {
		String user = Ulid.next();
		String sessionId = putSession(user, 0).getSessionId();

		assertCode(() -> service.list(user, limit, null), CommonErrorCode.VALIDATION_FAILED);
		assertCode(() -> service.get(user, sessionId, limit, null), CommonErrorCode.VALIDATION_FAILED);
	}

	@Test
	void rejectsForeignListCursor() {
		String user = Ulid.next();
		putSession(user, 0);
		putSession(user, 1);
		String cursor = service.list(user, 1, null).nextCursor();

		assertCode(() -> service.list(user, 1, "abc"), CommonErrorCode.VALIDATION_FAILED);
		assertCode(() -> service.list(Ulid.next(), 1, cursor), CommonErrorCode.VALIDATION_FAILED);
	}

	@Test
	void detailWithoutMessages() {
		String user = Ulid.next();
		String sessionId = putSession(user, 0).getSessionId();

		SessionDetailRes detail = service.get(user, sessionId, null, null);

		assertThat(detail.messages()).isEmpty();
		assertThat(detail.nextCursor()).isNull();
		assertThat(detail.hasUnrecordedMessages()).isFalse();
	}

	@Test
	void detailPagesFromNewestToOldest() {
		String user = Ulid.next();
		String twenty = putSession(user, 0).getSessionId();
		List<String> saved = putMessages(user, twenty, 20);

		SessionDetailRes exact = service.get(user, twenty, null, null);
		assertThat(ids(exact)).containsExactlyElementsOf(saved);
		assertThat(exact.nextCursor()).isNull();

		String more = putSession(user, 0).getSessionId();
		saved = putMessages(user, more, 21);
		SessionDetailRes first = service.get(user, more, null, null);
		SessionDetailRes second = service.get(user, more, null, first.nextCursor());
		assertThat(ids(first)).containsExactlyElementsOf(saved.subList(1, 21));
		assertThat(ids(second)).containsExactly(saved.getFirst());
		assertThat(second.nextCursor()).isNull();
		assertThat(second.title()).isEqualTo(first.title());

		for (int limit : new int[] { 1, 4, 7, 50 }) {
			assertThat(readMessages(user, more, limit)).containsExactlyElementsOf(saved);
		}
		assertThat(sessions.find(user, more).orElseThrow().getUpdatedAt()).isEqualTo(BASE);
	}

	@Test
	void newMessageDoesNotShiftOlderPages() {
		String user = Ulid.next();
		String sessionId = putSession(user, 0).getSessionId();
		List<String> saved = putMessages(user, sessionId, 6);
		SessionDetailRes first = service.get(user, sessionId, 3, null);

		putMessages(user, sessionId, 2);
		SessionDetailRes second = service.get(user, sessionId, 3, first.nextCursor());

		assertThat(ids(second)).containsExactlyElementsOf(saved.subList(0, 3));
		assertThat(second.nextCursor()).isNull();
	}

	@Test
	void hasUnrecordedMessagesFollowsLatestMessageOnEveryPage() {
		String user = Ulid.next();
		SessionItem session = putSession(user, 0);
		String sessionId = session.getSessionId();
		List<String> saved = putMessages(user, sessionId, 4);

		assertUnrecorded(user, sessionId, true);
		session.setLastRecordedMessageId(saved.get(2));
		sessionTable.putItem(session);
		assertUnrecorded(user, sessionId, true);
		session.setLastRecordedMessageId(saved.get(3));
		sessionTable.putItem(session);
		assertUnrecorded(user, sessionId, false);
	}

	@Test
	void rejectsCursorFromOtherSession() {
		String user = Ulid.next();
		String one = putSession(user, 0).getSessionId();
		String other = putSession(user, 0).getSessionId();
		putMessages(user, one, 2);
		putMessages(user, other, 2);
		String cursor = service.get(user, one, 1, null).nextCursor();

		assertCode(() -> service.get(user, other, 1, cursor), CommonErrorCode.VALIDATION_FAILED);
		assertCode(() -> service.get(user, one, 1, "!!!!"), CommonErrorCode.VALIDATION_FAILED);
	}

	@Test
	void titleLengthBoundaries() {
		String user = Ulid.next();
		String sessionId = putSession(user, 0).getSessionId();

		assertThat(service.rename(user, sessionId, "  a  ").title()).isEqualTo("a");
		assertThat(service.rename(user, sessionId, "가".repeat(50)).title()).hasSize(50);
		assertThat(service.rename(user, sessionId, "😀".repeat(50)).title()).hasSize(100);
		for (String invalid : new String[] { null, "", "   ", "가".repeat(51) }) {
			assertCode(() -> service.rename(user, sessionId, invalid), CommonErrorCode.VALIDATION_FAILED);
		}
	}

	@Test
	void renameKeepsOtherAttributesAndAdvancesUpdatedAt() {
		String user = Ulid.next();
		SessionItem session = putSession(user, 100);
		session.setLastRecordedMessageId(Ulid.next());
		sessionTable.putItem(session);

		// 시계가 저장된 값보다 느려도 updatedAt은 뒤로 가지 않는다.
		assertThat(service.rename(user, session.getSessionId(), "새 제목").updatedAt())
			.isEqualTo("2026-12-01T00:01:40.001Z");

		SessionItem saved = sessions.find(user, session.getSessionId()).orElseThrow();
		assertThat(saved.getTitle()).isEqualTo("새 제목");
		assertThat(saved.getCreatedAt()).isEqualTo(session.getCreatedAt());
		assertThat(saved.getLastRecordedMessageId()).isEqualTo(session.getLastRecordedMessageId());
		assertThat(saved.getUserId()).isEqualTo(user);
	}

	@Test
	void renameDoesNotReviveDeletedSession() {
		String user = Ulid.next();
		String sessionId = putSession(user, 0).getSessionId();
		service.delete(user, sessionId);

		assertNotFound(() -> service.rename(user, sessionId, "부활"));
		assertThat(sessions.find(user, sessionId)).isEmpty();
	}

	@Test
	void deletesSessionAndOnlyItsMessages() {
		String user = Ulid.next();
		String sessionId = putSession(user, 0).getSessionId();
		String other = putSession(user, 0).getSessionId();
		putMessages(user, sessionId, 60);
		List<String> kept = putMessages(user, other, 3);
		QaItem qa = QaItem.create(user, Ulid.next(), Domain.TECH, BASE);
		qa.setSessionId(sessionId);
		qaTable.putItem(qa);

		assertThat(service.delete(user, sessionId).deleted()).isTrue();

		assertThat(sessions.find(user, sessionId)).isEmpty();
		assertThat(messages.findAllAfter(user, sessionId, null)).isEmpty();
		assertThat(ids(service.get(user, other, null, null))).containsExactlyElementsOf(kept);
		assertThat(qaTable.getItem(Key.builder().partitionValue(qa.getPk()).sortValue(qa.getSk()).build()))
			.isNotNull();
		assertNotFound(() -> service.delete(user, sessionId));
	}

	@Test
	void deletesLeftoverMessagesWithoutSession() {
		String user = Ulid.next();
		String sessionId = Ulid.next();
		putMessages(user, sessionId, 3);

		assertThat(service.delete(user, sessionId).deleted()).isTrue();

		assertThat(messages.findAllAfter(user, sessionId, null)).isEmpty();
		assertNotFound(() -> service.delete(user, sessionId));
	}

	@Test
	void retriesUnprocessedDeletes() {
		String user = Ulid.next();
		String sessionId = putSession(user, 0).getSessionId();
		putMessages(user, sessionId, 30);

		assertThat(serviceUsing(unprocessing(3)).delete(user, sessionId).deleted()).isTrue();

		assertThat(messages.findAllAfter(user, sessionId, null)).isEmpty();
	}

	@Test
	void failedDeleteCanBeRetried() {
		String user = Ulid.next();
		String sessionId = putSession(user, 0).getSessionId();
		putMessages(user, sessionId, 3);

		assertThatThrownBy(() -> serviceUsing(unprocessing(Integer.MAX_VALUE)).delete(user, sessionId))
			.isInstanceOf(IllegalStateException.class);
		assertThat(sessions.find(user, sessionId)).isEmpty();
		assertThat(messages.findAllAfter(user, sessionId, null)).hasSize(3);

		assertThat(service.delete(user, sessionId).deleted()).isTrue();
		assertThat(messages.findAllAfter(user, sessionId, null)).isEmpty();
	}

	@Test
	void otherUsersSessionIsNotFound() {
		String owner = Ulid.next();
		String sessionId = putSession(owner, 0).getSessionId();
		putMessages(owner, sessionId, 2);
		String stranger = Ulid.next();

		assertNotFound(() -> service.get(stranger, sessionId, null, null));
		assertNotFound(() -> service.rename(stranger, sessionId, "탈취"));
		assertNotFound(() -> service.delete(stranger, sessionId));
		assertThat(messages.findAllAfter(owner, sessionId, null)).hasSize(2);
	}

	@ParameterizedTest
	@ValueSource(strings = { "a#b", "#", " " })
	void rejectsAbnormalSessionIdBeforeDynamoDb(String sessionId) {
		SessionRepository sessionMock = mock(SessionRepository.class);
		MessageRepository messageMock = mock(MessageRepository.class);
		SessionService guarded = new SessionService(sessionMock, messageMock);

		for (String id : new String[] { sessionId, "a".repeat(101) }) {
			assertNotFound(() -> guarded.get("user", id, null, null));
			assertNotFound(() -> guarded.rename("user", id, "제목"));
			assertNotFound(() -> guarded.delete("user", id));
		}
		verifyNoInteractions(sessionMock, messageMock);
	}

	private static SessionService serviceAt(Instant now) {
		return new SessionService(sessions, messages, Clock.fixed(now, ZoneOffset.UTC));
	}

	private static SessionService serviceUsing(DynamoDbClient client) {
		return new SessionService(sessions, new DynamoDbMessageRepository(client, messageTable));
	}

	// 처음 times번의 일괄 삭제는 아무것도 처리하지 않은 것으로 응답한다.
	private static DynamoDbClient unprocessing(int times) {
		return new DynamoDbClient() {

			private int calls;

			@Override
			public QueryResponse query(QueryRequest request) {
				return dynamoDb.query(request);
			}

			@Override
			public BatchWriteItemResponse batchWriteItem(BatchWriteItemRequest request) {
				Map<String, List<WriteRequest>> items = request.requestItems();
				assertThat(items.get(TABLE)).hasSizeLessThanOrEqualTo(25);
				if (calls++ < times) {
					return BatchWriteItemResponse.builder().unprocessedItems(items).build();
				}
				return dynamoDb.batchWriteItem(request);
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

	private static SessionItem putSession(String userId, int seconds) {
		SessionItem item = SessionItem.create(userId, Ulid.next(), BASE.plusSeconds(seconds));
		sessionTable.putItem(item);
		return item;
	}

	// 저장한 messageId를 오래된 순으로 돌려준다.
	private static List<String> putMessages(String userId, String sessionId, int count) {
		List<String> result = new ArrayList<>();
		for (int i = 0; i < count; i++) {
			MessageItem item = MessageItem.create(userId, sessionId, Ulid.next(), BASE.plusSeconds(i));
			item.setQuestion("q" + i);
			item.setAnswer("a" + i);
			messageTable.putItem(item);
			result.add(item.getMessageId());
		}
		return result;
	}

	private static List<String> readSessions(String userId, int limit) {
		List<String> result = new ArrayList<>();
		String cursor = null;
		do {
			CursorPageRes<SessionRes> page = service.list(userId, limit, cursor);
			assertThat(page.items()).hasSizeBetween(1, limit);
			page.items().forEach(item -> result.add(item.sessionId()));
			cursor = page.nextCursor();
		}
		while (cursor != null);
		return result;
	}

	// 최신 페이지부터 읽어 앞에 붙이면 전체가 오래된 순이 된다.
	private static List<String> readMessages(String userId, String sessionId, int limit) {
		List<String> result = new ArrayList<>();
		String cursor = null;
		do {
			SessionDetailRes page = service.get(userId, sessionId, limit, cursor);
			assertThat(page.messages()).hasSizeBetween(1, limit);
			result.addAll(0, ids(page));
			cursor = page.nextCursor();
		}
		while (cursor != null);
		return result;
	}

	private static void assertUnrecorded(String userId, String sessionId, boolean expected) {
		String cursor = null;
		do {
			SessionDetailRes page = service.get(userId, sessionId, 1, cursor);
			assertThat(page.hasUnrecordedMessages()).isEqualTo(expected);
			cursor = page.nextCursor();
		}
		while (cursor != null);
	}

	private static List<String> ids(SessionDetailRes detail) {
		return detail.messages().stream().map(MessageRes::messageId).toList();
	}

	private static void assertNotFound(ThrowingCallable call) {
		assertCode(call, SessionErrorCode.SESSION_NOT_FOUND);
	}

	private static void assertCode(ThrowingCallable call, ErrorCode code) {
		assertThatThrownBy(call).isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo(code));
	}

}
