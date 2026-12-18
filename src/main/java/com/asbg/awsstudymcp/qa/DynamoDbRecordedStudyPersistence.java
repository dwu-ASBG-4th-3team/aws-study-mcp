package com.asbg.awsstudymcp.qa;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Repository;

import com.asbg.awsstudymcp.common.ApiException;
import com.asbg.awsstudymcp.common.CommonErrorCode;
import com.asbg.awsstudymcp.common.Keys;
import com.asbg.awsstudymcp.common.Ulid;
import com.asbg.awsstudymcp.idempotency.IdempotencyItem;
import com.asbg.awsstudymcp.qa.exception.QaErrorCode;
import com.asbg.awsstudymcp.search.IndexingPublisher;
import com.asbg.awsstudymcp.session.SessionIds;
import com.asbg.awsstudymcp.session.SessionItem;
import com.asbg.awsstudymcp.session.SessionRepository;
import com.asbg.awsstudymcp.study.RecordedStudyPersistence;

import software.amazon.awssdk.enhanced.dynamodb.DynamoDbTable;
import software.amazon.awssdk.enhanced.dynamodb.TableSchema;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.CancellationReason;
import software.amazon.awssdk.services.dynamodb.model.Put;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItem;
import software.amazon.awssdk.services.dynamodb.model.TransactionCanceledException;
import software.amazon.awssdk.services.dynamodb.model.Update;

// 웹 "기록으로 저장". QA 여러 건, 멱등성 결과, 세션의 마지막 기록 위치를 한 트랜잭션으로 저장한다.
@Repository
public class DynamoDbRecordedStudyPersistence implements RecordedStudyPersistence {

	private static final Logger log = LoggerFactory.getLogger(DynamoDbRecordedStudyPersistence.class);
	private static final int MAX_ATTEMPTS = 3;
	private static final String TRANSACTION_CONFLICT = "TransactionConflict";
	private static final String NONE = "None";
	private static final TableSchema<IdempotencyItem> IDEMPOTENCY_SCHEMA = TableSchema
		.fromBean(IdempotencyItem.class);

	private final DynamoDbClient client;
	private final DynamoDbTable<QaItem> table;
	private final QaRepository qaRepository;
	private final SessionRepository sessions;
	private final ObjectProvider<IndexingPublisher> publisherProvider;
	private final Clock clock;

	@Autowired
	public DynamoDbRecordedStudyPersistence(DynamoDbClient client, DynamoDbTable<QaItem> table,
			QaRepository qaRepository, SessionRepository sessions,
			ObjectProvider<IndexingPublisher> publisherProvider) {
		this(client, table, qaRepository, sessions, publisherProvider, Clock.systemUTC());
	}

	DynamoDbRecordedStudyPersistence(DynamoDbClient client, DynamoDbTable<QaItem> table, QaRepository qaRepository,
			SessionRepository sessions, ObjectProvider<IndexingPublisher> publisherProvider, Clock clock) {
		this.client = client;
		this.table = table;
		this.qaRepository = qaRepository;
		this.sessions = sessions;
		this.publisherProvider = publisherProvider;
		this.clock = clock;
	}

	@Override
	public List<String> save(String userId, String sessionId, String idempotencyKey, Supplier<Batch> prepare) {
		Optional<IdempotencyItem> used = findValidKey(userId, idempotencyKey);
		if (used.isPresent()) {
			return previousResult(userId, sessionId, used.get());
		}
		requireSession(userId, sessionId);

		Batch batch;
		try {
			batch = prepare.get();
		}
		catch (RuntimeException e) {
			// 키를 확인한 뒤 같은 요청이 먼저 저장을 끝내면 새 대화가 없어 실패한다. 이때는 그 결과를 돌려준다.
			Optional<IdempotencyItem> winner = findValidKey(userId, idempotencyKey);
			if (winner.isPresent()) {
				return previousResult(userId, sessionId, winner.get());
			}
			throw e;
		}
		if (batch.records().isEmpty()) {
			throw new ApiException(CommonErrorCode.VALIDATION_FAILED, "저장할 기록이 없습니다.");
		}
		return write(userId, sessionId, idempotencyKey, batch);
	}

	private List<String> write(String userId, String sessionId, String idempotencyKey, Batch batch) {
		Instant now = clock.instant();
		List<QaItem> records = batch.records().stream().map(r -> toItem(userId, sessionId, r, now)).toList();
		List<String> qaIds = records.stream().map(QaItem::getQaId).toList();

		var items = new ArrayList<TransactWriteItem>();
		items.add(checkpointUpdate(userId, sessionId, batch));
		items.add(keyPut(IdempotencyItem.forBatch(userId, idempotencyKey, qaIds, sessionId, now), now));
		records.forEach(record -> items.add(qaPut(record)));

		for (int attempt = 1;; attempt++) {
			try {
				client.transactWriteItems(r -> r.transactItems(items));
				break;
			}
			catch (TransactionCanceledException e) {
				// 취소 사유보다 현재 상태를 먼저 본다. 다른 요청이 무엇을 바꿨는지에 따라 응답이 다르다.
				Optional<IdempotencyItem> winner = findValidKey(userId, idempotencyKey);
				if (winner.isPresent()) {
					return previousResult(userId, sessionId, winner.get());
				}
				SessionItem session = requireSession(userId, sessionId);
				if (!Objects.equals(session.getLastRecordedMessageId(), batch.previousMessageId())) {
					throw new ApiException(CommonErrorCode.CONFLICT, "다른 요청이 먼저 기록을 저장했습니다. 다시 시도해 주세요.");
				}
				if (!isTransactionConflict(e)) {
					throw e;
				}
				if (attempt == MAX_ATTEMPTS) {
					throw new ApiException(CommonErrorCode.CONFLICT,
							"다른 요청이 같은 세션을 처리하고 있습니다. 잠시 후 다시 시도해 주세요.");
				}
				backOff(attempt);
			}
		}
		publish(userId, qaIds);
		return qaIds;
	}

	// 이미 처리한 키의 결과. 삭제된 기록은 다시 만들지 않고 남은 것만 돌려준다.
	private List<String> previousResult(String userId, String sessionId, IdempotencyItem used) {
		if (used.getQaIds() == null) {
			throw new ApiException(CommonErrorCode.CONFLICT, "이 idempotencyKey는 다른 종류의 저장 요청에 이미 사용되었습니다.");
		}
		// 키에 출처 세션이 있으면 QA가 삭제됐어도 먼저 비교한다. 없는 레코드는 아래에서 저장된 QA의 출처를 비교한다.
		if (used.getSessionId() != null && !used.getSessionId().equals(sessionId)) {
			throw new ApiException(CommonErrorCode.CONFLICT, "이 idempotencyKey는 다른 세션의 저장 요청에 이미 사용되었습니다.");
		}
		// 세션이 삭제됐어도 결과를 돌려줘야 하므로 세션이 아니라 저장된 QA의 출처를 비교한다.
		Map<String, QaItem> saved = qaRepository.findAll(userId, used.getQaIds())
			.stream()
			.collect(Collectors.toMap(QaItem::getQaId, Function.identity()));
		if (saved.isEmpty()) {
			throw new ApiException(QaErrorCode.IDEMPOTENT_QA_DELETED);
		}
		if (saved.values().stream().anyMatch(qa -> !Objects.equals(qa.getSessionId(), sessionId))) {
			throw new ApiException(CommonErrorCode.CONFLICT, "이 idempotencyKey는 다른 세션의 저장 요청에 이미 사용되었습니다.");
		}
		return used.getQaIds().stream().filter(saved::containsKey).toList();
	}

	private SessionItem requireSession(String userId, String sessionId) {
		SessionIds.require(sessionId);
		return sessions.find(userId, sessionId).orElseThrow(SessionIds::notFound);
	}

	// TTL 삭제는 늦을 수 있어 만료 시각을 직접 확인한다.
	private Optional<IdempotencyItem> findValidKey(String userId, String key) {
		Map<String, AttributeValue> item = client.getItem(r -> r.tableName(table.tableName())
			.key(key(userId, Keys.idempotencySk(key)))
			.consistentRead(true))
			.item();
		if (item.isEmpty()) {
			return Optional.empty();
		}
		IdempotencyItem found = IDEMPOTENCY_SCHEMA.mapToItem(item);
		return found.getExpiresAt() > clock.instant().getEpochSecond() ? Optional.of(found) : Optional.empty();
	}

	private static QaItem toItem(String userId, String sessionId, GeneratedQa generated, Instant now) {
		var classification = generated.classification();
		QaItem item = QaItem.create(userId, Ulid.next(), classification.domain(), now);
		item.setSessionId(sessionId);
		item.setQuestion(generated.question());
		item.setAnswer(generated.answer());
		item.setTags(classification.tags());
		item.setPrimaryTag(classification.primaryTag());
		item.setSource(generated.source());
		item.setVerification(generated.verification());
		item.setEmbeddingStatus(generated.embeddingStatus());
		item.setReferenceCount(generated.referenceCount());
		return item;
	}

	// updatedAt은 바꾸지 않는다. 읽은 저장 위치가 그대로일 때만 옮긴다.
	private TransactWriteItem checkpointUpdate(String userId, String sessionId, Batch batch) {
		var values = new HashMap<String, AttributeValue>();
		values.put(":last", AttributeValue.fromS(batch.lastMessageId()));
		String unchanged = "attribute_not_exists(#last)";
		if (batch.previousMessageId() != null) {
			values.put(":previous", AttributeValue.fromS(batch.previousMessageId()));
			unchanged = "#last = :previous";
		}
		return TransactWriteItem.builder()
			.update(Update.builder()
				.tableName(table.tableName())
				.key(key(userId, Keys.sessionSk(sessionId)))
				.updateExpression("SET #last = :last")
				.conditionExpression("attribute_exists(#pk) AND " + unchanged)
				.expressionAttributeNames(Map.of("#pk", Keys.PK, "#last", "lastRecordedMessageId"))
				.expressionAttributeValues(values)
				.build())
			.build();
	}

	// 만료된 레코드는 TTL 삭제 전이라도 덮어쓴다.
	private TransactWriteItem keyPut(IdempotencyItem idempotency, Instant now) {
		return TransactWriteItem.builder()
			.put(Put.builder()
				.tableName(table.tableName())
				.item(IDEMPOTENCY_SCHEMA.itemToMap(idempotency, true))
				.conditionExpression("attribute_not_exists(#pk) OR #expiresAt <= :now")
				.expressionAttributeNames(Map.of("#pk", Keys.PK, "#expiresAt", "expiresAt"))
				.expressionAttributeValues(
						Map.of(":now", AttributeValue.fromN(String.valueOf(now.getEpochSecond()))))
				.build())
			.build();
	}

	private TransactWriteItem qaPut(QaItem record) {
		Map<String, AttributeValue> item = new HashMap<>(table.tableSchema().itemToMap(record, true));
		// 저수준 쓰기에는 version 확장이 적용되지 않아 최초 값을 직접 넣는다.
		item.put("version", AttributeValue.fromN("1"));
		return TransactWriteItem.builder()
			.put(Put.builder()
				.tableName(table.tableName())
				.item(item)
				.conditionExpression("attribute_not_exists(#pk)")
				.expressionAttributeNames(Map.of("#pk", Keys.PK))
				.build())
			.build();
	}

	// 저장은 이미 끝났으므로 발행이 실패해도 요청은 성공이다. 누락분은 재처리 작업이 PENDING을 보고 다시 발행한다.
	private void publish(String userId, List<String> qaIds) {
		IndexingPublisher publisher = publisherProvider.getIfAvailable();
		if (publisher == null) {
			return;
		}
		for (String qaId : qaIds) {
			try {
				publisher.upsert(userId, qaId);
			}
			catch (RuntimeException e) {
				log.warn("인덱싱 발행 실패: qaId={}", qaId, e);
			}
		}
	}

	private static boolean isTransactionConflict(TransactionCanceledException e) {
		List<String> reasons = e.cancellationReasons().stream().map(CancellationReason::code).toList();
		return reasons.contains(TRANSACTION_CONFLICT)
				&& reasons.stream().allMatch(r -> NONE.equals(r) || TRANSACTION_CONFLICT.equals(r));
	}

	private static Map<String, AttributeValue> key(String userId, String sk) {
		return Map.of(Keys.PK, AttributeValue.fromS(Keys.userPk(userId)), Keys.SK, AttributeValue.fromS(sk));
	}

	// 동시에 밀린 요청이 한꺼번에 다시 부딪히지 않게 잠깐 쉰다.
	private static void backOff(int attempt) {
		try {
			Thread.sleep(ThreadLocalRandom.current().nextLong(1, 10L * attempt + 1));
		}
		catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new IllegalStateException("기록 저장이 중단되었습니다.", e);
		}
	}

}
