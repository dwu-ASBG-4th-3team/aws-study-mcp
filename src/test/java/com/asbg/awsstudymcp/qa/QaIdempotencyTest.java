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

import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.asbg.awsstudymcp.common.ApiException;
import com.asbg.awsstudymcp.common.CommonErrorCode;
import com.asbg.awsstudymcp.common.ErrorCode;
import com.asbg.awsstudymcp.common.Keys;
import com.asbg.awsstudymcp.common.Ulid;
import com.asbg.awsstudymcp.idempotency.IdempotencyItem;
import com.asbg.awsstudymcp.qa.enums.Domain;
import com.asbg.awsstudymcp.qa.enums.Rating;
import com.asbg.awsstudymcp.qa.exception.QaErrorCode;
import com.asbg.awsstudymcp.search.IndexingPublisher;
import com.asbg.awsstudymcp.support.LocalDynamoDb;

import software.amazon.awssdk.enhanced.dynamodb.DynamoDbEnhancedClient;
import software.amazon.awssdk.enhanced.dynamodb.DynamoDbTable;
import software.amazon.awssdk.enhanced.dynamodb.TableSchema;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.CancellationReason;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItemsRequest;
import software.amazon.awssdk.services.dynamodb.model.TransactionCanceledException;

class QaIdempotencyTest {

	private static final String TABLE = "qa-idempotency-test";
	private static final Instant NOW = Instant.parse("2026-11-27T07:12:30.123456Z");
	private static final long EXPIRES_AT = NOW.getEpochSecond() + 24 * 60 * 60;

	private static DynamoDbClient dynamoDb;
	private static DynamoDbEnhancedClient enhanced;
	private static DynamoDbTable<QaItem> table;

	private final String user = Ulid.next();

	@BeforeAll
	static void startDynamoDb() {
		dynamoDb = LocalDynamoDb.client();
		enhanced = DynamoDbEnhancedClient.builder().dynamoDbClient(dynamoDb).build();
		table = enhanced.table(TABLE, TableSchema.fromBean(QaItem.class));
		LocalDynamoDb.createTable(table);
	}

	@Test
	void savesQaAndKeyTogether() {
		var saved = save(NOW, user, "key-1");

		Map<String, AttributeValue> key = item(user, Keys.idempotencySk("key-1"));
		assertThat(key).containsOnlyKeys("PK", "SK", "userId", "key", "qaId", "expiresAt");
		assertThat(key.get("qaId").s()).isEqualTo(saved.qaId());
		assertThat(key.get("expiresAt").n()).isEqualTo(String.valueOf(EXPIRES_AT));
		assertThat(item(user, Keys.qaSk(saved.qaId())).get("version").n()).isEqualTo("1");
	}

	// 두 저장 경로가 같은 속성을 남겨야 한다.
	@Test
	void storesSameAttributesWithAndWithoutKey() {
		var withKey = save(NOW, user, "key-1");
		var withoutKey = save(NOW, user, null);

		Map<String, AttributeValue> expected = item(user, Keys.qaSk(withoutKey.qaId()));
		Map<String, AttributeValue> actual = item(user, Keys.qaSk(withKey.qaId()));
		assertThat(actual.keySet()).isEqualTo(expected.keySet());
		assertThat(actual.get("version")).isEqualTo(expected.get("version"));
		assertThat(actual.get("tags")).isEqualTo(expected.get("tags"));
	}

	@Test
	void sameKeyReturnsFirstResult() {
		var first = save(NOW, user, "key-1");

		var second = save(NOW.plusSeconds(60), user, "key-1");

		assertThat(second).isEqualTo(first);
		assertThat(qaCount(user)).isEqualTo(1);
		assertThat(item(user, Keys.idempotencySk("key-1")).get("expiresAt").n())
			.isEqualTo(String.valueOf(EXPIRES_AT));
	}

	@Test
	void replayReturnsCurrentRecordState() {
		var first = save(NOW, user, "key-1");
		service(dynamoDb, NOW).rate(user, first.qaId(), Rating.CONFUSED);
		dynamoDb.updateItem(r -> r.tableName(TABLE)
			.key(key(user, Keys.qaSk(first.qaId())))
			.updateExpression("SET embeddingStatus = :v")
			.expressionAttributeValues(Map.of(":v", AttributeValue.fromS("COMPLETED"))));

		var second = save(NOW.plusSeconds(60), user, "key-1");

		assertThat(second.qaId()).isEqualTo(first.qaId());
		assertThat(second.createdAt()).isEqualTo(first.createdAt());
		assertThat(second.embeddingStatus().name()).isEqualTo("COMPLETED");
	}

	@Test
	void differentKeysSaveSeparately() {
		var first = save(NOW, user, "key-1");
		var second = save(NOW, user, "key-2");

		assertThat(second.qaId()).isNotEqualTo(first.qaId());
		assertThat(qaCount(user)).isEqualTo(2);
	}

	@Test
	void withoutKeyAlwaysSavesNewRecord() {
		save(NOW, user, null);
		save(NOW, user, null);

		assertThat(qaCount(user)).isEqualTo(2);
		assertThat(items(user, "IDEM#")).isEmpty();
	}

	@Test
	void sameKeyOfOtherUserIsIndependent() {
		String other = Ulid.next();
		var mine = save(NOW, user, "key-1");

		var others = service(dynamoDb, NOW).save(other, "다른 질문", "다른 답변", Domain.BILLING, null, "key-1");

		assertThat(others.qaId()).isNotEqualTo(mine.qaId());
		assertThat(qaCount(user)).isEqualTo(1);
		assertThat(qaCount(other)).isEqualTo(1);
		assertThat(save(NOW, user, "key-1")).isEqualTo(mine);
	}

	@Test
	void keyIsValidJustBeforeExpiry() {
		var first = save(NOW, user, "key-1");

		var second = save(Instant.ofEpochSecond(EXPIRES_AT).minusMillis(1), user, "key-1");

		assertThat(second).isEqualTo(first);
		assertThat(qaCount(user)).isEqualTo(1);
	}

	// TTL이 아직 지우지 않은 레코드가 남아 있어도 만료 시각부터는 새 요청이다.
	@ParameterizedTest
	@ValueSource(longs = { 0, 1, 3_600 })
	void expiredKeyIsNewRequest(long secondsAfterExpiry) {
		var first = save(NOW, user, "key-1");
		Instant later = Instant.ofEpochSecond(EXPIRES_AT + secondsAfterExpiry);

		var second = service(dynamoDb, later).save(user, "새 질문", "새 답변", Domain.TECH, null, "key-1");

		assertThat(second.qaId()).isNotEqualTo(first.qaId());
		assertThat(qaCount(user)).isEqualTo(2);
		Map<String, AttributeValue> key = item(user, Keys.idempotencySk("key-1"));
		assertThat(key.get("qaId").s()).isEqualTo(second.qaId());
		assertThat(key.get("expiresAt").n()).isEqualTo(String.valueOf(later.getEpochSecond() + 24 * 60 * 60));
	}

	@Test
	void deletedRecordIsNotRecreated() {
		var first = save(NOW, user, "key-1");
		service(dynamoDb, NOW).delete(user, first.qaId());

		assertError(() -> save(NOW, user, "key-1"), QaErrorCode.IDEMPOTENT_QA_DELETED);
		assertError(() -> service(dynamoDb, NOW).save(user, "다른 질문", "a", Domain.TECH, null, "key-1"),
				QaErrorCode.IDEMPOTENT_QA_DELETED);
		assertThat(qaCount(user)).isZero();
	}

	@Test
	void deletedRecordKeyCanBeUsedAfterExpiry() {
		var first = save(NOW, user, "key-1");
		service(dynamoDb, NOW).delete(user, first.qaId());

		var second = save(Instant.ofEpochSecond(EXPIRES_AT), user, "key-1");

		assertThat(second.qaId()).isNotEqualTo(first.qaId());
		assertThat(qaCount(user)).isEqualTo(1);
	}

	@Test
	void differentContentConflicts() {
		save(NOW, user, "key-1");
		QaService service = service(dynamoDb, NOW);
		List<String> tags = List.of("iam");

		assertError(() -> service.save(user, "x", "a", Domain.SECURITY, tags, "key-1"), CommonErrorCode.CONFLICT);
		assertError(() -> service.save(user, "q", "x", Domain.SECURITY, tags, "key-1"), CommonErrorCode.CONFLICT);
		assertError(() -> service.save(user, "q", "a", Domain.TECH, tags, "key-1"), CommonErrorCode.CONFLICT);
		assertError(() -> service.save(user, "q", "a", Domain.SECURITY, List.of("sts"), "key-1"),
				CommonErrorCode.CONFLICT);
		assertError(() -> service.save(user, "q", "a", Domain.SECURITY, null, "key-1"), CommonErrorCode.CONFLICT);
		assertThat(qaCount(user)).isEqualTo(1);
	}

	// 저장할 때와 같은 규칙으로 정리한 값을 비교한다.
	@Test
	void contentIsComparedAfterNormalization() {
		QaService service = service(dynamoDb, NOW);
		var first = service.save(user, "q", "a", null, null, "key-1");

		var second = service.save(user, " q ", "a\n", Domain.UNCLASSIFIED, List.of(), "key-1");

		assertThat(second).isEqualTo(first);
	}

	@Test
	void batchRecordConflicts() {
		enhanced.table(TABLE, TableSchema.fromBean(IdempotencyItem.class))
			.putItem(IdempotencyItem.forBatch(user, "key-1", List.of(Ulid.next()), NOW));

		assertError(() -> save(NOW, user, "key-1"), CommonErrorCode.CONFLICT);
		assertThat(qaCount(user)).isZero();
	}

	@ParameterizedTest
	@ValueSource(strings = { "", " ", "a b", " key", "key ", "a\tb", "a\nb", "a b", "a　b" })
	void rejectsBlankOrSpacedKey(String key) {
		assertError(() -> save(NOW, user, key), CommonErrorCode.VALIDATION_FAILED);
		assertThat(qaCount(user)).isZero();
	}

	@Test
	void limitsKeyLength() {
		String longest = "k".repeat(QaService.MAX_IDEMPOTENCY_KEY_LENGTH);

		assertThat(save(NOW, user, longest).qaId()).isNotNull();
		assertError(() -> save(NOW, user, longest + "k"), CommonErrorCode.VALIDATION_FAILED);
		assertThat(qaCount(user)).isEqualTo(1);
	}

	@Test
	void concurrentRequestsSaveOnce() throws Exception {
		int threads = 8;
		QaService service = service(dynamoDb, NOW);
		for (int round = 0; round < 10; round++) {
			String key = "key-" + round;
			var barrier = new CyclicBarrier(threads);
			List<Future<QaService.SaveResult>> futures = new ArrayList<>();
			try (var executor = Executors.newFixedThreadPool(threads)) {
				for (int i = 0; i < threads; i++) {
					futures.add(executor.submit(() -> {
						barrier.await(5, TimeUnit.SECONDS);
						return service.save(user, "q", "a", Domain.SECURITY, List.of("iam"), key);
					}));
				}
			}
			List<QaService.SaveResult> results = new ArrayList<>();
			for (var future : futures) {
				results.add(future.get());
			}
			assertThat(results).containsOnly(results.getFirst());
			assertThat(qaCount(user)).isEqualTo(round + 1);
		}
	}

	// 키를 읽은 직후에 같은 키의 다른 요청이 먼저 저장한 상황. 조건 실패 후 그 결과를 돌려준다.
	@Test
	void returnsWinnersResultWhenKeyConditionFails() {
		var winner = new ArrayList<QaService.SaveResult>();
		DynamoDbClient client = beforeWrite(1, () -> winner.add(save(NOW, user, "key-1")));

		var result = service(client, NOW).save(user, "q", "a", Domain.SECURITY, List.of("iam"), "key-1");

		assertThat(result).isEqualTo(winner.getFirst());
		assertThat(qaCount(user)).isEqualTo(1);
	}

	@Test
	void retriesTransactionConflict() {
		var attempts = new AtomicInteger();
		DynamoDbClient client = cancelling(attempts, 2, "None", "TransactionConflict");

		var result = service(client, NOW).save(user, "q", "a", Domain.SECURITY, null, "key-1");

		assertThat(attempts).hasValue(3);
		assertThat(item(user, Keys.qaSk(result.qaId()))).isNotEmpty();
		assertThat(qaCount(user)).isEqualTo(1);
	}

	@Test
	void stopsRetryingAndSavesNothing() {
		var attempts = new AtomicInteger();
		DynamoDbClient client = cancelling(attempts, Integer.MAX_VALUE, "TransactionConflict", "None");

		assertError(() -> service(client, NOW).save(user, "q", "a", null, null, "key-1"), CommonErrorCode.CONFLICT);
		assertThat(attempts).hasValue(3);
		assertNothingSaved();
	}

	@ParameterizedTest
	@ValueSource(strings = { "ConditionalCheckFailed,None", "ConditionalCheckFailed,ConditionalCheckFailed",
			"None,ThrottlingError", "TransactionConflict,ValidationError",
			"ProvisionedThroughputExceeded,ConditionalCheckFailed" })
	void otherCancellationIsNotSwallowed(String reasons) {
		var attempts = new AtomicInteger();
		DynamoDbClient client = cancelling(attempts, Integer.MAX_VALUE, reasons.split(","));

		assertThatThrownBy(() -> service(client, NOW).save(user, "q", "a", null, null, "key-1"))
			.isInstanceOf(TransactionCanceledException.class);
		assertThat(attempts).hasValue(1);
		assertNothingSaved();
	}

	// 실제 트랜잭션에서 QA 쓰기가 실패하면 멱등성 키도 남지 않는다.
	@Test
	void failedQaWriteLeavesNoKey() {
		QaItem existing = newRecord(Ulid.next());
		repository(dynamoDb).save(existing);
		QaItem duplicate = newRecord(existing.getQaId());
		duplicate.setQuestion("덮어쓰기");
		IdempotencyItem key = IdempotencyItem.forSingle(user, "key-1", duplicate.getQaId(), NOW);

		assertThatThrownBy(() -> repository(dynamoDb).saveIfKeyUnused(duplicate, key, NOW))
			.isInstanceOf(TransactionCanceledException.class);
		assertThat(item(user, Keys.idempotencySk("key-1"))).isEmpty();
		assertThat(item(user, Keys.qaSk(existing.getQaId())).get("question").s()).isEqualTo("q");
	}

	@Test
	void saveDoesNotOverwriteExistingRecord() {
		QaItem existing = newRecord(Ulid.next());
		repository(dynamoDb).save(existing);
		QaItem duplicate = newRecord(existing.getQaId());
		duplicate.setQuestion("덮어쓰기");

		assertThatThrownBy(() -> repository(dynamoDb).save(duplicate))
			.isInstanceOf(ConditionalCheckFailedException.class);
		assertThat(item(user, Keys.qaSk(existing.getQaId())).get("question").s()).isEqualTo("q");
	}

	// version 속성이 없는 항목도 덮어쓰지 않는다.
	@Test
	void saveDoesNotOverwriteItemWithoutVersion() {
		String qaId = Ulid.next();
		dynamoDb.putItem(r -> r.tableName(TABLE).item(key(user, Keys.qaSk(qaId))));

		assertThatThrownBy(() -> repository(dynamoDb).save(newRecord(qaId)))
			.isInstanceOf(ConditionalCheckFailedException.class);
		assertThat(item(user, Keys.qaSk(qaId))).containsOnlyKeys("PK", "SK");
	}

	private QaItem newRecord(String qaId) {
		QaItem record = QaItem.create(user, qaId, Domain.TECH, NOW);
		record.setQuestion("q");
		record.setAnswer("a");
		return record;
	}

	private static QaService.SaveResult save(Instant now, String userId, String key) {
		return service(dynamoDb, now).save(userId, "q", "a", Domain.SECURITY, List.of("iam"), key);
	}

	private static DynamoDbQaRepository repository(DynamoDbClient client) {
		return new DynamoDbQaRepository(enhanced, client, table);
	}

	private static QaService service(DynamoDbClient client, Instant now) {
		return new QaService(repository(client), mock(IndexingPublisher.class), Clock.fixed(now, ZoneOffset.UTC));
	}

	// count번째 트랜잭션 직전에 다른 작업이 끼어드는 상황
	@SuppressWarnings("unchecked")
	private static DynamoDbClient beforeWrite(int count, Runnable interference) {
		DynamoDbClient client = mock(DynamoDbClient.class, delegatesTo(dynamoDb));
		var attempts = new AtomicInteger();
		doAnswer(invocation -> {
			if (attempts.incrementAndGet() == count) {
				interference.run();
			}
			return dynamoDb.transactWriteItems(invocation.<Consumer<TransactWriteItemsRequest.Builder>>getArgument(0));
		}).when(client).transactWriteItems(any(Consumer.class));
		return client;
	}

	// 처음 failures번은 지정한 사유로 취소되고 이후에는 실제로 저장한다.
	@SuppressWarnings("unchecked")
	private static DynamoDbClient cancelling(AtomicInteger attempts, int failures, String... codes) {
		DynamoDbClient client = mock(DynamoDbClient.class, delegatesTo(dynamoDb));
		List<CancellationReason> reasons = List.of(codes)
			.stream()
			.map(code -> CancellationReason.builder().code(code).build())
			.toList();
		doAnswer(invocation -> {
			if (attempts.incrementAndGet() <= failures) {
				throw TransactionCanceledException.builder().cancellationReasons(reasons).build();
			}
			return dynamoDb.transactWriteItems(invocation.<Consumer<TransactWriteItemsRequest.Builder>>getArgument(0));
		}).when(client).transactWriteItems(any(Consumer.class));
		return client;
	}

	private void assertNothingSaved() {
		assertThat(qaCount(user)).isZero();
		assertThat(items(user, "IDEM#")).isEmpty();
	}

	private static Map<String, AttributeValue> key(String userId, String sk) {
		return Map.of(Keys.PK, AttributeValue.fromS(Keys.userPk(userId)), Keys.SK, AttributeValue.fromS(sk));
	}

	private static Map<String, AttributeValue> item(String userId, String sk) {
		return dynamoDb.getItem(r -> r.tableName(TABLE).key(key(userId, sk)).consistentRead(true)).item();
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

}
