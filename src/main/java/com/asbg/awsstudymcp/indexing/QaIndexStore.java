package com.asbg.awsstudymcp.indexing;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

import com.asbg.awsstudymcp.common.Keys;
import com.asbg.awsstudymcp.common.Timestamps;
import com.asbg.awsstudymcp.qa.enums.EmbeddingStatus;

import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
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
		return update(qa, "SET #status = :status, #model = :model, #indexedAt = :now, #indexedVersion = :v REMOVE #error",
				SAME_VERSION, values);
	}

	boolean markFailed(QaSnapshot qa, String model, String errorCode) {
		Map<String, AttributeValue> values = notIndexedValues(qa, model, EmbeddingStatus.FAILED);
		values.put(":error", s(errorCode));
		return update(qa, "SET #status = :status, #error = :error", SAME_VERSION + NOT_INDEXED, values);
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
				"#indexedVersion", "indexedVersion", "#indexedAt", "indexedAt", "#error", "embeddingError")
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
