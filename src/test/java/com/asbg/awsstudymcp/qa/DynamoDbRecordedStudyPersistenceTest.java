package com.asbg.awsstudymcp.qa;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Supplier;

import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

import com.asbg.awsstudymcp.common.ApiException;
import com.asbg.awsstudymcp.common.CommonErrorCode;
import com.asbg.awsstudymcp.common.ErrorCode;
import com.asbg.awsstudymcp.common.Keys;
import com.asbg.awsstudymcp.common.Ulid;
import com.asbg.awsstudymcp.idempotency.IdempotencyItem;
import com.asbg.awsstudymcp.qa.enums.Domain;
import com.asbg.awsstudymcp.qa.enums.EmbeddingStatus;
import com.asbg.awsstudymcp.qa.enums.Source;
import com.asbg.awsstudymcp.qa.enums.Verification;
import com.asbg.awsstudymcp.qa.exception.QaErrorCode;
import com.asbg.awsstudymcp.search.IndexingPublisher;
import com.asbg.awsstudymcp.session.DynamoDbSessionRepository;
import com.asbg.awsstudymcp.session.SessionItem;
import com.asbg.awsstudymcp.session.exception.SessionErrorCode;
import com.asbg.awsstudymcp.study.RagAnswerService;
import com.asbg.awsstudymcp.study.RecordedStudyPersistence.Batch;
import com.asbg.awsstudymcp.study.RecordedStudyPersistence.GeneratedQa;
import com.asbg.awsstudymcp.support.LocalDynamoDb;

import software.amazon.awssdk.enhanced.dynamodb.DynamoDbEnhancedClient;
import software.amazon.awssdk.enhanced.dynamodb.DynamoDbTable;
import software.amazon.awssdk.enhanced.dynamodb.TableSchema;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.CancellationReason;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItemsRequest;
import software.amazon.awssdk.services.dynamodb.model.TransactionCanceledException;

class DynamoDbRecordedStudyPersistenceTest {

	private static final String TABLE = "recorded-study-test";
	private static final Instant NOW = Instant.parse("2026-11-27T07:12:30.123456Z");
	private static final long EXPIRES_AT = NOW.getEpochSecond() + 24 * 60 * 60;

	private static DynamoDbClient dynamoDb;
	private static DynamoDbEnhancedClient enhanced;
	private static DynamoDbTable<QaItem> table;
	private static DynamoDbTable<SessionItem> sessionTable;

	private final String user = Ulid.next();
	private final FakePublisher publisher = new FakePublisher();

	@BeforeAll
	static void startDynamoDb() {
		dynamoDb = LocalDynamoDb.client();
		enhanced = DynamoDbEnhancedClient.builder().dynamoDbClient(dynamoDb).build();
		table = enhanced.table(TABLE, TableSchema.fromBean(QaItem.class));
		sessionTable = enhanced.table(TABLE, TableSchema.fromBean(SessionItem.class));
		LocalDynamoDb.createTable(table);
	}

	@Test
	void savesQaKeyAndCheckpointTogether() {
		String sessionId = session(user);
		Map<String, AttributeValue> before = item(user, Keys.sessionSk(sessionId));

		List<String> qaIds = save(sessionId, "key-1", () -> batch(null, "m1", "S3", "IAM", "EC2"));

		assertThat(qaIds).hasSize(3).isSorted();
		assertThat(qaCount(user)).isEqualTo(3);
		List<String> topics = List.of("S3", "IAM", "EC2");
		for (int i = 0; i < qaIds.size(); i++) {
			QaItem saved = repository().find(user, qaIds.get(i)).orElseThrow();
			assertThat(saved.getUserId()).isEqualTo(user);
			assertThat(saved.getSessionId()).isEqualTo(sessionId);
			assertThat(saved.getQuestion()).isEqualTo(topics.get(i) + "란?");
			assertThat(saved.getAnswer()).isEqualTo(topics.get(i) + " 복습 답변");
			assertThat(saved.getDomain()).isEqualTo(Domain.TECH);
			assertThat(saved.getTags()).containsExactly("aws", "s3");
			assertThat(saved.getPrimaryTag()).isEqualTo("aws");
			assertThat(saved.getSource()).isEqualTo(Source.INTERNAL_AI);
			assertThat(saved.getVerification()).isEqualTo(Verification.UNVERIFIED);
			assertThat(saved.getEmbeddingStatus()).isEqualTo(EmbeddingStatus.PENDING);
			assertThat(saved.getReferenceCount()).isEqualTo(2);
			assertThat(saved.getVersion()).isEqualTo(1);
			assertThat(saved.getGsi1Pk()).isEqualTo(Keys.gsi1Pk(user, Domain.TECH));
			assertThat(saved.getGsi1Sk()).isEqualTo(Keys.gsi1Sk(NOW));
		}
		assertThat(repository().findPage(user, Domain.TECH, null, 10).items()).hasSize(3);

		Map<String, AttributeValue> key = item(user, Keys.idempotencySk("key-1"));
		assertThat(key).containsOnlyKeys("PK", "SK", "userId", "key", "qaIds", "sessionId", "expiresAt");
		assertThat(key.get("sessionId").s()).isEqualTo(sessionId);
		assertThat(key.get("qaIds").l()).extracting(AttributeValue::s).containsExactlyElementsOf(qaIds);
		assertThat(key.get("expiresAt").n()).isEqualTo(String.valueOf(EXPIRES_AT));

		Map<String, AttributeValue> after = item(user, Keys.sessionSk(sessionId));
		assertThat(after.get("lastRecordedMessageId").s()).isEqualTo("m1");
		assertThat(after.get("updatedAt")).isEqualTo(before.get("updatedAt"));
		assertThat(publisher.published).containsExactlyElementsOf(published(qaIds));
	}

	@Test
	void advancesExistingCheckpoint() {
		String sessionId = session(user);
		save(sessionId, "key-1", () -> batch(null, "m1", "S3"));

		save(sessionId, "key-2", () -> batch("m1", "m2", "IAM"));

		assertThat(checkpoint(sessionId)).isEqualTo("m2");
		assertThat(qaCount(user)).isEqualTo(2);
	}

	@Test
	void sameKeyReturnsFirstResultWithoutPreparingOrPublishing() {
		String sessionId = session(user);
		List<String> first = save(sessionId, "key-1", () -> batch(null, "m1", "S3", "IAM"));
		publisher.published.clear();

		List<String> second = save(sessionId, "key-1", mustNotPrepare());

		assertThat(second).isEqualTo(first);
		assertThat(qaCount(user)).isEqualTo(2);
		assertThat(publisher.published).isEmpty();
	}

	@Test
	void sameKeyWithOtherSessionConflicts() {
		String sessionId = session(user);
		String other = session(user);
		save(sessionId, "key-1", () -> batch(null, "m1", "S3"));

		assertError(() -> save(other, "key-1", mustNotPrepare()), CommonErrorCode.CONFLICT);
	}

	// 모든 QA가 삭제돼도 다른 세션이 쓴 키는 QA_002가 아니라 409다.
	@Test
	void sameKeyWithOtherSessionConflictsEvenAfterAllQaDeleted() {
		String sessionId = session(user);
		String other = session(user);
		List<String> qaIds = save(sessionId, "key-1", () -> batch(null, "m1", "S3"));
		repository().delete(user, qaIds.getFirst());

		assertError(() -> save(other, "key-1", mustNotPrepare()), CommonErrorCode.CONFLICT);
		assertError(() -> save(sessionId, "key-1", mustNotPrepare()), QaErrorCode.IDEMPOTENT_QA_DELETED);
	}

	@Test
	void keyUsedForSingleSaveConflicts() {
		String sessionId = session(user);
		enhanced.table(TABLE, TableSchema.fromBean(IdempotencyItem.class))
			.putItem(IdempotencyItem.forSingle(user, "key-1", Ulid.next(), NOW));

		assertError(() -> save(sessionId, "key-1", mustNotPrepare()), CommonErrorCode.CONFLICT);
		assertThat(qaCount(user)).isZero();
	}

	@ParameterizedTest
	@ValueSource(strings = { "", "m0" })
	void staleCheckpointStoresNothing(String previous) {
		String sessionId = session(user);
		save(sessionId, "key-1", () -> batch(null, "m1", "S3"));
		publisher.published.clear();

		assertError(() -> save(sessionId, "key-2", () -> batch(previous.isEmpty() ? null : previous, "m2", "IAM")),
				CommonErrorCode.CONFLICT);

		assertThat(qaCount(user)).isEqualTo(1);
		assertThat(item(user, Keys.idempotencySk("key-2"))).isEmpty();
		assertThat(checkpoint(sessionId)).isEqualTo("m1");
		assertThat(publisher.published).isEmpty();
	}

	@Test
	void missingOrOtherUsersSessionIsNotFound() {
		String others = session(Ulid.next());

		assertError(() -> save(Ulid.next(), "key-1", mustNotPrepare()), SessionErrorCode.SESSION_NOT_FOUND);
		assertError(() -> save(others, "key-1", mustNotPrepare()), SessionErrorCode.SESSION_NOT_FOUND);
		assertNothingSaved();
	}

	@Test
	void sessionDeletedWhilePreparingStoresNothing() {
		String sessionId = session(user);

		assertError(() -> save(sessionId, "key-1", () -> {
			sessions().delete(user, sessionId);
			return batch(null, "m1", "S3");
		}), SessionErrorCode.SESSION_NOT_FOUND);

		assertNothingSaved();
		// 갱신 요청이 삭제한 세션을 다시 만들지 않는다.
		assertThat(item(user, Keys.sessionSk(sessionId))).isEmpty();
	}

	@Test
	void returnsResultAfterSessionIsDeleted() {
		String sessionId = session(user);
		List<String> first = save(sessionId, "key-1", () -> batch(null, "m1", "S3"));
		sessions().delete(user, sessionId);

		assertThat(save(sessionId, "key-1", mustNotPrepare())).isEqualTo(first);
	}

	@Test
	void returnsOnlyRemainingQaAndNeverRecreates() {
		String sessionId = session(user);
		List<String> qaIds = save(sessionId, "key-1", () -> batch(null, "m1", "S3", "IAM", "EC2"));
		repository().delete(user, qaIds.get(1));

		assertThat(save(sessionId, "key-1", mustNotPrepare())).containsExactly(qaIds.get(0), qaIds.get(2));

		repository().delete(user, qaIds.get(0));
		repository().delete(user, qaIds.get(2));
		assertError(() -> save(sessionId, "key-1", mustNotPrepare()), QaErrorCode.IDEMPOTENT_QA_DELETED);
		assertThat(qaCount(user)).isZero();
	}

	@Test
	void expiredKeyIsNewRequest() {
		String sessionId = session(user);
		List<String> first = save(sessionId, "key-1", () -> batch(null, "m1", "S3"));
		Instant later = Instant.ofEpochSecond(EXPIRES_AT);

		List<String> second = persistence(dynamoDb, later, publisher).save(user, sessionId, "key-1",
				() -> batch("m1", "m2", "IAM"));

		assertThat(second).doesNotContainAnyElementsOf(first);
		assertThat(qaCount(user)).isEqualTo(2);
		assertThat(item(user, Keys.idempotencySk("key-1")).get("qaIds").l()).extracting(AttributeValue::s)
			.containsExactlyElementsOf(second);
	}

	@Test
	void emptyRecordsAreRejected() {
		String sessionId = session(user);

		assertError(() -> save(sessionId, "key-1", () -> batch(null, "m1")), CommonErrorCode.VALIDATION_FAILED);
		assertNothingSaved();
		assertThat(checkpoint(sessionId)).isNull();
	}

	@Test
	void concurrentSameKeyCreatesOneBatch() throws Exception {
		for (int round = 0; round < 10; round++) {
			String sessionId = session(user);
			String key = "key-" + round;

			var results = concurrently(() -> save(sessionId, key, () -> batch(null, "m1", "S3", "IAM")),
					() -> save(sessionId, key, () -> batch(null, "m1", "S3", "IAM")));

			assertThat(results.get(0).get()).isEqualTo(results.get(1).get());
			assertThat(qaCount(user)).isEqualTo((round + 1) * 2);
		}
	}

	// 두 요청이 모두 요약을 마친 뒤에 저장하게 맞춘다.
	@Test
	void concurrentDifferentKeysSaveOnlyOne() throws Exception {
		for (int round = 0; round < 10; round++) {
			String sessionId = session(user);
			var prepared = new CyclicBarrier(2);
			Supplier<Batch> prepare = () -> {
				await(prepared);
				return batch(null, "m1", "S3", "IAM");
			};
			String first = "first-" + round;
			String second = "second-" + round;

			var results = concurrently(() -> save(sessionId, first, prepare),
					() -> save(sessionId, second, prepare));

			int succeeded = 0;
			for (var result : results) {
				try {
					result.get();
					succeeded++;
				}
				catch (java.util.concurrent.ExecutionException e) {
					assertThat(e.getCause()).isInstanceOfSatisfying(ApiException.class,
							cause -> assertThat(cause.code()).isEqualTo(CommonErrorCode.CONFLICT));
				}
			}
			assertThat(succeeded).isEqualTo(1);
			assertThat(qaCount(user)).isEqualTo((round + 1) * 2);
		}
	}

	// 먼저 끝난 같은 요청 때문에 요약할 대화가 없어진 상황
	@Test
	void returnsWinnersResultWhenPrepareFails() {
		String sessionId = session(user);
		var winner = new ArrayList<String>();

		List<String> result = save(sessionId, "key-1", () -> {
			winner.addAll(save(sessionId, "key-1", () -> batch(null, "m1", "S3")));
			throw new ApiException(CommonErrorCode.CONFLICT, "저장할 새 대화가 없습니다.");
		});

		assertThat(result).isEqualTo(winner);
		assertThat(qaCount(user)).isEqualTo(1);
	}

	@Test
	void returnsWinnersResultWhenTransactionIsCancelled() {
		String sessionId = session(user);
		var winner = new ArrayList<String>();

		List<String> result = save(sessionId, "key-1", () -> {
			Batch batch = batch(null, "m1", "S3");
			// 안쪽 요청이 먼저 저장해 바깥 트랜잭션의 조건이 실패한다.
			winner.addAll(save(sessionId, "key-1", () -> batch(null, "m1", "IAM")));
			publisher.published.clear();
			return batch;
		});

		assertThat(result).isEqualTo(winner);
		assertThat(qaCount(user)).isEqualTo(1);
		assertThat(publisher.published).isEmpty();
	}

	// 실제 트랜잭션에서 QA 한 건의 조건이 실패하면 나머지도 남지 않는다.
	@Test
	void partialFailureRollsBackEverything() {
		String sessionId = session(user);
		DynamoDbClient client = beforeWrite(request -> {
			var last = request.transactItems().getLast().put().item();
			dynamoDb.putItem(r -> r.tableName(TABLE)
				.item(Map.of(Keys.PK, last.get(Keys.PK), Keys.SK, last.get(Keys.SK))));
		});

		assertThatThrownBy(() -> persistence(client, NOW, publisher).save(user, sessionId, "key-1",
				() -> batch(null, "m1", "S3", "IAM")))
			.isInstanceOf(TransactionCanceledException.class);

		// 미리 넣은 충돌 항목 하나만 남는다.
		assertThat(qaCount(user)).isEqualTo(1);
		assertThat(item(user, Keys.idempotencySk("key-1"))).isEmpty();
		assertThat(checkpoint(sessionId)).isNull();
		assertThat(publisher.published).isEmpty();
	}

	@Test
	void retriesTransactionConflict() {
		String sessionId = session(user);
		var attempts = new AtomicInteger();

		List<String> qaIds = persistence(conflicting(attempts, 2), NOW, publisher).save(user, sessionId, "key-1",
				() -> batch(null, "m1", "S3"));

		assertThat(attempts).hasValue(3);
		assertThat(qaIds).hasSize(1);
		assertThat(qaCount(user)).isEqualTo(1);
	}

	@Test
	void stopsRetryingAndStoresNothing() {
		String sessionId = session(user);
		var attempts = new AtomicInteger();
		DynamoDbClient client = conflicting(attempts, Integer.MAX_VALUE);

		assertError(() -> persistence(client, NOW, publisher).save(user, sessionId, "key-1",
				() -> batch(null, "m1", "S3")), CommonErrorCode.CONFLICT);

		assertThat(attempts).hasValue(3);
		assertNothingSaved();
	}

	@Test
	void publishFailureDoesNotFailSave() {
		String sessionId = session(user);
		publisher.fail = true;

		List<String> qaIds = save(sessionId, "key-1", () -> batch(null, "m1", "S3", "IAM"));

		assertThat(publisher.published).containsExactlyElementsOf(published(qaIds));
		assertThat(qaCount(user)).isEqualTo(2);
		assertThat(checkpoint(sessionId)).isEqualTo("m1");
	}

	@Test
	void savesWithoutPublisher() {
		String sessionId = session(user);

		List<String> qaIds = persistence(dynamoDb, NOW, null).save(user, sessionId, "key-1",
				() -> batch(null, "m1", "S3"));

		assertThat(qaIds).hasSize(1);
		assertThat(qaCount(user)).isEqualTo(1);
	}

	private List<String> save(String sessionId, String key, Supplier<Batch> prepare) {
		return persistence(dynamoDb, NOW, publisher).save(user, sessionId, key, prepare);
	}

	private static DynamoDbRecordedStudyPersistence persistence(DynamoDbClient client, Instant now,
			IndexingPublisher publisher) {
		var beans = new StaticListableBeanFactory();
		if (publisher != null) {
			beans.addBean("publisher", publisher);
		}
		ObjectProvider<IndexingPublisher> provider = beans.getBeanProvider(IndexingPublisher.class);
		return new DynamoDbRecordedStudyPersistence(client, table, repository(), sessions(), provider,
				Clock.fixed(now, ZoneOffset.UTC));
	}

	private static DynamoDbQaRepository repository() {
		return new DynamoDbQaRepository(enhanced, dynamoDb, table);
	}

	private static DynamoDbSessionRepository sessions() {
		return new DynamoDbSessionRepository(dynamoDb, sessionTable);
	}

	private static String session(String userId) {
		String sessionId = Ulid.next();
		sessions().create(SessionItem.create(userId, sessionId, NOW.minusSeconds(600)));
		return sessionId;
	}

	private String checkpoint(String sessionId) {
		return sessions().find(user, sessionId).orElseThrow().getLastRecordedMessageId();
	}

	private static Batch batch(String previous, String last, String... topics) {
		var records = new ArrayList<GeneratedQa>();
		for (String topic : topics) {
			records.add(new GeneratedQa(topic + "란?", topic + " 복습 답변",
					new RagAnswerService.Classification(Domain.TECH, List.of("aws", "s3"), "aws"), Source.INTERNAL_AI,
					Verification.UNVERIFIED, EmbeddingStatus.PENDING, 2));
		}
		return new Batch(previous, last, records);
	}

	private static Supplier<Batch> mustNotPrepare() {
		return () -> {
			throw new AssertionError("prepare를 호출하면 안 됩니다.");
		};
	}

	@SafeVarargs
	private static List<Future<List<String>>> concurrently(Supplier<List<String>>... requests) throws Exception {
		var barrier = new CyclicBarrier(requests.length);
		var futures = new ArrayList<Future<List<String>>>();
		try (var executor = Executors.newFixedThreadPool(requests.length)) {
			for (var request : requests) {
				futures.add(executor.submit(() -> {
					await(barrier);
					return request.get();
				}));
			}
		}
		return futures;
	}

	private static void await(CyclicBarrier barrier) {
		try {
			barrier.await(5, TimeUnit.SECONDS);
		}
		catch (Exception e) {
			throw new IllegalStateException(e);
		}
	}

	// 트랜잭션 직전에 다른 작업이 끼어드는 상황
	@SuppressWarnings("unchecked")
	private static DynamoDbClient beforeWrite(Consumer<TransactWriteItemsRequest> interference) {
		DynamoDbClient client = mock(DynamoDbClient.class, delegatesTo(dynamoDb));
		doAnswer(invocation -> {
			var builder = TransactWriteItemsRequest.builder();
			invocation.<Consumer<TransactWriteItemsRequest.Builder>>getArgument(0).accept(builder);
			TransactWriteItemsRequest request = builder.build();
			interference.accept(request);
			return dynamoDb.transactWriteItems(request);
		}).when(client).transactWriteItems(any(Consumer.class));
		return client;
	}

	// 처음 failures번은 TransactionConflict로 취소되고 이후에는 실제로 저장한다.
	@SuppressWarnings("unchecked")
	private static DynamoDbClient conflicting(AtomicInteger attempts, int failures) {
		DynamoDbClient client = mock(DynamoDbClient.class, delegatesTo(dynamoDb));
		List<CancellationReason> reasons = List.of(CancellationReason.builder().code("TransactionConflict").build(),
				CancellationReason.builder().code("None").build());
		doAnswer(invocation -> {
			if (attempts.incrementAndGet() <= failures) {
				throw TransactionCanceledException.builder().cancellationReasons(reasons).build();
			}
			return dynamoDb.transactWriteItems(invocation.<Consumer<TransactWriteItemsRequest.Builder>>getArgument(0));
		}).when(client).transactWriteItems(any(Consumer.class));
		return client;
	}

	private List<String> published(List<String> qaIds) {
		return qaIds.stream().map(qaId -> user + "/" + qaId).toList();
	}

	private void assertNothingSaved() {
		assertThat(qaCount(user)).isZero();
		assertThat(items(user, "IDEM#")).isEmpty();
		assertThat(publisher.published).isEmpty();
	}

	private static Map<String, AttributeValue> item(String userId, String sk) {
		return dynamoDb.getItem(r -> r.tableName(TABLE)
			.key(Map.of(Keys.PK, AttributeValue.fromS(Keys.userPk(userId)), Keys.SK, AttributeValue.fromS(sk)))
			.consistentRead(true)).item();
	}

	private static List<Map<String, AttributeValue>> items(String userId, String prefix) {
		return dynamoDb.query(r -> r.tableName(TABLE)
			.keyConditionExpression("PK = :pk AND begins_with(SK, :sk)")
			.expressionAttributeValues(Map.of(":pk", AttributeValue.fromS(Keys.userPk(userId)), ":sk",
					AttributeValue.fromS(prefix)))
			.consistentRead(true))
			.items();
	}

	private static int qaCount(String userId) {
		return items(userId, Keys.QA_PREFIX).size();
	}

	private static void assertError(ThrowingCallable call, ErrorCode code) {
		assertThatThrownBy(call)
			.isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo(code));
	}

	private static final class FakePublisher implements IndexingPublisher {

		private final List<String> published = new ArrayList<>();
		private boolean fail;

		@Override
		public synchronized void upsert(String userId, String qaId) {
			published.add(userId + "/" + qaId);
			if (fail) {
				throw new IllegalStateException("발행 실패");
			}
		}

		@Override
		public void updateMeta(String userId, String qaId) {
			throw new AssertionError("호출하면 안 됩니다.");
		}

		@Override
		public void delete(String userId, String qaId) {
			throw new AssertionError("호출하면 안 됩니다.");
		}

	}

}
