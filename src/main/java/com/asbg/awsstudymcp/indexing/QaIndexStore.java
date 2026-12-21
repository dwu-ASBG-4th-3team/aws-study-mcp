package com.asbg.awsstudymcp.indexing;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;

import com.asbg.awsstudymcp.common.Keys;
import com.asbg.awsstudymcp.common.Timestamps;
import com.asbg.awsstudymcp.qa.enums.EmbeddingStatus;

import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.BatchGetItemResponse;
import software.amazon.awssdk.services.dynamodb.model.KeysAndAttributes;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;

/**
 * 인덱싱 Lambda의 DynamoDB 접근 (docs/erd-spec.md 4.3, docs/indexing.md 7-4).
 * <ul>
 * <li>임베딩 속성만 UpdateItem으로 바꾸고 항목 전체를 다시 쓰지 않는다. version도 올리지 않는다.</li>
 * <li>모든 쓰기에 attribute_exists(PK) AND version = 처음 읽은 값을 건다. 조건이 실패하면 false를 돌려준다.</li>
 * </ul>
 */
class QaIndexStore {

	private static final String SAME_VERSION = "attribute_exists(#pk) AND #version = :v";
	// 같은 버전·같은 모델로 이미 끝난 항목이 아닐 때만 참. 중복 작업이 완료 상태를 되돌리지 않게 한다.
	private static final String NOT_INDEXED = " AND NOT (#status = :completed AND #indexedVersion = :v AND #model = :model)";

	private final DynamoDbClient client;
	private final String tableName;

	QaIndexStore(DynamoDbClient client, String tableName) {
		this.client = client;
		this.tableName = tableName;
	}

	Optional<QaSnapshot> find(String userId, String qaId) {
		Map<String, AttributeValue> item = client
			.getItem(r -> r.tableName(tableName).key(key(userId, qaId)).consistentRead(true))
			.item();
		return item == null || item.isEmpty() ? Optional.empty() : Optional.of(QaSnapshot.from(item));
	}

	boolean markProcessing(QaSnapshot qa, String model) {
		return update(qa, "SET #status = :status", SAME_VERSION + NOT_INDEXED,
				notIndexedValues(qa, model, EmbeddingStatus.PROCESSING));
	}

	boolean markCompleted(QaSnapshot qa, String model, Instant now) {
		Map<String, AttributeValue> values = new HashMap<>();
		values.put(":v", n(qa.version()));
		values.put(":status", s(EmbeddingStatus.COMPLETED.name()));
		values.put(":model", s(model));
		values.put(":now", s(Timestamps.format(now)));
		// 성공하면 실패 기록과 재처리 횟수를 지운다.
		return update(qa,
				"SET #status = :status, #model = :model, #indexedAt = :now, #indexedVersion = :v REMOVE #error, #attempts",
				SAME_VERSION, values);
	}

	boolean markFailed(QaSnapshot qa, String model, String errorCode) {
		Map<String, AttributeValue> values = notIndexedValues(qa, model, EmbeddingStatus.FAILED);
		values.put(":error", s(errorCode));
		return update(qa, "SET #status = :status, #error = :error", SAME_VERSION + NOT_INDEXED, values);
	}

	/**
	 * 재처리 발행 전에 횟수를 1 올린다. 이미 max번 발행했거나, 그 사이 바뀌었거나, 그 사이 인덱싱이 끝났으면 false.
	 * 재처리 Lambda가 겹쳐 돌아도 상한을 넘지 않도록 조건부로 올린다.
	 * 인덱싱 완료는 version을 올리지 않으므로, 읽은 뒤 완료된 항목의 횟수를 올리지 않게 완료 여부도 확인한다
	 * (완료가 횟수를 지운 뒤 다시 올리면 지울 실행이 없어 상한에 막힌다).
	 */
	boolean claimRetry(QaSnapshot qa, String model, int max) {
		Map<String, AttributeValue> values = new HashMap<>();
		values.put(":v", n(qa.version()));
		values.put(":completed", s(EmbeddingStatus.COMPLETED.name()));
		values.put(":model", s(model));
		values.put(":one", n(1));
		values.put(":max", n(max));
		return update(qa, "ADD #attempts :one",
				SAME_VERSION + NOT_INDEXED + " AND (attribute_not_exists(#attempts) OR #attempts < :max)", values);
	}

	/**
	 * 완료 표시는 있지만 벡터가 다른 버전인 QA를 다시 처리 대상으로 돌린다 (벡터 정합성 점검).
	 * COMPLETED 그대로면 인덱싱 Lambda가 건너뛰므로 PENDING으로 바꾼 뒤 발행한다.
	 */
	boolean markPending(QaSnapshot qa) {
		return update(qa, "SET #status = :status",
				SAME_VERSION + " AND #status = :completed AND #indexedVersion = :iv",
				new HashMap<>(Map.of(":v", n(qa.version()), ":status", s(EmbeddingStatus.PENDING.name()),
						":completed", s(EmbeddingStatus.COMPLETED.name()), ":iv", n(qa.indexedVersion()))));
	}

	/** QA 항목만 전체 읽는다 (재처리 대상 찾기). 데이터가 커지면 sparse GSI로 바꾼다 (indexing.md 6-3). */
	void scanQa(Consumer<QaSnapshot> consumer) {
		client.scanPaginator(r -> r.tableName(tableName)
			.filterExpression("begins_with(#sk, :qa)")
			.expressionAttributeNames(Map.of("#sk", Keys.SK))
			.expressionAttributeValues(Map.of(":qa", s(Keys.QA_PREFIX))))
			.items()
			.forEach(item -> consumer.accept(QaSnapshot.from(item)));
	}

	/** 여러 QA를 강한 일관성으로 읽는다. 없는 QA는 결과에 없다. 키는 (userId, qaId) */
	Map<String, QaSnapshot> findAll(List<Map.Entry<String, String>> keys) {
		Map<String, QaSnapshot> found = new HashMap<>();
		for (int from = 0; from < keys.size(); from += 100) {
			List<Map<String, AttributeValue>> batch = new ArrayList<>();
			for (Map.Entry<String, String> key : keys.subList(from, Math.min(from + 100, keys.size()))) {
				batch.add(key(key.getKey(), key.getValue()));
			}
			Map<String, KeysAndAttributes> request = Map.of(tableName,
					KeysAndAttributes.builder().keys(batch).consistentRead(true).build());
			while (!request.isEmpty()) {
				Map<String, KeysAndAttributes> current = request;
				BatchGetItemResponse response = client.batchGetItem(r -> r.requestItems(current));
				response.responses().getOrDefault(tableName, List.of())
					.forEach(item -> found.put(item.get("qaId").s(), QaSnapshot.from(item)));
				request = response.unprocessedKeys();
			}
		}
		return found;
	}

	private static Map<String, AttributeValue> notIndexedValues(QaSnapshot qa, String model, EmbeddingStatus next) {
		Map<String, AttributeValue> values = new HashMap<>();
		values.put(":v", n(qa.version()));
		values.put(":status", s(next.name()));
		values.put(":completed", s(EmbeddingStatus.COMPLETED.name()));
		values.put(":model", s(model));
		return values;
	}

	private boolean update(QaSnapshot qa, String updateExpression, String condition,
			Map<String, AttributeValue> values) {
		// DynamoDB는 식에서 쓰지 않는 이름이 있으면 거부하므로 쓰인 이름만 넘긴다.
		Map<String, String> names = new HashMap<>();
		Map.of("#pk", Keys.PK, "#version", "version", "#status", "embeddingStatus", "#model", "embeddingModel",
				"#indexedVersion", "indexedVersion", "#indexedAt", "indexedAt", "#error", "embeddingError",
				"#attempts", "embeddingAttempts")
			.forEach((placeholder, attribute) -> {
				if ((updateExpression + condition).contains(placeholder)) {
					names.put(placeholder, attribute);
				}
			});
		try {
			client.updateItem(r -> r.tableName(tableName)
				.key(key(qa.userId(), qa.qaId()))
				.updateExpression(updateExpression)
				.conditionExpression(condition)
				.expressionAttributeNames(names)
				.expressionAttributeValues(values));
			return true;
		}
		catch (ConditionalCheckFailedException e) {
			return false;
		}
	}

	private static Map<String, AttributeValue> key(String userId, String qaId) {
		return Map.of(Keys.PK, s(Keys.userPk(userId)), Keys.SK, s(Keys.qaSk(qaId)));
	}

	private static AttributeValue s(String value) {
		return AttributeValue.fromS(value);
	}

	private static AttributeValue n(long value) {
		return AttributeValue.fromN(Long.toString(value));
	}

}
