package com.asbg.awsstudymcp.qa;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;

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
import com.asbg.awsstudymcp.study.AskStudyPersistence;
import com.asbg.awsstudymcp.study.AskStudyService;

import software.amazon.awssdk.enhanced.dynamodb.DynamoDbTable;
import software.amazon.awssdk.enhanced.dynamodb.TableSchema;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.CancellationReason;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;
import software.amazon.awssdk.services.dynamodb.model.Put;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItem;
import software.amazon.awssdk.services.dynamodb.model.TransactionCanceledException;
import software.amazon.awssdk.services.dynamodb.model.TransactionConflictException;

// MCP ask_study 저장. 키가 있으면 생성 전에 선점하고, QA와 재시도 응답을 한 트랜잭션으로 확정한다.
@Repository
public class DynamoDbAskStudyPersistence implements AskStudyPersistence {

	// 검색과 모델 호출(재시도 포함)이 끝나고도 남는 시간. 서버가 멈추면 이 시간 뒤에 다시 시도할 수 있다.
	static final Duration LEASE = Duration.ofMinutes(5);

	private static final Logger log = LoggerFactory.getLogger(DynamoDbAskStudyPersistence.class);
	private static final int MAX_ATTEMPTS = 3;
	private static final String CONDITION_FAILED = "ConditionalCheckFailed";
	private static final String TRANSACTION_CONFLICT = "TransactionConflict";
	private static final String NONE = "None";
	private static final TableSchema<IdempotencyItem> IDEMPOTENCY_SCHEMA = TableSchema
		.fromBean(IdempotencyItem.class);

	private final DynamoDbClient client;
	private final DynamoDbTable<QaItem> table;
	private final QaRepository qaRepository;
	private final ObjectProvider<IndexingPublisher> publisherProvider;
	private final Clock clock;

	@Autowired
	public DynamoDbAskStudyPersistence(DynamoDbClient client, DynamoDbTable<QaItem> table,
			QaRepository qaRepository, ObjectProvider<IndexingPublisher> publisherProvider) {
		this(client, table, qaRepository, publisherProvider, Clock.systemUTC());
	}

	DynamoDbAskStudyPersistence(DynamoDbClient client, DynamoDbTable<QaItem> table, QaRepository qaRepository,
			ObjectProvider<IndexingPublisher> publisherProvider, Clock clock) {
		this.client = client;
		this.table = table;
		this.qaRepository = qaRepository;
		this.publisherProvider = publisherProvider;
		this.clock = clock;
	}

	@Override
	public AskStudyService.Response save(String userId, String question, String idempotencyKey,
			Supplier<GeneratedQa> generate) {
		if (idempotencyKey == null) {
			GeneratedQa generated = generate.get();
			QaItem record = toItem(userId, question, generated, clock.instant());
			qaRepository.save(record);
			publish(userId, record.getQaId());
			return response(record, generated.sources());
		}

		String questionHash = hash(question);
		String owner = UUID.randomUUID().toString();
		for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
			Optional<IdempotencyItem> used = findValidKey(userId, idempotencyKey);
			if (used.isPresent()) {
				return previousResult(userId, questionHash, used.get());
			}
			if (claim(userId, idempotencyKey, questionHash, owner)) {
				return generateAndCommit(userId, question, idempotencyKey, questionHash, owner, generate);
			}
		}
		throw inProgress();
	}

	private AskStudyService.Response generateAndCommit(String userId, String question, String key,
			String questionHash, String owner, Supplier<GeneratedQa> generate) {
		AskStudyService.Response response;
		try {
			GeneratedQa generated = generate.get();
			Instant now = clock.instant();
			QaItem record = toItem(userId, question, generated, now);
			IdempotencyItem result = IdempotencyItem.forAskResult(userId, key, questionHash, record.getQaId(),
					generated.sources(), now);
			response = commit(userId, record, result, owner, response(record, generated.sources()));
		}
		catch (RuntimeException e) {
			release(userId, key, owner);
			throw e;
		}
		return response;
	}

	// 선점이 아직 내 것일 때만 QA와 완료 결과를 함께 저장한다.
	private AskStudyService.Response commit(String userId, QaItem record, IdempotencyItem result, String owner,
			AskStudyService.Response response) {
		Map<String, AttributeValue> qa = new HashMap<>(table.tableSchema().itemToMap(record, true));
		// 저수준 쓰기에는 version 확장이 적용되지 않아 최초 값을 직접 넣는다.
		qa.put("version", AttributeValue.fromN("1"));
		Put qaPut = Put.builder()
			.tableName(table.tableName())
			.item(qa)
			.conditionExpression("attribute_not_exists(#pk)")
			.expressionAttributeNames(Map.of("#pk", Keys.PK))
			.build();
		Put keyPut = Put.builder()
			.tableName(table.tableName())
			.item(IDEMPOTENCY_SCHEMA.itemToMap(result, true))
			.conditionExpression("#owner = :owner")
			.expressionAttributeNames(Map.of("#owner", "ownerToken"))
			.expressionAttributeValues(Map.of(":owner", AttributeValue.fromS(owner)))
			.build();

		for (int attempt = 1;; attempt++) {
			try {
				client.transactWriteItems(r -> r.transactItems(
						TransactWriteItem.builder().put(qaPut).build(),
						TransactWriteItem.builder().put(keyPut).build()));
				break;
			}
			catch (TransactionCanceledException e) {
				// 사유는 요청한 순서(QA, 멱등성 키)대로 온다.
				List<String> reasons = e.cancellationReasons().stream().map(CancellationReason::code).toList();
				// 선점이 만료돼 다른 요청이 가져갔다.
				if (reasons.size() == 2 && CONDITION_FAILED.equals(reasons.get(1))) {
					throw inProgress();
				}
				boolean conflict = reasons.contains(TRANSACTION_CONFLICT)
						&& reasons.stream().allMatch(c -> NONE.equals(c) || TRANSACTION_CONFLICT.equals(c));
				if (!conflict) {
					throw e;
				}
				if (attempt == MAX_ATTEMPTS) {
					throw inProgress();
				}
				backOff(attempt);
			}
		}
		publish(userId, record.getQaId());
		return response;
	}

	// 저장은 이미 끝났으므로 빈이 없거나 발행이 실패해도 요청은 성공이다.
	private void publish(String userId, String qaId) {
		IndexingPublisher publisher = publisherProvider.getIfAvailable();
		if (publisher == null) {
			return;
		}
		try {
			publisher.upsert(userId, qaId);
		}
		catch (RuntimeException e) {
			log.warn("인덱싱 발행 실패: qaId={}", qaId, e);
		}
	}

	// 유효한 레코드가 없을 때만 선점한다. 만료된 레코드는 TTL 삭제 전이라도 덮어쓴다.
	private boolean claim(String userId, String key, String questionHash, String owner) {
		Instant now = clock.instant();
		IdempotencyItem claim = IdempotencyItem.forAskClaim(userId, key, questionHash, owner, now, LEASE);
		try {
			client.putItem(r -> r.tableName(table.tableName())
				.item(IDEMPOTENCY_SCHEMA.itemToMap(claim, true))
				.conditionExpression("attribute_not_exists(#pk) OR #expiresAt <= :now")
				.expressionAttributeNames(Map.of("#pk", Keys.PK, "#expiresAt", "expiresAt"))
				.expressionAttributeValues(
						Map.of(":now", AttributeValue.fromN(String.valueOf(now.getEpochSecond())))));
			return true;
		}
		catch (ConditionalCheckFailedException | TransactionConflictException e) {
			return false;
		}
	}

	// 실패하면 바로 다시 시도할 수 있게 선점을 지운다. 완료 결과에는 ownerToken이 없어 지워지지 않는다.
	private void release(String userId, String key, String owner) {
		try {
			client.deleteItem(r -> r.tableName(table.tableName())
				.key(key(userId, key))
				.conditionExpression("#owner = :owner")
				.expressionAttributeNames(Map.of("#owner", "ownerToken"))
				.expressionAttributeValues(Map.of(":owner", AttributeValue.fromS(owner))));
		}
		catch (ConditionalCheckFailedException e) {
			// 이미 다른 요청의 레코드다.
		}
		catch (RuntimeException e) {
			// 원래 실패를 그대로 알린다. 남은 선점은 LEASE 뒤에 만료된다.
			log.warn("ask_study 선점 해제 실패", e);
		}
	}

	private AskStudyService.Response previousResult(String userId, String questionHash, IdempotencyItem used) {
		if (used.getQuestionHash() == null) {
			throw new ApiException(CommonErrorCode.CONFLICT, "이 idempotencyKey는 다른 종류의 저장 요청에 이미 사용되었습니다.");
		}
		if (!used.getQuestionHash().equals(questionHash)) {
			throw new ApiException(CommonErrorCode.CONFLICT, "같은 idempotencyKey로 다른 질문을 처리할 수 없습니다.");
		}
		if (used.getQaId() == null) {
			throw inProgress();
		}
		QaItem saved = qaRepository.find(userId, used.getQaId())
			.orElseThrow(() -> new ApiException(QaErrorCode.IDEMPOTENT_QA_DELETED));
		return response(saved, used.getSources());
	}

	// TTL 삭제는 늦을 수 있어 만료 시각을 직접 확인한다.
	private Optional<IdempotencyItem> findValidKey(String userId, String key) {
		Map<String, AttributeValue> item = client.getItem(r -> r.tableName(table.tableName())
			.key(key(userId, key))
			.consistentRead(true))
			.item();
		if (item.isEmpty()) {
			return Optional.empty();
		}
		IdempotencyItem found = IDEMPOTENCY_SCHEMA.mapToItem(item);
		return found.getExpiresAt() > clock.instant().getEpochSecond() ? Optional.of(found) : Optional.empty();
	}

	private static QaItem toItem(String userId, String question, GeneratedQa generated, Instant now) {
		QaItem item = QaItem.create(userId, Ulid.next(), generated.domain(), now);
		item.setQuestion(question);
		item.setAnswer(generated.answer());
		item.setTags(generated.tags());
		item.setPrimaryTag(generated.primaryTag());
		item.setSource(generated.source());
		item.setVerification(generated.verification());
		item.setReferenceCount(generated.referenceCount());
		return item;
	}

	private static AskStudyService.Response response(QaItem record, List<String> sources) {
		return new AskStudyService.Response(record.getQaId(), record.getAnswer(), record.getDomain(), sources,
				record.getVerification(), record.getReferenceCount());
	}

	private static ApiException inProgress() {
		return new ApiException(CommonErrorCode.CONFLICT, "같은 요청을 처리하고 있습니다. 잠시 후 다시 시도해 주세요.");
	}

	private static Map<String, AttributeValue> key(String userId, String key) {
		return Map.of(Keys.PK, AttributeValue.fromS(Keys.userPk(userId)), Keys.SK,
				AttributeValue.fromS(Keys.idempotencySk(key)));
	}

	private static String hash(String question) {
		try {
			return HexFormat.of()
				.formatHex(MessageDigest.getInstance("SHA-256").digest(question.getBytes(StandardCharsets.UTF_8)));
		}
		catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException(e);
		}
	}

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
